package com.dialoguelens.capture;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** Plain JVM synthetic tests: run with javac/java; never a device-capture success claim. */
public final class PcmWavWriterTest {
    public static void main(String[] args) throws Exception {
        File directory = Files.createTempDirectory("capture-wav-synthetic-").toFile();
        try {
            short[] samples = {0, 1, -1, Short.MAX_VALUE, Short.MIN_VALUE, 1234, -1234};
            PcmWavWriter.Chunk chunk;
            try (PcmWavWriter writer = new PcmWavWriter(directory, 0, 16000, 0)) {
                writer.write(samples, 0, 2);
                writer.write(samples, 2, samples.length - 2);
                chunk = writer.finish();
            }
            byte[] bytes = Files.readAllBytes(new File(directory, chunk.file).toPath());
            ByteBuffer wav = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
            check(bytes.length == 44 + samples.length * 2, "exact file length");
            check(new String(bytes, 0, 4, StandardCharsets.US_ASCII).equals("RIFF"), "RIFF");
            check(wav.getInt(4) == bytes.length - 8, "final RIFF length");
            check(wav.getInt(16) == 16 && wav.getShort(20) == 1 && wav.getShort(22) == 1, "PCM mono fmt");
            check(wav.getInt(24) == 16000 && wav.getInt(28) == 32000, "sample rate and byte rate");
            check(wav.getShort(32) == 2 && wav.getShort(34) == 16, "block alignment and bit depth");
            check(wav.getInt(40) == samples.length * 2, "exact data length");
            for (int i = 0; i < samples.length; i++) check(wav.getShort(44 + i * 2) == samples[i], "PCM byte order");
            check(chunk.frameCount == samples.length && chunk.peakAbs == 32768, "frames and negative full scale peak");
            long squares = 0;
            for (short sample : samples) squares += (long) sample * sample;
            check(Math.abs(chunk.rmsNormalized - Math.sqrt((double) squares / samples.length) / 32768) < 1e-12, "RMS");
            check(Arrays.equals(MessageDigest.getInstance("SHA-256").digest(bytes), parseHex(chunk.sha256)), "full finalized file hash");
            check(!new File(directory, "chunk-000.wav.part").exists(), "partial renamed");

            try (PcmWavWriter writer = new PcmWavWriter(directory, 1, 48000, samples.length)) {
                short[] block = new short[48000];
                for (int i = 0; i < 30; i++) writer.write(block, 0, block.length);
                boolean rejected = false;
                try { writer.write(samples, 0, 1); } catch (IOException expected) { rejected = true; }
                check(rejected, "30 second hard chunk cap");
                PcmWavWriter.Chunk silence = writer.finish();
                check(silence.frameCount == 1440000 && silence.rmsNormalized == 0 && silence.peakAbs == 0, "48 kHz silent chunk");
            }
            try (PcmWavWriter writer = new PcmWavWriter(directory, 2, 16000, 1440007)) {
                writer.write(samples, 0, samples.length);
            }
            check(!new File(directory, "chunk-002.wav").exists()
                    && !new File(directory, "chunk-002.wav.part").exists(), "aborted chunk cleanup");
            boolean duplicateRejected = false;
            try { new PcmWavWriter(directory, 0, 16000, 0); } catch (IOException expected) { duplicateRejected = true; }
            check(duplicateRejected, "no existing chunk overwrite");
            SignalStats stats = new SignalStats();
            stats.add(samples, 0, samples.length);
            check(stats.hasSignal() && stats.frames() == samples.length, "signal evidence");
            stats.reset();
            check(!stats.hasSignal() && stats.rms() == 0, "empty signal reset");
            System.out.println("PASS: synthetic JVM WAV/statistics checks (no device capture performed)");
            if (args.length == 1) writeSyntheticFixture(new File(args[0]));
        } finally {
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(directory.toPath());
        }
    }

    private static void writeSyntheticFixture(File destination) throws Exception {
        File directory = Files.createTempDirectory("capture-synthetic-export-").toFile();
        try {
            PcmWavWriter.Chunk chunk;
            try (PcmWavWriter writer = new PcmWavWriter(directory, 0, 16000, 0)) {
                short[] tone = new short[1600];
                for (int i = 0; i < tone.length; i++) tone[i] = (short) Math.round(8000 * Math.sin(2 * Math.PI * 440 * i / 16000));
                for (int i = 0; i < 300; i++) writer.write(tone, 0, tone.length);
                chunk = writer.finish();
            }
            String manifest = "{\n"
                    + "\"schema\":\"dialoguelens.device-audio-capture.v1\",\n"
                    + "\"session_id\":\"00000000-0000-4000-8000-000000000001\",\n"
                    + "\"source_type\":\"android_playback_capture\",\"source_package\":\"\",\n"
                    + "\"synthetic_test_fixture\":true,\"device_capture_verified\":false,\n"
                    + "\"status\":\"completed\",\"end_reason\":\"duration_reached\",\n"
                    + "\"sample_rate\":16000,\"channels\":1,\"sample_format\":\"pcm_s16le\",\n"
                    + "\"frame_count\":480000,\"target_duration_s\":30,\n"
                    + "\"start_request_monotonic_ns\":1000000,\n"
                    + "\"media_timeline\":{\"kind\":\"capture_relative_unanchored\"},\n"
                    + "\"chunks\":[{\"sequence\":0,\"file\":\"chunk-000.wav\",\"first_frame\":0,"
                    + "\"frame_count\":480000,\"sha256\":\"" + chunk.sha256 + "\","
                    + "\"peak_abs\":" + chunk.peakAbs + ",\"rms_normalized\":" + chunk.rmsNormalized + "}]\n}";
            File parent = destination.getAbsoluteFile().getParentFile();
            if (!parent.isDirectory() && !parent.mkdirs()) throw new IOException("Cannot create fixture directory");
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(destination))) {
                zip.putNextEntry(new ZipEntry("manifest.json"));
                zip.write(manifest.getBytes(StandardCharsets.UTF_8));
                zip.closeEntry();
                zip.putNextEntry(new ZipEntry(chunk.file));
                Files.copy(new File(directory, chunk.file).toPath(), zip);
                zip.closeEntry();
            }
            System.out.println("Synthetic writer ZIP created for cross-boundary importer test; not a device capture.");
        } finally {
            File[] files = directory.listFiles();
            if (files != null) for (File file : files) Files.deleteIfExists(file.toPath());
            Files.deleteIfExists(directory.toPath());
        }
    }

    private static byte[] parseHex(String value) {
        byte[] bytes = new byte[value.length() / 2];
        for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) Integer.parseInt(value.substring(i * 2, i * 2 + 2), 16);
        return bytes;
    }
    private static void check(boolean value, String name) {
        if (!value) throw new AssertionError(name);
    }
}
