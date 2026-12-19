package com.dialoguelens.capture;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.text.LineBreaker;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.provider.Settings;
import android.text.Layout;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.TextView;

import org.json.JSONObject;

import java.io.IOException;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Visible, explicit consent and export UI. Recording belongs to CaptureService. */
public final class MainActivity extends Activity {
    private static final String YOUTUBE = "com.google.android.youtube";
    private static final String CHROME = "com.android.chrome";
    private static final String[] SOURCE_PACKAGES = {YOUTUBE, CHROME, ""};
    private static final int[] DURATIONS = {30, 180, 600};
    private static final int AUDIO_REQUEST = 10, NOTIFICATION_REQUEST = 11;
    private static final int PROJECTION_REQUEST = 12, EXPORT_REQUEST = 13;
    private static final int IDLE = 0, AUDIO = 1, NOTIFICATION = 2, PROJECTION = 3, STARTING = 4;
    private static final int INK = Color.rgb(24, 51, 48);
    private static final int MUTED = Color.rgb(73, 100, 97);
    private static final int TEAL = Color.rgb(15, 92, 89);
    private static final int BACKGROUND = Color.rgb(247, 248, 244);
    private static final int DANGER = Color.rgb(155, 54, 39);
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "capture-ui-io"));
    private static final ExecutorService EXPORT_IO = Executors.newSingleThreadExecutor(r ->
            new Thread(r, "capture-export-io"));

    // Only coordination flags survive a configuration change, never projection consent data.
    private static volatile long serviceStartDeadlineMs;
    private static volatile ExportJob exportJob;

    private final Handler main = new Handler(Looper.getMainLooper());
    private SharedPreferences preferences;
    private int sourceIndex, durationIndex = 1, flow = IDLE;
    private String pendingSource = YOUTUBE, previousSessionId = "", exportSessionId = "";
    private int pendingDuration = 180;
    private boolean visible, destroyed, statusReadPending, storeReady, hasSession, recoveryPending = true;
    private boolean exportPickerPending, stopPending, rendering;
    private boolean youtubeAvailable, chromeAvailable, showPermissionSettings;
    private String notice = "";
    private long observedExportId;
    private JSONObject status = new JSONObject();

    private Spinner sourceSpinner, durationSpinner;
    private TextView statusTitle, statusDetail, timer, signalText, scopeText, unavailableText;
    private TextView noticeView, notificationHint;
    private ProgressBar level;
    private Button startButton, stopButton, cancelButton, saveButton, settingsButton;
    private Button youtubeButton, chromeButton;

    private final Runnable refreshLoop = new Runnable() {
        @Override public void run() {
            if (!visible || destroyed) return;
            requestStatus();
            observeExport();
            render();
            main.postDelayed(this, 500);
        }
    };

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        preferences = getPreferences(MODE_PRIVATE);
        sourceIndex = clampIndex(preferences.getInt("source", 0));
        durationIndex = clampIndex(preferences.getInt("duration", 1));
        if (state != null) {
            sourceIndex = clampIndex(state.getInt("source", sourceIndex));
            durationIndex = clampIndex(state.getInt("duration", durationIndex));
            flow = state.getInt("flow", IDLE);
            if (flow < IDLE || flow > STARTING) flow = IDLE;
            pendingSource = state.getString("pending_source", YOUTUBE);
            pendingDuration = state.getInt("pending_duration", 180);
            previousSessionId = state.getString("previous_session", "");
            exportSessionId = state.getString("export_session", "");
            exportPickerPending = state.getBoolean("export_picker", false);
            stopPending = state.getBoolean("stop_pending", false);
            notice = state.getString("notice", "");
            observedExportId = state.getLong("observed_export", 0);
            showPermissionSettings = state.getBoolean("permission_settings", false);
            if (flow == STARTING) {
                long restoredDeadline = state.getLong("start_deadline", 0);
                // elapsedRealtime resets on reboot; an old saved timeout must not lock the UI.
                if (restoredDeadline > SystemClock.elapsedRealtime() + 15_000) restoredDeadline = 0;
                serviceStartDeadlineMs = Math.max(serviceStartDeadlineMs, restoredDeadline);
            }
            if (state.getBoolean("export_running", false) && exportJob == null) {
                notice = getString(R.string.save_interrupted);
            }
        }
        buildUi();
        refreshSourceAvailability();
        render();
    }

    @Override protected void onStart() {
        super.onStart();
        visible = true;
        recoveryPending = true;
        main.removeCallbacks(refreshLoop);
        main.post(refreshLoop);
    }

    @Override protected void onResume() {
        super.onResume();
        refreshSourceAvailability();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            showPermissionSettings = false;
        }
        requestStatus();
        render();
    }

    @Override protected void onStop() {
        visible = false;
        main.removeCallbacks(refreshLoop);
        super.onStop();
    }

    @Override protected void onDestroy() {
        destroyed = true;
        main.removeCallbacks(refreshLoop);
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        out.putInt("source", sourceIndex);
        out.putInt("duration", durationIndex);
        out.putInt("flow", flow);
        out.putString("pending_source", pendingSource);
        out.putInt("pending_duration", pendingDuration);
        out.putString("previous_session", previousSessionId);
        out.putLong("start_deadline", serviceStartDeadlineMs);
        out.putString("export_session", exportSessionId);
        out.putBoolean("export_picker", exportPickerPending);
        out.putBoolean("export_running", isExporting());
        out.putBoolean("stop_pending", stopPending);
        out.putBoolean("permission_settings", showPermissionSettings);
        out.putString("notice", notice);
        out.putLong("observed_export", observedExportId);
        super.onSaveInstanceState(out);
    }

    private void buildUi() {
        Window window = getWindow();
        window.setStatusBarColor(Color.TRANSPARENT);
        window.setNavigationBarColor(Color.TRANSPARENT);
        window.setNavigationBarContrastEnforced(false);
        window.setStatusBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false);
        } else {
            window.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    | View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR);
        }

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BACKGROUND);
        root.setOnApplyWindowInsetsListener((view, insets) -> {
            int left, top, right, bottom;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                left = safe.left; top = safe.top; right = safe.right; bottom = safe.bottom;
            } else {
                left = insets.getSystemWindowInsetLeft(); top = insets.getSystemWindowInsetTop();
                right = insets.getSystemWindowInsetRight(); bottom = insets.getSystemWindowInsetBottom();
                DisplayCutout cutout = insets.getDisplayCutout();
                if (cutout != null) {
                    left = Math.max(left, cutout.getSafeInsetLeft());
                    top = Math.max(top, cutout.getSafeInsetTop());
                    right = Math.max(right, cutout.getSafeInsetRight());
                    bottom = Math.max(bottom, cutout.getSafeInsetBottom());
                }
            }
            view.setPadding(left, top, right, bottom);
            return insets;
        });

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        root.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout center = new FrameLayout(this);
        scroll.addView(center, new ScrollView.LayoutParams(-1, -2));
        LinearLayout content = column();
        content.setPadding(dp(20), dp(20), dp(20), dp(32));
        center.addView(content, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        scroll.addOnLayoutChangeListener((v, l, t, r, b, oldL, oldT, oldR, oldB) -> {
            int width = Math.min(r - l, dp(680));
            ViewGroup.LayoutParams params = content.getLayoutParams();
            if (width > 0 && params.width != width) {
                params.width = width;
                content.setLayoutParams(params);
            }
        });

        TextView title = text(getString(R.string.app_name), 28, INK, true);
        title.setAccessibilityHeading(true);
        add(content, title, 0);
        add(content, text(getString(R.string.intro), 16, MUTED, false), 8);

        LinearLayout card = column();
        card.setPadding(dp(18), dp(16), dp(18), dp(16));
        card.setBackground(panel(Color.WHITE, Color.rgb(217, 226, 220)));
        add(content, card, 20);
        statusTitle = text("", 20, INK, true);
        statusTitle.setAccessibilityHeading(true);
        statusTitle.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(card, statusTitle, 0);
        statusDetail = text("", 15, MUTED, false);
        add(card, statusDetail, 6);
        add(card, text(getString(R.string.capture_time), 14, MUTED, false), 14);
        timer = text("00:00 / 03:00", 27, INK, false);
        timer.setTypeface(Typeface.MONOSPACE);
        add(card, timer, 2);
        add(card, text(getString(R.string.signal_label), 14, MUTED, false), 12);
        level = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        level.setMax(1000);
        level.setProgressTintList(ColorStateList.valueOf(TEAL));
        level.setProgressBackgroundTintList(ColorStateList.valueOf(Color.rgb(223, 231, 226)));
        level.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams meterParams = new LinearLayout.LayoutParams(-1, dp(10));
        meterParams.topMargin = dp(5);
        card.addView(level, meterParams);
        signalText = text("", 14, MUTED, false);
        add(card, signalText, 7);

        noticeView = text("", 16, INK, false);
        noticeView.setPadding(dp(14), dp(12), dp(14), dp(12));
        noticeView.setBackground(panel(Color.rgb(230, 239, 233), Color.rgb(204, 219, 209)));
        noticeView.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        add(content, noticeView, 14);
        settingsButton = button(R.string.open_settings, false);
        settingsButton.setOnClickListener(v -> openPermissionSettings());
        add(content, settingsButton, 8);

        sourceSpinner = spinner(R.array.source_choices);
        sourceSpinner.setId(View.generateViewId());
        TextView sourceLabel = text(getString(R.string.source_label), 17, INK, true);
        sourceLabel.setLabelFor(sourceSpinner.getId());
        add(content, sourceLabel, 22);
        add(content, sourceSpinner, 4);
        sourceSpinner.setSelection(sourceIndex);
        sourceSpinner.setOnItemSelectedListener(selectionListener(true));
        scopeText = text("", 15, MUTED, false);
        add(content, scopeText, 5);
        unavailableText = text("", 15, DANGER, false);
        add(content, unavailableText, 6);

        durationSpinner = spinner(R.array.duration_choices);
        durationSpinner.setId(View.generateViewId());
        TextView durationLabel = text(getString(R.string.duration_label), 17, INK, true);
        durationLabel.setLabelFor(durationSpinner.getId());
        add(content, durationLabel, 18);
        add(content, durationSpinner, 4);
        durationSpinner.setSelection(durationIndex);
        durationSpinner.setOnItemSelectedListener(selectionListener(false));

        startButton = button(R.string.start_capture, true);
        startButton.setOnClickListener(v -> beginCapture());
        add(content, startButton, 18);
        stopButton = button(R.string.stop_capture, true);
        stopButton.setBackgroundTintList(buttonColors(DANGER));
        stopButton.setOnClickListener(v -> stopCapture());
        add(content, stopButton, 8);
        cancelButton = button(R.string.cancel_setup, false);
        cancelButton.setOnClickListener(v -> {
            flow = IDLE;
            notice = getString(R.string.setup_cancelled);
            render();
        });
        add(content, cancelButton, 8);

        add(content, text(getString(R.string.source_launch_hint), 15, MUTED, false), 14);
        youtubeButton = button(R.string.open_youtube, false);
        youtubeButton.setOnClickListener(v -> openSource(YOUTUBE, "YouTube"));
        add(content, youtubeButton, 8);
        chromeButton = button(R.string.open_chrome, false);
        chromeButton.setOnClickListener(v -> openSource(CHROME, "Chrome"));
        add(content, chromeButton, 8);

        saveButton = button(R.string.save_zip, false);
        saveButton.setOnClickListener(v -> chooseExportDestination());
        add(content, saveButton, 22);
        add(content, text(getString(R.string.save_hint), 14, MUTED, false), 4);
        add(content, text(getString(R.string.local_storage), 14, MUTED, false), 12);
        add(content, text(getString(R.string.permissions_info), 14, MUTED, false), 18);
        notificationHint = text(getString(R.string.notification_optional), 14, MUTED, false);
        add(content, notificationHint, 10);
        add(content, text(getString(R.string.compatibility_info), 14, MUTED, false), 10);
        add(content, text(getString(R.string.limits_info), 14, MUTED, false), 10);

        setContentView(root);
        root.requestApplyInsets();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) controller.setSystemBarsAppearance(
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS,
                    WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS);
        }
    }

    private void beginCapture() {
        refreshSourceAvailability();
        if (!storeReady || CaptureService.isRunning() || flow != IDLE || exportPickerPending
                || isExporting() || !selectedSourceAvailable()) {
            render();
            return;
        }
        pendingSource = SOURCE_PACKAGES[sourceIndex];
        pendingDuration = DURATIONS[durationIndex];
        previousSessionId = status.optString("session_id", "");
        notice = "";
        flow = AUDIO;
        render();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            requestOptionalNotifications();
        } else {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, AUDIO_REQUEST);
        }
    }

    private void requestOptionalNotifications() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && !preferences.getBoolean("notifications_asked", false)) {
            flow = NOTIFICATION;
            preferences.edit().putBoolean("notifications_asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_REQUEST);
            render();
        } else {
            requestProjectionConsent();
        }
    }

    private void requestProjectionConsent() {
        flow = PROJECTION;
        render();
        try {
            MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
            if (manager == null) throw new IllegalStateException("Media projection is unavailable");
            // A new consent request is made for every visible Start action. Never store its result.
            startActivityForResult(manager.createScreenCaptureIntent(), PROJECTION_REQUEST);
        } catch (RuntimeException error) {
            flow = IDLE;
            notice = getString(R.string.projection_failed);
            render();
        }
    }

    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == AUDIO_REQUEST && flow == AUDIO) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                showPermissionSettings = false;
                requestOptionalNotifications();
            } else {
                flow = IDLE;
                showPermissionSettings = true;
                notice = getString(R.string.audio_denied);
                render();
            }
        } else if (requestCode == NOTIFICATION_REQUEST && flow == NOTIFICATION) {
            // POST_NOTIFICATIONS is optional: denial or dismissal must not prevent recording.
            requestProjectionConsent();
        }
    }

    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PROJECTION_REQUEST && flow == PROJECTION) {
            if (resultCode != RESULT_OK || data == null) {
                flow = IDLE;
                notice = getString(R.string.projection_cancelled);
                render();
                return;
            }
            if (CaptureService.isRunning()) {
                flow = IDLE;
                requestStatus();
                return;
            }
            if (!pendingSource.isEmpty() && !packageAvailable(pendingSource)) {
                flow = IDLE;
                notice = getString(R.string.source_unavailable, pendingSource.equals(YOUTUBE) ? "YouTube" : "Chrome");
                refreshSourceAvailability();
                render();
                return;
            }
            flow = STARTING;
            serviceStartDeadlineMs = SystemClock.elapsedRealtime() + 15_000;
            stopPending = false;
            Intent start = new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_START)
                    .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(CaptureService.EXTRA_RESULT_DATA, data)
                    .putExtra(CaptureService.EXTRA_DURATION_SECONDS, pendingDuration)
                    .putExtra(CaptureService.EXTRA_SOURCE_PACKAGE, pendingSource);
            try {
                startForegroundService(start);
            } catch (RuntimeException error) {
                flow = IDLE;
                serviceStartDeadlineMs = 0;
                notice = getString(R.string.service_start_failed, shortError(error));
            }
            render();
            requestStatus();
        } else if (requestCode == EXPORT_REQUEST && exportPickerPending) {
            exportPickerPending = false;
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                notice = getString(R.string.save_cancelled);
            } else if (CaptureService.isRunning() || flow != IDLE || isExporting()) {
                notice = getString(R.string.save_failed, "capture state changed; stop recording and try again");
            } else {
                ExportJob job = new ExportJob(getApplicationContext(), data.getData(), exportSessionId);
                exportJob = job;
                notice = "";
                EXPORT_IO.execute(job);
            }
            render();
        }
    }

    private void stopCapture() {
        if (stopPending || (!CaptureService.isRunning() && flow != STARTING)) return;
        try {
            startService(new Intent(this, CaptureService.class).setAction(CaptureService.ACTION_STOP));
            stopPending = true;
        } catch (RuntimeException error) {
            notice = getString(R.string.stop_failed);
        }
        render();
        requestStatus();
    }

    private void chooseExportDestination() {
        if (!canExport()) return;
        exportSessionId = status.optString("session_id", "");
        exportPickerPending = true;
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date());
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, "dialoguelens-capture-" + stamp + ".zip");
        try {
            startActivityForResult(intent, EXPORT_REQUEST);
        } catch (RuntimeException error) {
            exportPickerPending = false;
            notice = getString(R.string.save_picker_failed);
        }
        render();
    }

    private void requestStatus() {
        if (destroyed || statusReadPending) return;
        statusReadPending = true;
        Context app = getApplicationContext();
        boolean tryRecovery = recoveryPending;
        IO.execute(() -> {
            JSONObject next;
            boolean exists;
            boolean recovered = false;
            String failure = "";
            try {
                if (tryRecovery && !CaptureService.isRunning()
                        && SystemClock.elapsedRealtime() >= serviceStartDeadlineMs) {
                    CaptureStore.recoverInterruptedSession(app);
                    recovered = true;
                }
                next = CaptureStore.readStatus(app);
                exists = CaptureStore.latestSessionDir(app) != null;
            } catch (RuntimeException error) {
                next = new JSONObject();
                exists = false;
                failure = app.getString(R.string.status_read_failed);
            }
            final JSONObject result = next;
            final boolean sessionExists = exists;
            final boolean recoveryDone = recovered;
            final String readFailure = failure;
            main.post(() -> {
                statusReadPending = false;
                if (destroyed) return;
                if (recoveryDone) recoveryPending = false;
                status = result;
                hasSession = sessionExists;
                storeReady = readFailure.isEmpty();
                if (!readFailure.isEmpty()) notice = readFailure;
                boolean running = CaptureService.isRunning();
                if (flow == STARTING) {
                    String session = status.optString("session_id", "");
                    if ((!session.isEmpty() && !session.equals(previousSessionId))
                            || (running && "capturing".equals(status.optString("status")))) {
                        flow = IDLE;
                        serviceStartDeadlineMs = 0;
                    } else if (!running && SystemClock.elapsedRealtime() >= serviceStartDeadlineMs) {
                        flow = IDLE;
                        serviceStartDeadlineMs = 0;
                        notice = getString(R.string.service_start_timeout);
                    }
                }
                if (!running && flow != STARTING) stopPending = false;
                if (running && "capturing".equals(status.optString("status"))) {
                    sourceIndex = sourceIndexFor(status.optString("source_package", pendingSource));
                    durationIndex = durationIndexFor(status.optInt("target_duration_s", pendingDuration));
                }
                render();
            });
        });
    }

    private void render() {
        if (statusTitle == null || destroyed) return;
        boolean running = CaptureService.isRunning();
        boolean preparing = flow == STARTING;
        boolean asking = flow != IDLE && !preparing;
        boolean locked = running || flow != IDLE || exportPickerPending || isExporting();
        String state = status.optString("status", "");
        int titleRes;
        String detail;
        if (preparing) {
            titleRes = R.string.status_starting;
            detail = getString(R.string.status_starting_detail);
        } else if (asking) {
            titleRes = R.string.status_permission;
            detail = getString(R.string.status_permission_detail);
        } else if (!storeReady) {
            titleRes = R.string.status_loading;
            detail = "";
        } else {
            titleRes = switch (state) {
                case "capturing" -> R.string.status_capturing;
                case "completed" -> R.string.status_completed;
                case "stopped" -> R.string.status_stopped;
                case "error" -> R.string.status_error;
                case "interrupted" -> R.string.status_interrupted;
                default -> R.string.status_ready;
            };
            detail = status.optString("message", "");
            if (detail.trim().isEmpty()) detail = getString(R.string.status_ready_detail);
        }
        setText(statusTitle, getString(titleRes));
        setText(statusDetail, detail);
        statusDetail.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);

        int target = hasSession && !preparing && !asking
                ? status.optInt("target_duration_s", DURATIONS[durationIndex]) : DURATIONS[durationIndex];
        double elapsed = preparing || asking ? 0 : status.optDouble("elapsed_s",
                status.optLong("frame_count", 0) / (double) Math.max(1, status.optInt("sample_rate", 16000)));
        setText(timer, formatTime(elapsed) + " / " + formatTime(target));
        boolean detected = status.optBoolean("audio_detected", status.optInt("peak_abs", 0) > 0);
        boolean recent = status.optBoolean("recent_audio_detected", status.optInt("peak_abs", 0) > 0);
        double rms = status.optDouble("rms_normalized", 0);
        int amount = rms > 0 && Double.isFinite(rms)
                ? (int) Math.max(0, Math.min(1000, (20 * Math.log10(rms) + 60) / 60 * 1000)) : 0;
        level.setProgress(running && !preparing ? amount : 0);
        int signalRes = !hasSession || preparing || asking ? R.string.signal_ready
                : running ? (recent ? R.string.signal_present : detected ? R.string.signal_paused : R.string.signal_none)
                : status.optLong("frame_count", 0) == 0 ? R.string.signal_no_frames
                : detected ? R.string.signal_finished : R.string.signal_silent;
        setText(signalText, getString(signalRes));

        rendering = true;
        sourceSpinner.setSelection(sourceIndex);
        durationSpinner.setSelection(durationIndex);
        rendering = false;
        sourceSpinner.setEnabled(!locked);
        durationSpinner.setEnabled(!locked);
        setText(scopeText, getString(sourceIndex == 0 ? R.string.scope_youtube
                : sourceIndex == 1 ? R.string.scope_chrome : R.string.scope_all));
        boolean available = selectedSourceAvailable();
        unavailableText.setVisibility(available ? View.GONE : View.VISIBLE);
        if (!available) setText(unavailableText, getString(R.string.source_unavailable, sourceIndex == 0 ? "YouTube" : "Chrome"));

        startButton.setVisibility(running || preparing ? View.GONE : View.VISIBLE);
        startButton.setEnabled(storeReady && !locked && available);
        stopButton.setVisibility(running || preparing ? View.VISIBLE : View.GONE);
        stopButton.setEnabled(!stopPending);
        setText(stopButton, getString(stopPending ? R.string.stopping_capture : R.string.stop_capture));
        cancelButton.setVisibility(asking ? View.VISIBLE : View.GONE);
        youtubeButton.setVisibility(sourceIndex == 1 ? View.GONE : View.VISIBLE);
        chromeButton.setVisibility(sourceIndex == 0 ? View.GONE : View.VISIBLE);
        youtubeButton.setEnabled(youtubeAvailable && !asking && !preparing);
        chromeButton.setEnabled(chromeAvailable && !asking && !preparing);
        saveButton.setEnabled(canExport());
        setText(saveButton, getString(isExporting() ? R.string.saving_zip : R.string.save_zip));
        setText(noticeView, notice);
        noticeView.setVisibility(notice.isEmpty() ? View.GONE : View.VISIBLE);
        settingsButton.setVisibility(showPermissionSettings && !locked ? View.VISIBLE : View.GONE);
        notificationHint.setVisibility(Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ? View.VISIBLE : View.GONE);
    }

    private boolean canExport() {
        return storeReady && hasSession && terminal(status.optString("status", ""))
                && !CaptureService.isRunning() && flow == IDLE && !exportPickerPending && !isExporting();
    }

    private void observeExport() {
        ExportJob job = exportJob;
        if (job != null && job.done && job.id != observedExportId) {
            observedExportId = job.id;
            notice = job.message;
        }
    }

    private static boolean isExporting() {
        ExportJob job = exportJob;
        return job != null && !job.done;
    }

    /** No Activity reference: saving continues safely through rotation or leaving the screen. */
    private static final class ExportJob implements Runnable {
        final long id = SystemClock.elapsedRealtimeNanos();
        final Application app;
        final Uri destination;
        final String expectedSession;
        volatile boolean done;
        volatile String message = "";

        ExportJob(Context app, Uri destination, String expectedSession) {
            this.app = (Application) app.getApplicationContext();
            this.destination = destination;
            this.expectedSession = expectedSession;
        }

        @Override public void run() {
            boolean opened = false;
            try {
                JSONObject latest = CaptureStore.readStatus(app);
                if (CaptureService.isRunning() || !terminal(latest.optString("status", ""))) {
                    throw new IOException("capture must be stopped first");
                }
                if (expectedSession.isEmpty() || !expectedSession.equals(latest.optString("session_id", ""))) {
                    throw new IOException("the latest session changed; choose Save capture ZIP again");
                }
                try (OutputStream output = app.getContentResolver().openOutputStream(destination, "w")) {
                    if (output == null) throw new IOException("the destination could not be opened");
                    opened = true;
                    CaptureStore.exportLatest(app, output);
                }
                message = app.getString(R.string.save_done);
            } catch (IOException | RuntimeException error) {
                boolean removed = false;
                if (opened) {
                    try {
                        removed = DocumentsContract.deleteDocument(app.getContentResolver(), destination);
                    } catch (Exception ignored) {
                        // Some document providers do not support removing a failed new export.
                    }
                }
                String detail = shortError(error);
                if (opened && !removed) detail += "; a partial ZIP may remain at the destination";
                message = app.getString(R.string.save_failed, detail);
            } finally {
                done = true;
            }
        }
    }

    private void openSource(String packageName, String name) {
        if (flow != IDLE) return;
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(packageName);
            if (launch == null) throw new IllegalStateException("No launcher activity");
            startActivity(launch);
        } catch (RuntimeException error) {
            notice = getString(R.string.source_open_failed, name);
            refreshSourceAvailability();
            render();
        }
    }

    private void openPermissionSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (RuntimeException error) {
            notice = getString(R.string.settings_failed);
            render();
        }
    }

    private void refreshSourceAvailability() {
        youtubeAvailable = packageAvailable(YOUTUBE);
        chromeAvailable = packageAvailable(CHROME);
    }

    private boolean packageAvailable(String packageName) {
        try {
            return getPackageManager().getApplicationInfo(packageName, 0).enabled;
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            return false;
        }
    }

    private boolean selectedSourceAvailable() {
        return sourceIndex == 2 || (sourceIndex == 0 ? youtubeAvailable : chromeAvailable);
    }

    private AdapterView.OnItemSelectedListener selectionListener(boolean source) {
        return new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (rendering) return;
                if (source) sourceIndex = clampIndex(position); else durationIndex = clampIndex(position);
                preferences.edit().putInt("source", sourceIndex).putInt("duration", durationIndex).apply();
                render();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) { }
        };
    }

    private Spinner spinner(int arrayResource) {
        Spinner spinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item,
                getResources().getStringArray(arrayResource)) {
            @Override public View getView(int position, View reusable, ViewGroup parent) {
                return style(super.getView(position, reusable, parent));
            }
            @Override public View getDropDownView(int position, View reusable, ViewGroup parent) {
                return style(super.getDropDownView(position, reusable, parent));
            }
            private View style(View view) {
                TextView label = (TextView) view;
                label.setTextSize(17);
                label.setTextColor(INK);
                label.setSingleLine(false);
                label.setMinHeight(dp(56));
                label.setGravity(Gravity.CENTER_VERTICAL);
                label.setPadding(dp(12), dp(10), dp(12), dp(10));
                return label;
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        spinner.setMinimumHeight(dp(56));
        return spinner;
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private TextView text(String value, int size, int color, boolean bold) {
        TextView view = new TextView(this);
        view.setText(value);
        view.setTextSize(size);
        view.setTextColor(color);
        view.setLineSpacing(dp(2), 1.08f);
        view.setBreakStrategy(LineBreaker.BREAK_STRATEGY_SIMPLE);
        view.setHyphenationFrequency(Layout.HYPHENATION_FREQUENCY_NONE);
        if (bold) view.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return view;
    }

    private Button button(int label, boolean primary) {
        Button button = new Button(this);
        button.setText(label);
        button.setAllCaps(false);
        button.setTextSize(17);
        button.setMinHeight(dp(56));
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        button.setBackgroundTintList(buttonColors(primary ? TEAL : Color.rgb(227, 235, 229)));
        button.setTextColor(new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{Color.rgb(81, 102, 95), primary ? Color.WHITE : INK}));
        return button;
    }

    private ColorStateList buttonColors(int normal) {
        return new ColorStateList(new int[][]{{-android.R.attr.state_enabled}, {}},
                new int[]{Color.rgb(217, 225, 219), normal});
    }

    private GradientDrawable panel(int color, int border) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(dp(14));
        drawable.setStroke(dp(1), border);
        return drawable;
    }

    private void add(LinearLayout parent, View child, int topMargin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(-1, -2);
        params.topMargin = dp(topMargin);
        parent.addView(child, params);
    }

    private int dp(int value) { return Math.round(value * getResources().getDisplayMetrics().density); }
    private static int clampIndex(int value) { return Math.max(0, Math.min(2, value)); }
    private static int sourceIndexFor(String value) { return value.equals(YOUTUBE) ? 0 : value.equals(CHROME) ? 1 : 2; }
    private static int durationIndexFor(int value) { return value == 30 ? 0 : value == 600 ? 2 : 1; }
    private static boolean terminal(String value) {
        return value.equals("completed") || value.equals("stopped") || value.equals("error") || value.equals("interrupted");
    }
    private static String formatTime(double seconds) {
        long safe = Double.isFinite(seconds) ? (long) Math.max(0, seconds) : 0;
        return String.format(Locale.US, "%02d:%02d", safe / 60, safe % 60);
    }
    private static void setText(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }
    private static String shortError(Throwable error) {
        String value = error.getMessage();
        if (value == null || value.trim().isEmpty()) value = error.getClass().getSimpleName();
        value = value.replace('\n', ' ').replace('\r', ' ').trim();
        return value.length() > 220 ? value.substring(0, 220) : value;
    }
}
