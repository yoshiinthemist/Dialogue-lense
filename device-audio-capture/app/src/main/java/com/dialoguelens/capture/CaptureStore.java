package com.dialoguelens.capture;

import android.content.Context;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** App-private persistence. Only finalized, manifest-listed WAVs can leave the store. */
public final class CaptureStore {
    private static final Object LOCK = new Object();
    private static final String SCHEMA = "dialoguelens.device-audio-capture.v1";
    private static final long STORAGE_LIMIT_BYTES = 256L * 1024 * 1024;
    static final long FREE_SPACE_RESERVE_BYTES = 8L * 1024 * 1024;
    private static final Set<String> EXPORTING = new HashSet<>();
    private static String recoveryError;
    private CaptureStore() {}

    public static JSONObject readStatus(Context context) {
        synchronized (LOCK) {
            try {
                File startError = new File(root(context), "last-start-error.json");
                JSONObject failure = (startError.exists() || new File(startError + ".bak").exists())
                        ? readJson(startError) : null;
                File directory = latestSessionDirLocked(context);
                if (directory == null) return failure == null ? idle() : failure;
                JSONObject manifest = readJson(new File(directory, "manifest.json"));
                JSONObject result = manifest;
                if ("capturing".equals(manifest.optString("status"))) {
                    File statusFile = new File(directory, "status.json");
                    if (statusFile.exists() || new File(statusFile + ".bak").exists()) {
                        JSONObject live = readJson(statusFile);
                        if (manifest.optString("session_id").equals(live.optString("session_id"))) result = live;
                    }
                }
                if (failure != null) {
                    put(result, "last_start_error", failure.optString("message"));
                    put(result, "previous_capture_retained", true);
                    put(result, "message", failure.optString("message")
                            + " Export still refers to the latest saved session shown here.");
                }
                if (recoveryError != null) put(result, "message", recoveryError);
                return result;
            } catch (IOException e) {
                JSONObject result = new JSONObject();
                put(result, "status", "error");
                put(result, "message", "Could not read the local capture record. " + e.getMessage());
                return result;
            }
        }
    }

    public static File latestSessionDir(Context context) {
        synchronized (LOCK) {
            try { return latestSessionDirLocked(context); }
            catch (IOException e) { return null; }
        }
    }

    /** Called on app launch, never to resume a consent token or restart recording. */
    public static void recoverInterruptedSession(Context context) {
        if (CaptureService.isRunning()) return;
        synchronized (LOCK) {
            if (CaptureService.isRunning()) return;
            recoveryError = null;
            File[] directories = root(context).listFiles(File::isDirectory);
            if (directories == null) return;
            boolean recovered = false;
            for (File directory : directories) {
                if (!isSessionId(directory.getName())) continue;
                try {
                    File path = new File(directory, "manifest.json");
                    if (!path.exists() && !new File(path + ".bak").exists()) continue;
                    JSONObject manifest = readJson(path);
                    if ("capturing".equals(manifest.optString("status"))) {
                        put(manifest, "status", "interrupted");
                        put(manifest, "end_reason", "process_lost");
                        put(manifest, "message", "Capture was interrupted. Finalized chunks were kept; the unfinished chunk was discarded. Start again with fresh Android consent.");
                        put(manifest, "recovered_at_utc", Instant.now().toString());
                        put(manifest, "recent_audio_detected", false);
                        // The manifest's frame_count is always the sum of committed chunks.
                        put(manifest, "elapsed_s", manifest.optLong("frame_count") / (double) manifest.optInt("sample_rate", 16000));
                        writeJson(path, manifest);
                        writeJson(new File(directory, "status.json"), manifest);
                        recovered = true;
                    }
                    removeUncommittedFiles(directory, manifest);
                } catch (IOException e) {
                    recoveryError = "Could not finish interrupted-capture recovery: " + e.getMessage();
                }
            }
            if (recovered && recoveryError == null) {
                new AtomicFile(new File(root(context), "last-start-error.json")).delete();
            }
        }
    }

    /** Writes a complete ZIP to the caller-owned stream; does not close that stream. */
    public static void exportLatest(Context context, OutputStream output) throws IOException {
        if (output == null) throw new IOException("No export destination");
        File directory;
        byte[] manifestBytes;
        List<File> chunks = new ArrayList<>();
        List<String> hashes = new ArrayList<>();
        synchronized (LOCK) {
            if (CaptureService.isRunning()) throw new IOException("Stop capture before exporting");
            directory = latestSessionDirLocked(context);
            if (directory == null) throw new IOException("There is no capture to export");
            manifestBytes = readBytes(new File(directory, "manifest.json"));
            JSONObject manifest = parseJson(manifestBytes);
            if (!isTerminal(manifest.optString("status"))) throw new IOException("Capture has not been finalized");
            JSONArray entries = manifest.optJSONArray("chunks");
            if (entries == null) throw new IOException("Capture manifest has no chunk list");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.optJSONObject(i);
                if (entry == null) throw new IOException("Invalid capture chunk entry");
                String name = entry.optString("file");
                if (!name.matches("chunk-[0-9]{3}\\.wav")) throw new IOException("Unsafe capture chunk name");
                File chunk = new File(directory, name);
                if (!chunk.isFile() || !chunk.getCanonicalFile().getParentFile().equals(directory.getCanonicalFile())) {
                    throw new IOException("Missing finalized chunk: " + name);
                }
                long expectedBytes = 44 + 2 * entry.optLong("frame_count", -1);
                if (chunk.length() != expectedBytes || expectedBytes < 46 || expectedBytes > 2880044) {
                    throw new IOException("Invalid finalized chunk length: " + name);
                }
                chunks.add(chunk);
                hashes.add(entry.optString("sha256"));
            }
            EXPORTING.add(directory.getName());
        }
        try {
            // Hash before starting the archive so a corrupt local chunk is an explicit failure.
            for (int i = 0; i < chunks.size(); i++) {
                if (!PcmWavWriter.sha256(chunks.get(i)).equals(hashes.get(i))) {
                    throw new IOException("Capture chunk checksum failed: " + chunks.get(i).getName());
                }
            }
            ZipOutputStream zip = new ZipOutputStream(output);
            zip.putNextEntry(new ZipEntry("manifest.json"));
            zip.write(manifestBytes);
            zip.closeEntry();
            byte[] buffer = new byte[32 * 1024];
            for (File chunk : chunks) {
                zip.putNextEntry(new ZipEntry(chunk.getName()));
                try (FileInputStream input = new FileInputStream(chunk)) {
                    int count;
                    while ((count = input.read(buffer)) != -1) zip.write(buffer, 0, count);
                }
                zip.closeEntry();
            }
            zip.finish();
            zip.flush();
        } finally {
            synchronized (LOCK) { EXPORTING.remove(directory.getName()); }
        }
    }

    static Session begin(Context context, String sourcePackage, int durationSeconds,
            long startRequestNs) throws IOException {
        synchronized (LOCK) {
            File base = root(context);
            if (!base.isDirectory() && !base.mkdirs()) throw new IOException("Cannot create local capture storage");
            // Reserve enough for the 48 kHz fallback before accepting a new session.
            long anticipatedBytes = durationSeconds * 48000L * 2 + 1024 * 1024;
            if (directoryBytes(base) + anticipatedBytes > STORAGE_LIMIT_BYTES) {
                throw new IOException("The 256 MiB local capture limit would be exceeded. Export recordings you need, then clear this app's storage in Android Settings before recording again.");
            }
            if (base.getUsableSpace() < anticipatedBytes + FREE_SPACE_RESERVE_BYTES) {
                throw new IOException("Not enough free device storage for this duration. Free space or select a shorter capture, then try again.");
            }
            String id = UUID.randomUUID().toString();
            File directory = new File(base, id);
            if (!directory.mkdir()) throw new IOException("Cannot create capture session");
            Session session = new Session(directory, id, sourcePackage, durationSeconds, startRequestNs);
            session.persistManifest();
            writeJson(new File(directory, "status.json"), session.manifest);
            JSONObject pointer = new JSONObject();
            put(pointer, "session_id", id);
            writeJson(new File(base, "latest.json"), pointer);
            new AtomicFile(new File(base, "last-start-error.json")).delete();
            recoveryError = null;
            return session;
        }
    }

    static void reportStartFailure(Context context, String message) {
        synchronized (LOCK) {
            File base = root(context);
            if (!base.isDirectory() && !base.mkdirs()) { recoveryError = message; return; }
            JSONObject failure = new JSONObject();
            put(failure, "status", "error");
            put(failure, "end_reason", "start_failed");
            put(failure, "message", message + " Existing recordings were retained.");
            put(failure, "previous_capture_retained", new File(base, "latest.json").exists());
            put(failure, "audio_detected", false);
            try { writeJson(new File(base, "last-start-error.json"), failure); }
            catch (IOException e) { recoveryError = message; }
        }
    }

    private static long directoryBytes(File directory) {
        long total = 0;
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) {
            total += file.isDirectory() ? directoryBytes(file) : file.length();
            if (total > STORAGE_LIMIT_BYTES) return total;
        }
        return total;
    }

    private static File root(Context context) { return new File(context.getFilesDir(), "playback-captures"); }

    private static File latestSessionDirLocked(Context context) throws IOException {
        File pointer = new File(root(context), "latest.json");
        if (!pointer.exists() && !new File(pointer + ".bak").exists()) return null;
        String id = readJson(pointer).optString("session_id");
        if (!isSessionId(id)) throw new IOException("Invalid local session pointer");
        File directory = new File(root(context), id);
        if (!directory.isDirectory()) throw new IOException("Local session directory is missing");
        return directory;
    }

    private static boolean isSessionId(String name) {
        return name.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    }

    private static boolean isTerminal(String status) {
        return "completed".equals(status) || "stopped".equals(status)
                || "error".equals(status) || "interrupted".equals(status);
    }

    private static JSONObject idle() {
        JSONObject result = new JSONObject();
        put(result, "status", "idle");
        put(result, "message", "Ready. Start an eligible media app, then choose Start capture.");
        put(result, "audio_detected", false);
        return result;
    }

    static void put(JSONObject object, String key, Object value) {
        try { object.put(key, value); }
        catch (JSONException e) { throw new IllegalArgumentException("Invalid capture metadata: " + key, e); }
    }

    private static byte[] readBytes(File file) throws IOException {
        AtomicFile atomic = new AtomicFile(file);
        try (FileInputStream input = atomic.openRead()) {
            if (input.getChannel().size() > 2 * 1024 * 1024) throw new IOException("Capture JSON is too large");
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            while ((count = input.read(buffer)) != -1) {
                if (bytes.size() + count > 2 * 1024 * 1024) throw new IOException("Capture JSON is too large");
                bytes.write(buffer, 0, count);
            }
            return bytes.toByteArray();
        }
    }

    private static JSONObject readJson(File file) throws IOException { return parseJson(readBytes(file)); }

    private static JSONObject parseJson(byte[] bytes) throws IOException {
        try { return new JSONObject(new String(bytes, StandardCharsets.UTF_8)); }
        catch (JSONException e) { throw new IOException("Invalid capture JSON", e); }
    }

    private static JSONObject copy(JSONObject value) throws IOException {
        return parseJson(value.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void writeJson(File file, JSONObject value) throws IOException {
        byte[] bytes;
        try { bytes = (value.toString(2) + "\n").getBytes(StandardCharsets.UTF_8); }
        catch (JSONException e) { throw new IOException("Cannot serialize capture JSON", e); }
        AtomicFile atomic = new AtomicFile(file);
        FileOutputStream output = null;
        try {
            output = atomic.startWrite();
            output.write(bytes);
            atomic.finishWrite(output);
        } catch (IOException | RuntimeException e) {
            if (output != null) atomic.failWrite(output);
            if (e instanceof IOException) throw (IOException) e;
            throw new IOException("Cannot save capture metadata", e);
        }
    }

    private static void removeUncommittedFiles(File directory, JSONObject manifest) throws IOException {
        Set<String> committed = new HashSet<>();
        JSONArray chunks = manifest.optJSONArray("chunks");
        if (chunks != null) for (int i = 0; i < chunks.length(); i++) {
            JSONObject entry = chunks.optJSONObject(i);
            if (entry != null) committed.add(entry.optString("file"));
        }
        File[] files = directory.listFiles();
        if (files != null) for (File file : files) {
            String name = file.getName();
            if (name.endsWith(".wav.part") || (name.matches("chunk-[0-9]{3}\\.wav") && !committed.contains(name))) {
                Files.deleteIfExists(file.toPath());
            }
        }
    }

    /** The recording worker owns this object; public store readers see atomic snapshots. */
    static final class Session {
        final File directory;
        private final JSONObject manifest = new JSONObject();
        private final JSONArray chunks = new JSONArray();
        private final JSONArray timestamps = new JSONArray();
        private long committedFrames;
        private long sumSquares;
        private int peak;
        private int sampleRate = 16000;

        Session(File directory, String id, String sourcePackage, int durationSeconds, long startRequestNs) {
            this.directory = directory;
            put(manifest, "schema", SCHEMA);
            put(manifest, "session_id", id);
            put(manifest, "source_type", "android_playback_capture");
            put(manifest, "source_package", sourcePackage);
            put(manifest, "status", "capturing");
            put(manifest, "end_reason", "");
            put(manifest, "sample_rate", sampleRate);
            put(manifest, "sample_rate_preferred", 16000);
            put(manifest, "sample_rate_fallback_used", false);
            put(manifest, "channels", 1);
            put(manifest, "sample_format", "pcm_s16le");
            put(manifest, "frame_count", 0);
            put(manifest, "target_duration_s", durationSeconds);
            put(manifest, "start_request_monotonic_ns", startRequestNs);
            put(manifest, "wall_started_at_utc", Instant.now().toString());
            JSONObject timeline = new JSONObject();
            put(timeline, "kind", "capture_relative_unanchored");
            put(manifest, "media_timeline", timeline);
            put(manifest, "capture_usages", new JSONArray().put("USAGE_MEDIA").put("USAGE_GAME"));
            put(manifest, "chunks", chunks);
            put(manifest, "audio_timestamps", timestamps);
            put(manifest, "message", "Preparing local playback capture…");
            put(manifest, "audio_detected", false);
            put(manifest, "recent_audio_detected", false);
            put(manifest, "peak_abs", 0);
            put(manifest, "rms_normalized", 0.0);
            put(manifest, "elapsed_s", 0.0);
        }

        long committedFrames() { return committedFrames; }
        int nextSequence() { return chunks.length(); }
        boolean hasCommittedSignal() { return peak > 0; }

        void configure(int sampleRate, Integer uid, long recordingStartNs) throws IOException {
            this.sampleRate = sampleRate;
            put(manifest, "sample_rate", sampleRate);
            put(manifest, "sample_rate_fallback_used", sampleRate != 16000);
            if (uid != null) put(manifest, "source_uid", uid);
            put(manifest, "recording_start_monotonic_ns", recordingStartNs);
            synchronized (LOCK) { persistManifest(); }
        }

        void addTimestamp(long framePosition, long nanoTime) {
            if (timestamps.length() >= 125 || framePosition < 0 || nanoTime <= 0) return;
            JSONObject timestamp = new JSONObject();
            put(timestamp, "frame_position", framePosition);
            put(timestamp, "nano_time", nanoTime);
            put(timestamp, "timebase", "MONOTONIC");
            timestamps.put(timestamp);
        }

        void commit(PcmWavWriter.Chunk chunk) throws IOException {
            if (chunk.firstFrame != committedFrames || chunk.sequence != chunks.length()) {
                throw new IOException("Noncontiguous chunk commit");
            }
            JSONObject entry = new JSONObject();
            put(entry, "sequence", chunk.sequence);
            put(entry, "file", chunk.file);
            put(entry, "first_frame", chunk.firstFrame);
            put(entry, "frame_count", chunk.frameCount);
            put(entry, "sha256", chunk.sha256);
            put(entry, "peak_abs", chunk.peakAbs);
            put(entry, "rms_normalized", chunk.rmsNormalized);
            chunks.put(entry);
            committedFrames += chunk.frameCount;
            sumSquares += chunk.sumSquares;
            peak = Math.max(peak, chunk.peakAbs);
            putTotals();
            synchronized (LOCK) { persistManifest(); }
        }

        void publishStatus(SignalStats total, SignalStats recent, String message) throws IOException {
            JSONObject status = copy(manifest);
            put(status, "message", message);
            put(status, "frame_count", total.frames());
            put(status, "finalized_frame_count", committedFrames);
            put(status, "elapsed_s", total.frames() / (double) sampleRate);
            put(status, "audio_detected", total.hasSignal());
            put(status, "recent_audio_detected", recent.hasSignal());
            put(status, "peak_abs", recent.peak());
            put(status, "rms_normalized", recent.rms());
            put(status, "updated_monotonic_ns", System.nanoTime());
            synchronized (LOCK) { writeJson(new File(directory, "status.json"), status); }
        }

        void finish(String status, String reason, String message) throws IOException {
            if (!isTerminal(status)) throw new IOException("Invalid final capture state");
            putTotals();
            put(manifest, "status", status);
            put(manifest, "end_reason", reason);
            put(manifest, "message", message);
            put(manifest, "ended_monotonic_ns", System.nanoTime());
            put(manifest, "wall_ended_at_utc", Instant.now().toString());
            put(manifest, "recent_audio_detected", false);
            synchronized (LOCK) {
                persistManifest();
                writeJson(new File(directory, "status.json"), manifest);
                removeUncommittedFiles(directory, manifest);
            }
        }

        private void putTotals() {
            put(manifest, "frame_count", committedFrames);
            put(manifest, "elapsed_s", committedFrames / (double) sampleRate);
            put(manifest, "peak_abs", peak);
            put(manifest, "rms_normalized", committedFrames == 0 ? 0.0 : Math.sqrt((double) sumSquares / committedFrames) / 32768.0);
            put(manifest, "audio_detected", peak > 0);
        }

        private void persistManifest() throws IOException { writeJson(new File(directory, "manifest.json"), manifest); }
    }
}
