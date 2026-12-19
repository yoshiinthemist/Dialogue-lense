package com.dialoguelens.capture;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;

/** Writes one bounded, canonical mono PCM16 WAV. Unfinished data is never named .wav. */
final class PcmWavWriter implements AutoCloseable {
    static final int CHUNK_SECONDS = 30;
    private final File partial;
    private final File finalized;
    private final int sequence;
    private final int sampleRate;
    private final long firstFrame;
    private final SignalStats stats = new SignalStats();
    private final byte[] byteBuffer = new byte[16 * 1024];
    private RandomAccessFile output;
    private boolean failed;
    private boolean finished;

    PcmWavWriter(File directory, int sequence, int sampleRate, long firstFrame) throws IOException {
        if ((sampleRate != 16000 && sampleRate != 48000) || sequence < 0 || firstFrame < 0) {
            throw new IllegalArgumentException("Invalid WAV metadata");
        }
        this.sequence = sequence;
        this.sampleRate = sampleRate;
        this.firstFrame = firstFrame;
        String name = String.format(Locale.ROOT, "chunk-%03d.wav", sequence);
        finalized = new File(directory, name);
        partial = new File(directory, name + ".part");
        if (finalized.exists() || !partial.createNewFile()) {
            throw new IOException("Chunk path already exists");
        }
        try {
            output = new RandomAccessFile(partial, "rw");
            writeHeader(0);
        } catch (IOException e) {
            close();
            throw e;
        }
    }

    long frames() { return stats.frames(); }
    long remainingFrames() { return (long) sampleRate * CHUNK_SECONDS - frames(); }
    boolean isHealthy() { return !failed && output != null; }

    void write(short[] samples, int offset, int count) throws IOException {
        if (offset < 0 || count < 0 || offset > samples.length - count) {
            throw new IndexOutOfBoundsException("Invalid PCM range");
        }
        if (output == null || failed || finished) throw new IOException("WAV writer is closed");
        if (count > remainingFrames()) throw new IOException("Chunk would exceed 30 seconds");
        try {
            int end = offset + count;
            while (offset < end) {
                int take = Math.min(end - offset, byteBuffer.length / 2);
                for (int i = 0; i < take; i++) {
                    int value = samples[offset + i];
                    byteBuffer[i * 2] = (byte) value;
                    byteBuffer[i * 2 + 1] = (byte) (value >>> 8);
                }
                output.write(byteBuffer, 0, take * 2);
                stats.add(samples, offset, take);
                offset += take;
            }
        } catch (IOException e) {
            failed = true;
            throw e;
        }
    }

    Chunk finish() throws IOException {
        if (finished || failed || output == null || frames() == 0) {
            throw new IOException("Only a nonempty, healthy chunk can be finalized");
        }
        try {
            writeHeader(frames());
            output.getFD().sync();
            output.close();
            output = null;
            // App-private directory: the final name becomes visible only after header and PCM sync.
            Files.move(partial.toPath(), finalized.toPath(), StandardCopyOption.ATOMIC_MOVE);
            String digest = sha256(finalized);
            finished = true;
            return new Chunk(sequence, finalized.getName(), firstFrame, frames(), digest,
                    stats.peak(), stats.rms(), stats.sumSquares());
        } catch (IOException e) {
            failed = true;
            close();
            Files.deleteIfExists(finalized.toPath());
            throw e;
        }
    }

    /** Abort removes the uncommitted file. A successfully finalized WAV is retained. */
    @Override public void close() throws IOException {
        IOException error = null;
        if (output != null) {
            try { output.close(); } catch (IOException e) { error = e; }
            output = null;
        }
        try { Files.deleteIfExists(partial.toPath()); } catch (IOException e) {
            if (error == null) error = e; else error.addSuppressed(e);
        }
        if (error != null) throw error;
    }

    private void writeHeader(long frames) throws IOException {
        long dataBytes = frames * 2;
        output.seek(0);
        output.writeBytes("RIFF");
        writeLe32(36 + dataBytes);
        output.writeBytes("WAVEfmt ");
        writeLe32(16);
        writeLe16(1); // PCM
        writeLe16(1); // mono
        writeLe32(sampleRate);
        writeLe32(sampleRate * 2L);
        writeLe16(2);
        writeLe16(16);
        output.writeBytes("data");
        writeLe32(dataBytes);
    }

    private void writeLe16(int value) throws IOException {
        output.write(value & 0xff);
        output.write((value >>> 8) & 0xff);
    }

    private void writeLe32(long value) throws IOException {
        for (int i = 0; i < 4; i++) output.write((int) ((value >>> (i * 8)) & 0xff));
    }

    static String sha256(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[32 * 1024];
            try (FileInputStream input = new FileInputStream(file)) {
                int count;
                while ((count = input.read(buffer)) != -1) digest.update(buffer, 0, count);
            }
            StringBuilder hex = new StringBuilder(64);
            for (byte value : digest.digest()) hex.append(String.format(Locale.ROOT, "%02x", value & 0xff));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError("Android requires SHA-256", e);
        }
    }

    static final class Chunk {
        final int sequence;
        final String file;
        final long firstFrame;
        final long frameCount;
        final String sha256;
        final int peakAbs;
        final double rmsNormalized;
        final long sumSquares;
        Chunk(int sequence, String file, long firstFrame, long frameCount, String sha256,
                int peakAbs, double rmsNormalized, long sumSquares) {
            this.sequence = sequence; this.file = file; this.firstFrame = firstFrame;
            this.frameCount = frameCount; this.sha256 = sha256; this.peakAbs = peakAbs;
            this.rmsNormalized = rmsNormalized; this.sumSquares = sumSquares;
        }
    }
}
