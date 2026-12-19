package com.dialoguelens.capture;

import android.Manifest;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;

/** A single user-authorized playback-only capture; no network, ASR, or consent-token restart. */
public final class CaptureService extends Service {
    public static final String ACTION_START = "com.dialoguelens.capture.START";
    public static final String ACTION_STOP = "com.dialoguelens.capture.STOP";
    public static final String EXTRA_RESULT_CODE = "result_code";
    public static final String EXTRA_RESULT_DATA = "result_data";
    public static final String EXTRA_DURATION_SECONDS = "duration_seconds";
    public static final String EXTRA_SOURCE_PACKAGE = "source_package";
    private static final String CHANNEL = "playback_capture";
    private static final int NOTIFICATION_ID = 4101;
    private static final String TAG = "PlaybackCapture";
    private static final AtomicReference<CaptureService> ACTIVE = new AtomicReference<>();
    private static final long SECOND_NS = 1_000_000_000L;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final AtomicReference<EndState> requestedEnd = new AtomicReference<>();
    private final AtomicBoolean releasing = new AtomicBoolean();
    private Thread worker;
    private boolean acceptedStart;
    private boolean destroyed;

    /** Process-local observation only. Persisted status is the durable session record. */
    public static boolean isRunning() { return ACTIVE.get() != null; }

    @Override public void onCreate() {
        super.onCreate();
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                    "Internal playback capture", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("Shows local playback capture and provides a Stop action.");
            manager.createNotificationChannel(channel);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            requestEnd(new EndState("stopped", "user_stopped", "Capture stopped by you."));
            if (!acceptedStart) stopSelf();
            return START_NOT_STICKY;
        }
        // Null/replayed system starts never obtain a projection or replace saved evidence.
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            if (!acceptedStart) stopSelf();
            return START_NOT_STICKY;
        }
        if (acceptedStart || isRunning()) {
            intent.removeExtra(EXTRA_RESULT_DATA);
            return START_NOT_STICKY;
        }
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        @SuppressWarnings("deprecation") Intent consent = intent.getParcelableExtra(EXTRA_RESULT_DATA);
        intent.removeExtra(EXTRA_RESULT_DATA); // Never retain consent in service intent state.
        if (resultCode != Activity.RESULT_OK || consent == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!ACTIVE.compareAndSet(null, this)) return START_NOT_STICKY;
        acceptedStart = true;
        int requestedDuration = intent.getIntExtra(EXTRA_DURATION_SECONDS, 180);
        final int duration = requestedDuration == 30 || requestedDuration == 180 || requestedDuration == 600
                ? requestedDuration : 180;
        String requestedPackage = intent.getStringExtra(EXTRA_SOURCE_PACKAGE);
        final String sourcePackage = requestedPackage == null ? "" : requestedPackage;
        final long requestNs = System.nanoTime();
        try {
            // Android requires the mediaProjection foreground service BEFORE getMediaProjection.
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);
        } catch (RuntimeException e) {
            CaptureStore.reportStartFailure(this, "Android did not allow the capture foreground service. Open this app and start again with fresh consent. " + safeDetail(e));
            ACTIVE.compareAndSet(this, null);
            stopSelf();
            return START_NOT_STICKY;
        }
        // The consent data exists only in this one worker invocation, never preferences/files.
        final Intent oneUseConsent = consent;
        worker = new Thread(() -> capture(oneUseConsent, resultCode, duration, sourcePackage, requestNs),
                "PlaybackCaptureWorker");
        worker.start();
        return START_NOT_STICKY;
    }

    private void capture(Intent consent, int resultCode, int duration, String sourcePackage, long requestNs) {
        CaptureStore.Session session = null;
        MediaProjection projection = null;
        MediaProjection.Callback projectionCallback = null;
        AudioRecord recorder = null;
        PcmWavWriter writer = null;
        SignalStats total = new SignalStats();
        SignalStats recent = new SignalStats();
        EndState outcome = null;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
            if (!sourcePackage.isEmpty() && !"com.google.android.youtube".equals(sourcePackage)
                    && !"com.android.chrome".equals(sourcePackage)) {
                throw new CaptureFailure("invalid_source", "Choose YouTube, Chrome, or all eligible media apps.");
            }
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                throw new CaptureFailure("audio_permission_missing", "Android's audio recording permission is required for playback capture. Grant it, then start again. The microphone is not used.");
            }
            Integer uid = null;
            if (!sourcePackage.isEmpty()) {
                try { uid = getPackageManager().getApplicationInfo(sourcePackage, 0).uid; }
                catch (PackageManager.NameNotFoundException e) {
                    throw new CaptureFailure("source_not_installed", "The selected media app is not available in this Android profile. Select an installed app or all eligible media apps.");
                }
            }
            // Only an actual accepted, fresh consent result can reach session creation.
            session = CaptureStore.begin(this, sourcePackage, duration, requestNs);
            if (requestedEnd.get() != null) return;
            MediaProjectionManager projectionManager = getSystemService(MediaProjectionManager.class);
            if (projectionManager == null) throw new CaptureFailure("projection_unavailable", "Android media projection is unavailable on this device.");
            projection = projectionManager.getMediaProjection(resultCode, consent);
            consent = null;
            if (projection == null) throw new CaptureFailure("projection_denied", "Android did not grant playback capture. Start again and approve a fresh capture request.");
            projectionCallback = new MediaProjection.Callback() {
                @Override public void onStop() {
                    if (!releasing.get()) requestEnd(new EndState("stopped", "projection_revoked",
                            "Android ended capture permission. This can follow the system Stop control, a lock, or another projection. Start again with fresh consent."));
                }
            };
            projection.registerCallback(projectionCallback, mainHandler);
            if (requestedEnd.get() != null) return;
            AudioPlaybackCaptureConfiguration.Builder configBuilder =
                    new AudioPlaybackCaptureConfiguration.Builder(projection)
                            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                            .addMatchingUsage(AudioAttributes.USAGE_GAME);
            if (uid != null) configBuilder.addMatchingUid(uid);
            AudioPlaybackCaptureConfiguration config = configBuilder.build();
            recorder = createStartedRecorder(config);
            int sampleRate = recorder.getSampleRate();
            long recordingStartNs = System.nanoTime();
            long recordingStartElapsedNs = SystemClock.elapsedRealtimeNanos();
            session.configure(sampleRate, uid, recordingStartNs);
            long targetFrames = (long) sampleRate * duration;
            short[] readBuffer = new short[Math.min(4096, sampleRate / 10)];
            long lastDataNs = recordingStartElapsedNs;
            long lastSignalNs = recordingStartElapsedNs;
            long nextStatusNs = recordingStartElapsedNs;
            long nextTimestampNs = recordingStartElapsedNs;
            long lastTimestampFrame = -1;
            AudioTimestamp timestamp = new AudioTimestamp();
            session.publishStatus(total, recent, "Listening for eligible playback audio. Play media in the selected app.");

            while (requestedEnd.get() == null && total.frames() < targetFrames) {
                long now = SystemClock.elapsedRealtimeNanos();
                // A stalled platform cannot keep an authorized session alive indefinitely.
                if (now - recordingStartElapsedNs > (duration + 5L) * SECOND_NS) {
                    throw new CaptureFailure("capture_timeout", "The audio stream did not provide the requested frames in time. Finalized audio was retained; try a shorter capture with the media already playing.");
                }
                if (now - lastDataNs > 10L * SECOND_NS) {
                    throw new CaptureFailure("audio_read_timeout", "Android returned no playback samples for 10 seconds. Check playback and the selected app/profile, then start again. This does not identify a source restriction.");
                }
                if (writer == null) writer = new PcmWavWriter(session.directory,
                        session.nextSequence(), sampleRate, session.committedFrames());
                int requestedFrames = (int) Math.min(readBuffer.length,
                        Math.min(targetFrames - total.frames(), writer.remainingFrames()));
                // Nonblocking reads allow Stop/revocation to finish promptly, with worker-owned cleanup.
                int count = recorder.read(readBuffer, 0, requestedFrames, AudioRecord.READ_NON_BLOCKING);
                if (count < 0) {
                    if (requestedEnd.get() != null) break;
                    throw new CaptureFailure("audio_read_error", "Android playback read failed (code " + count + "). Start again with fresh consent; completed chunks were retained.");
                }
                if (count > 0) {
                    writer.write(readBuffer, 0, count);
                    total.add(readBuffer, 0, count);
                    recent.add(readBuffer, 0, count);
                    lastDataNs = now;
                    for (int i = 0; i < count; i++) {
                        if (readBuffer[i] != 0) { lastSignalNs = now; break; }
                    }
                    if (writer.remainingFrames() == 0) {
                        PcmWavWriter.Chunk chunk = writer.finish();
                        writer = null;
                        session.commit(chunk);
                    }
                }
                if (now >= nextTimestampNs) {
                    if (recorder.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
                            && timestamp.framePosition >= lastTimestampFrame) {
                        session.addTimestamp(timestamp.framePosition, timestamp.nanoTime);
                        lastTimestampFrame = timestamp.framePosition;
                    }
                    nextTimestampNs = now + 5L * SECOND_NS;
                }
                if (now >= nextStatusNs) {
                    if (session.directory.getUsableSpace() < CaptureStore.FREE_SPACE_RESERVE_BYTES) {
                        throw new CaptureFailure("low_storage", "Capture stopped because device storage is low. Finalized chunks were retained. Export what you need and free device space before trying again.");
                    }
                    String message;
                    if (now - lastSignalNs >= 5L * SECOND_NS) {
                        message = "No nonzero playback samples in the last 5 seconds. Play audible media, check the selected app and Android profile, or try all eligible media apps. Silence alone does not identify DRM or a capture-policy block.";
                    } else if (total.hasSignal()) {
                        message = "Playback signal detected. Recording locally; signal detection does not verify speech quality.";
                    } else {
                        message = "Listening for eligible playback audio. Start or resume media in the selected app.";
                    }
                    session.publishStatus(total, recent, message);
                    recent.reset();
                    nextStatusNs = now + SECOND_NS;
                }
                if (count == 0) LockSupport.parkNanos(10_000_000L);
            }
            if (requestedEnd.get() == null && total.frames() == targetFrames) {
                outcome = new EndState("completed", "duration_reached", "Selected capture duration reached.");
            }
        } catch (CaptureFailure e) {
            outcome = new EndState("error", e.reason, e.getMessage());
        } catch (SecurityException e) {
            outcome = new EndState("error", "permission_or_projection_error",
                    "Android denied the audio or projection request. Open this app, check audio permission, and start again with fresh consent. " + safeDetail(e));
        } catch (IOException e) {
            outcome = new EndState("error", "storage_error", "Could not save capture data. " + safeDetail(e));
        } catch (RuntimeException e) {
            outcome = new EndState("error", "capture_error", "Android could not continue playback capture. Start again with fresh consent. " + safeDetail(e));
        } finally {
            consent = null;
            releasing.set(true);
            // Only this worker touches AudioRecord, so reads cannot race release/stop.
            if (recorder != null) {
                try { if (recorder.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING) recorder.stop(); }
                catch (RuntimeException e) { Log.w(TAG, "AudioRecord stop failed", e); }
                try { recorder.release(); } catch (RuntimeException e) { Log.w(TAG, "AudioRecord release failed", e); }
            }
            if (projection != null) {
                if (projectionCallback != null) {
                    try { projection.unregisterCallback(projectionCallback); }
                    catch (RuntimeException e) { Log.w(TAG, "Projection callback cleanup failed", e); }
                }
                try { projection.stop(); } catch (RuntimeException e) { Log.w(TAG, "Projection stop failed", e); }
            }
            if (outcome == null) outcome = requestedEnd.get();
            if (outcome == null) outcome = new EndState("interrupted", "service_interrupted", "Capture ended before the requested duration.");
            if (writer != null) {
                try {
                    if (writer.frames() > 0 && writer.isHealthy() && session != null) session.commit(writer.finish());
                    else writer.close();
                } catch (IOException e) {
                    outcome = new EndState("error", "chunk_finalize_error", "The last chunk could not be finalized and was discarded. Earlier finalized chunks were retained. " + safeDetail(e));
                    try { writer.close(); } catch (IOException cleanup) { Log.w(TAG, "Partial cleanup failed", cleanup); }
                }
            }
            if (session != null) {
                String signalMessage = session.hasCommittedSignal()
                        ? " Playback samples were detected; listen to the saved audio to assess speech quality."
                        : " No nonzero playback audio was detected. Silent finalized chunks are kept as evidence. Check active playback, app selection and profile, then try again; the cause is not diagnosed.";
                try { session.finish(outcome.status, outcome.reason, outcome.message + signalMessage); }
                catch (IOException e) {
                    Log.e(TAG, "Capture final metadata could not be saved", e);
                    // Recovery can reconstruct only already committed chunk entries; never auto-resume.
                    CaptureStore.reportStartFailure(this,
                            "Capture stopped, but its final metadata could not be saved. Reopen the app to recover finalized chunks. " + safeDetail(e));
                }
            } else {
                CaptureStore.reportStartFailure(this, outcome.message);
            }
            mainHandler.post(() -> {
                stopForeground(STOP_FOREGROUND_REMOVE);
                ACTIVE.compareAndSet(this, null);
                if (!destroyed) stopSelf();
            });
        }
    }

    private AudioRecord createStartedRecorder(AudioPlaybackCaptureConfiguration config) throws CaptureFailure {
        String lastFailure = "unsupported audio format";
        for (int rate : new int[]{16000, 48000}) {
            AudioRecord candidate = null;
            try {
                int minBytes = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT);
                if (minBytes <= 0) { lastFailure = "no minimum buffer for " + rate + " Hz"; continue; }
                long bufferBytes = Math.max(minBytes * 4L, rate * 2L);
                if (bufferBytes > 4 * 1024 * 1024) { lastFailure = "unexpectedly large platform buffer"; continue; }
                candidate = new AudioRecord.Builder()
                        .setAudioFormat(new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                        .setBufferSizeInBytes((int) bufferBytes)
                        .setAudioPlaybackCaptureConfig(config)
                        .build();
                if (candidate.getState() != AudioRecord.STATE_INITIALIZED) throw new IllegalStateException("AudioRecord did not initialize");
                candidate.startRecording();
                if (candidate.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) throw new IllegalStateException("AudioRecord did not start");
                if (candidate.getSampleRate() != rate) throw new IllegalStateException("Platform returned an unexpected sample rate");
                return candidate;
            } catch (SecurityException e) {
                if (candidate != null) candidate.release();
                throw e;
            } catch (RuntimeException e) {
                lastFailure = safeDetail(e);
                if (candidate != null) {
                    try { candidate.stop(); } catch (RuntimeException ignored) { }
                    candidate.release();
                }
            }
        }
        throw new CaptureFailure("audio_format_unavailable",
                "This device could not start mono PCM16 playback capture at 16 kHz or the 48 kHz fallback. " + lastFailure);
    }

    private void requestEnd(EndState end) { requestedEnd.compareAndSet(null, end); }

    private Notification notification() {
        Intent stop = new Intent(this, CaptureService.class).setAction(ACTION_STOP);
        PendingIntent stopIntent = PendingIntent.getService(this, 1, stop,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent open = getPackageManager().getLaunchIntentForPackage(getPackageName());
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Dialogue Lens playback capture")
                .setContentText("Internal media audio is recording locally. Tap Stop to finish.")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setVisibility(Notification.VISIBILITY_PRIVATE)
                .addAction(new Notification.Action.Builder(Icon.createWithResource(this, android.R.drawable.ic_media_pause),
                        "Stop", stopIntent).build());
        if (open != null) builder.setContentIntent(PendingIntent.getActivity(this, 2, open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
        return builder.build();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        destroyed = true;
        if (acceptedStart && worker != null && worker.isAlive()) {
            requestEnd(new EndState("interrupted", "service_destroyed", "Android stopped the capture service before completion."));
        } else if (acceptedStart) {
            ACTIVE.compareAndSet(this, null);
        }
        super.onDestroy();
    }

    private static String safeDetail(Exception e) {
        String detail = e.getMessage();
        if (detail == null || detail.isEmpty()) return e.getClass().getSimpleName();
        return detail.length() > 240 ? detail.substring(0, 240) : detail;
    }

    private static final class EndState {
        final String status;
        final String reason;
        final String message;
        EndState(String status, String reason, String message) {
            this.status = status; this.reason = reason; this.message = message;
        }
    }

    private static final class CaptureFailure extends Exception {
        final String reason;
        CaptureFailure(String reason, String message) { super(message); this.reason = reason; }
    }
}
