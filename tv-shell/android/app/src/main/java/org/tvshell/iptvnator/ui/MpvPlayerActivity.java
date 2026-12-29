package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.RequiresApi;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import dev.jdtech.mpv.MPVLib;

import org.tvshell.iptvnator.Prefs;
import org.tvshell.iptvnator.R;
import org.tvshell.iptvnator.backend.HttpFetcher;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The built-in player: libmpv on a SurfaceView, driven by a TV remote, or by touch on a phone
 * or tablet ({@link PlayerTouchGestures}).
 *
 * It answers the same request with the same result as {@link NativePlayerActivity} (Media3), which
 * takes over without asking when mpv cannot start a stream. mpv's own log is off: it holds
 * stream addresses, and those carry the account's credentials.
 */
@RequiresApi(Build.VERSION_CODES.O)
public final class MpvPlayerActivity extends Activity implements SurfaceHolder.Callback {
    private static final int EVENT_FILE_LOADED = 8;
    private static final int END_EOF = 0;
    private static final int END_ERROR = 4;
    private static final int FORMAT_FLAG = 3;
    private static final int FORMAT_INT64 = 4;
    private static final int FORMAT_DOUBLE = 5;

    private static final long CONTROLS_MS = 3000;
    private static final long GESTURE_MS = 700;
    private static final long START_TIMEOUT_MS = 40_000;
    private static final long STEADY_MS = 30_000;
    private static final int MAX_RETRIES = 4;

    private static WeakReference<MpvPlayerActivity> current = new WeakReference<>(null);
    private static String checkpointId;
    private static Intent checkpoint;
    /** How the last stream was decoded: the next channel usually has the same size. */
    private static boolean copiesFrames;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private MPVLib mpv;
    private boolean surfaceAttached;
    private boolean requested;
    private boolean forwarded;
    private String requestId;
    private String zap;

    private boolean live;
    private boolean seedCaptions;
    private long position;
    private long duration;
    private boolean positionVerified;
    /** The stream cannot seek to the saved position: playing on must not overwrite it. */
    private boolean preserveSavedPosition;
    private boolean started;
    private boolean ended;
    private boolean failed;
    private boolean paused;
    private long played;
    private long playingSince;
    private int retries;
    private long playedAtRetry;
    private long seekTarget = -1;
    private int pictureMode;

    private AudioFocusRequest focus;
    private boolean pausedByFocus;

    private View controls;
    private View loading;
    private TextView message;
    private TextView gesture;
    private TextView elapsed;
    private TextView total;
    private SeekBar timeline;
    private Button playPause;
    private Button audio;
    private Button subtitles;
    private Button mute;
    private boolean dragging;
    private boolean handheld;
    /** Null where there is no small window: on a TV, and on phones without the feature. */
    private PlayerPictureInPicture smallWindow;
    private boolean inSmallWindow;
    private Dialog dialog;

    private final Runnable hideControls = () -> {
        if (dialog == null && !failed) controls.setVisibility(View.GONE);
    };
    private final Runnable hideGesture = () -> gesture.setVisibility(View.GONE);
    private final Runnable startTimeout = () -> {
        if (!started) fallBack();
    };
    private final Runnable commitSeek = () -> {
        if (mpv != null && seekTarget >= 0)
            mpv.command(new String[] { "seek", seconds(seekTarget), "absolute" });
        seekTarget = -1;
    };
    private final Runnable cacheCheckpoint = new Runnable() {
        @Override
        public void run() {
            if (mpv == null || isFinishing() || !ownsCheckpoint()) return;
            checkpoint = playbackResult();
            handler.postDelayed(this, 1000);
        }
    };

    /** mpv calls these from its own thread. */
    private final MPVLib.EventObserver events = new MPVLib.EventObserver() {
        private void onMain(Runnable action) {
            handler.post(() -> {
                if (mpv != null) action.run();
            });
        }

        @Override
        public void event(int id) {
            if (id == EVENT_FILE_LOADED) onMain(MpvPlayerActivity.this::onLoaded);
        }

        @Override
        public void eventEndFile(int reason, int error) {
            if (reason == END_EOF || reason == END_ERROR) onMain(() -> onEnd(reason == END_EOF));
        }

        @Override
        public void eventProperty(String name) {
        }

        @Override
        public void eventProperty(String name, long value) {
            if ("time-pos".equals(name)) onMain(() -> onPosition(value * 1000));
            else if ("video-params/w".equals(name) || "video-params/h".equals(name))
                onMain(() -> chooseDecoder(mpv.getPropertyInt("video-params/w"), mpv.getPropertyInt("video-params/h")));
        }

        @Override
        public void eventProperty(String name, double value) {
            if ("duration".equals(name)) onMain(() -> onDuration(Math.round(value * 1000)));
        }

        @Override
        public void eventProperty(String name, boolean value) {
            if ("core-idle".equals(name)) onMain(() -> onIdle(value));
            else if ("pause".equals(name)) onMain(() -> onPaused(value));
        }

        @Override
        public void eventProperty(String name, String value) {
        }
    };

    @Override
    protected void onCreate(Bundle savedState) {
        super.onCreate(savedState);
        requestId = getIntent().getStringExtra("requestId");
        MpvPlayerActivity previous = current.get();
        if (previous != null) previous.release();
        current = new WeakReference<>(this);
        if (requestId == null || !requestId.equals(checkpointId)) checkpoint = null;
        checkpointId = requestId;
        if (getIntent().getStringExtra("url") == null || savedState != null) {
            // Leaving this screen always ends it, so a recreated one has nothing left to play.
            finish();
            return;
        }
        live = getIntent().getBooleanExtra("live", false);
        seedCaptions = getIntent().getBooleanExtra("captions", false);
        position = live ? 0 : getIntent().getLongExtra("position", 0);

        handheld = !Prefs.isTvDevice(this);
        // Either way up, even when the phone's rotation is locked.
        if (handheld) setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
        setContentView(R.layout.activity_mpv_player);
        bindControls();
        try {
            openPlayer();
        } catch (LinkageError | RuntimeException unsupported) {
            // No libmpv for this processor, or it refused to start.
            fallBack();
            return;
        }
        SurfaceView surface = findViewById(R.id.mpv_surface);
        surface.setKeepScreenOn(true);
        surface.setOnClickListener(view -> toggleControls());
        if (handheld) surface.setOnTouchListener(new PlayerTouchGestures(this, surface, touchActions));
        surface.getHolder().addCallback(this);
        handler.postDelayed(startTimeout, START_TIMEOUT_MS);
        if (!PlayerPictureInPicture.supported(this)) return;
        smallWindow = new PlayerPictureInPicture(this, live, new PlayerPictureInPicture.Actions() {
            @Override
            public void playPause() {
                togglePause();
            }

            @Override
            public void seekBy(long delta) {
                MpvPlayerActivity.this.seekBy(delta);
            }
        });
        View shrink = findViewById(R.id.mpv_small_window);
        shrink.setVisibility(View.VISIBLE);
        shrink.setOnClickListener(view -> enterSmallWindow());
    }

    private void openPlayer() {
        File config = MpvResources.prepare(this);
        mpv = MPVLib.create(this);
        if (mpv == null) throw new IllegalStateException("libmpv is unavailable");
        mpv.requestLogMessages("no");
        option("terminal", "no");
        option("config", "yes");
        option("config-dir", config.getPath());
        option("ytdl", "no");
        option("load-scripts", "no");
        option("osc", "no");
        option("osd-level", "0");
        option("input-default-bindings", "no");
        option("input-vo-keyboard", "no");
        option("save-position-on-quit", "no");
        option("idle", "yes");
        option("force-window", "no");

        option("profile", "fast");
        option("vo", "gpu");
        option("gpu-context", "android");
        option("opengl-es", "yes");
        option("hwdec", decoder());
        option("hwdec-codecs", "h264,hevc,mpeg4,mpeg2video,vp8,vp9,av1");
        option("ao", "audiotrack,opensles");

        // A Fire TV Stick has 1 to 2 GB of memory for everything.
        option("demuxer-max-bytes", "48MiB");
        option("demuxer-max-back-bytes", "16MiB");
        option("network-timeout", "20");
        option("tls-verify", "yes");
        File authorities = new File(config, MpvResources.AUTHORITIES);
        if (authorities.exists()) option("tls-ca-file", authorities.getPath());
        option("sub-auto", "no");
        option("sid", "no");

        String agent = HttpFetcher.DEFAULT_USER_AGENT;
        Bundle headers = getIntent().getBundleExtra("headers");
        List<String> fields = new ArrayList<>();
        if (headers != null) {
            for (String name : headers.keySet()) {
                String value = headers.getString(name);
                if (value == null) continue;
                if (name.equalsIgnoreCase("user-agent")) agent = value;
                else if (name.equalsIgnoreCase("referer")) option("referrer", value);
                else fields.add(name + ": " + value);
            }
        }
        option("user-agent", agent);
        mpv.init();
        // One field at a time: a comma in a value would split the whole list.
        for (String field : fields)
            mpv.command(new String[] { "change-list", "http-header-fields", "append", field });

        float volume = getIntent().getFloatExtra("volume", 1f);
        boolean muted = volume <= 0f;
        if (muted) volume = getIntent().getFloatExtra("audibleVolume", 0.5f);
        mpv.setPropertyDouble("volume", 100.0 * (volume <= 0f ? 0.5f : volume));
        mpv.setPropertyBoolean("mute", muted);
        updateMute(muted);

        mpv.addObserver(events);
        mpv.observeProperty("time-pos", FORMAT_INT64);
        mpv.observeProperty("duration", FORMAT_DOUBLE);
        mpv.observeProperty("core-idle", FORMAT_FLAG);
        mpv.observeProperty("pause", FORMAT_FLAG);
        mpv.observeProperty("video-params/w", FORMAT_INT64);
        mpv.observeProperty("video-params/h", FORMAT_INT64);
    }

    private static String decoder() {
        return copiesFrames ? "mediacodec-copy" : "mediacodec,mediacodec-copy";
    }

    /**
     * Some decoders (MediaTek, in the Fire TV Stick) put every picture in a 1920x1088 buffer, and
     * mpv draws the whole buffer: a smaller picture sits in its corner, on green. Copied frames are
     * cropped, and cheap at these sizes. A full picture keeps the direct way, which 4K needs.
     */
    private void chooseDecoder(Integer width, Integer height) {
        if (width == null || height == null || width <= 0 || height <= 0) return;
        boolean copy = width <= 1920 && (width < 1920 || height < 1080);
        if (copy == copiesFrames) return;
        copiesFrames = copy;
        mpv.setPropertyString("hwdec", decoder());
    }

    private void option(String name, String value) {
        mpv.setOptionString(name, value);
    }

    private void load(long from) {
        mpv.setPropertyString("start", from > 0 ? seconds(from) : "none");
        mpv.command(new String[] { "loadfile", getIntent().getStringExtra("url"), "replace" });
    }

    private static String seconds(long ms) {
        return String.format(Locale.ROOT, "%.3f", ms / 1000.0);
    }

    // ---------------------------------------------------------------- surface

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        if (mpv == null) return;
        mpv.attachSurface(holder.getSurface());
        surfaceAttached = true;
        mpv.setPropertyString("force-window", "yes");
        if (requested) {
            mpv.setPropertyString("vo", "gpu");
        } else {
            requested = true;
            load(position);
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        if (mpv != null) mpv.setPropertyString("android-surface-size", width + "x" + height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        detachSurface();
    }

    private void detachSurface() {
        if (mpv == null || !surfaceAttached) return;
        surfaceAttached = false;
        // mpv must let go of the surface before Android takes it back.
        mpv.setPropertyString("vo", "null");
        mpv.setPropertyString("force-window", "no");
        mpv.detachSurface();
    }

    private void release() {
        if (mpv == null) return;
        snapshot();
        onIdle(true);
        detachSurface();
        MPVLib closing = mpv;
        mpv = null;
        handler.removeCallbacksAndMessages(null);
        closing.removeObserver(events);
        closing.destroy();
        abandonFocus();
    }

    // ----------------------------------------------------------- mpv's events

    private void onLoaded() {
        // The container tells the size before the first picture is decoded.
        Integer count = mpv.getPropertyInt("track-list/count");
        for (int i = 0; count != null && i < count; i++) {
            String at = "track-list/" + i + "/";
            if ("video".equals(mpv.getPropertyString(at + "type"))
                && Boolean.TRUE.equals(mpv.getPropertyBoolean(at + "selected")))
                chooseDecoder(mpv.getPropertyInt(at + "demux-w"), mpv.getPropertyInt(at + "demux-h"));
        }
        if (!live && position > 0 && Boolean.FALSE.equals(mpv.getPropertyBoolean("seekable")))
            preserveSavedPosition = true;
        audio.setEnabled(tracks("audio").size() > 0);
        List<Track> texts = tracks("sub");
        subtitles.setEnabled(texts.size() > 0);
        for (Track text : texts) {
            // Forced lines translate foreign speech; the app's caption setting asks for the rest.
            if (seedCaptions ? !text.forced : text.forced) {
                mpv.setPropertyString("sid", text.id);
                break;
            }
        }
        updateTimeline();
    }

    private void onIdle(boolean idle) {
        long now = SystemClock.elapsedRealtime();
        if (idle) {
            if (playingSince > 0) played += now - playingSince;
            playingSince = 0;
        } else if (playingSince == 0) {
            playingSince = now;
            started = true;
            handler.removeCallbacks(startTimeout);
        }
        loading.setVisibility(idle && !paused && !failed ? View.VISIBLE : View.GONE);
    }

    private void onPaused(boolean value) {
        paused = value;
        playPause.setText(value ? R.string.mpv_play : R.string.mpv_pause);
        if (smallWindow != null) smallWindow.setPaused(value);
        if (value) {
            loading.setVisibility(View.GONE);
            showControls(null);
        } else {
            hideControls.run();
        }
    }

    private void onPosition(long ms) {
        if (live || !started) return;
        if (!preserveSavedPosition) {
            position = ms;
            positionVerified = true;
        }
        if (seekTarget < 0 && !dragging) updateTimeline(ms);
    }

    private void onDuration(long ms) {
        duration = Math.max(0, ms);
        updateTimeline();
    }

    private void onEnd(boolean eof) {
        onIdle(true);
        if (!started) {
            if (eof && position > 0) {
                // The saved position lies past the end of this file.
                position = 0;
                load(0);
            } else {
                fallBack();
            }
            return;
        }
        boolean complete = duration <= 0 || duration - position <= Math.max(60_000, duration / 10);
        if (eof && !live && complete) {
            ended = true;
            finish();
            return;
        }
        // The provider dropped the connection: open the stream again where it stopped.
        if (played - playedAtRetry > STEADY_MS) retries = 0;
        playedAtRetry = played;
        if (retries >= MAX_RETRIES) {
            showError();
            return;
        }
        long delay = 500L << retries++;
        loading.setVisibility(View.VISIBLE);
        handler.postDelayed(() -> {
            if (mpv != null) load(live || preserveSavedPosition ? 0 : position);
        }, delay);
    }

    /** Media3 opens the same request in this screen's place and answers the app directly. */
    private void fallBack() {
        if (forwarded || isFinishing()) return;
        forwarded = true;
        release();
        handler.removeCallbacksAndMessages(null);
        if (ownsCheckpoint()) {
            // Nothing was played here: Media3 keeps this request's checkpoint now.
            checkpointId = null;
            checkpoint = null;
        }
        startActivity(new Intent(getIntent()).setClass(this, NativePlayerActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT | Intent.FLAG_ACTIVITY_NO_USER_ACTION));
        super.finish();
    }

    private void showError() {
        failed = true;
        closeDialog();
        loading.setVisibility(View.GONE);
        message.setVisibility(View.VISIBLE);
        controls.setVisibility(View.GONE);
    }

    // --------------------------------------------------------------- controls

    private void bindControls() {
        controls = findViewById(R.id.mpv_controls);
        loading = findViewById(R.id.mpv_loading);
        message = findViewById(R.id.mpv_message);
        gesture = findViewById(R.id.mpv_gesture);
        elapsed = findViewById(R.id.mpv_elapsed);
        total = findViewById(R.id.mpv_total);
        timeline = findViewById(R.id.mpv_timeline);
        playPause = findViewById(R.id.mpv_play_pause);
        audio = findViewById(R.id.mpv_audio);
        subtitles = findViewById(R.id.mpv_subtitles);
        mute = findViewById(R.id.mpv_mute);
        audio.setEnabled(false);
        subtitles.setEnabled(false);
        findViewById(R.id.mpv_back).setOnClickListener(view -> finish());
        playPause.setOnClickListener(view -> togglePause());
        Button rewind = findViewById(R.id.mpv_rewind);
        Button forward = findViewById(R.id.mpv_forward);
        rewind.setOnClickListener(view -> seekBy(-15_000));
        forward.setOnClickListener(view -> seekBy(30_000));
        audio.setOnClickListener(view -> chooseTrack("audio", "aid", R.string.native_playback_audio, false, audio));
        subtitles.setOnClickListener(view -> chooseTrack("sub", "sid", R.string.native_playback_subtitles, true, subtitles));
        Button picture = findViewById(R.id.mpv_picture);
        picture.setOnClickListener(view -> choosePicture(picture));
        mute.setOnClickListener(view -> {
            if (mpv == null) return;
            boolean muted = !Boolean.TRUE.equals(mpv.getPropertyBoolean("mute"));
            mpv.setPropertyBoolean("mute", muted);
            updateMute(muted);
        });
        int seekable = live ? View.GONE : View.VISIBLE;
        findViewById(R.id.mpv_timeline_row).setVisibility(seekable);
        rewind.setVisibility(seekable);
        forward.setVisibility(seekable);
        timeline.setOnKeyListener((view, code, event) -> {
            if (code != KeyEvent.KEYCODE_DPAD_LEFT && code != KeyEvent.KEYCODE_DPAD_RIGHT) return false;
            if (event.getAction() == KeyEvent.ACTION_DOWN)
                seekBy(code == KeyEvent.KEYCODE_DPAD_LEFT ? -15_000 : 30_000);
            return true;
        });
        timeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (dragging) elapsed.setText(clock(progress * 1000L));
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                dragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                dragging = false;
                seekTo(bar.getProgress() * 1000L);
            }
        });
    }

    private void toggleControls() {
        if (failed) finish();
        else if (controls.getVisibility() == View.VISIBLE) controls.setVisibility(View.GONE);
        else showControls(playPause);
    }

    /** @param target what to focus when the controls were hidden; null leaves the focus alone. */
    private void showControls(View target) {
        if (failed || inSmallWindow) return;
        boolean hidden = controls.getVisibility() != View.VISIBLE;
        controls.setVisibility(View.VISIBLE);
        if (hidden || !controls.hasFocus()) (target == null ? playPause : target).requestFocus();
        scheduleHide();
    }

    private void scheduleHide() {
        handler.removeCallbacks(hideControls);
        handler.postDelayed(hideControls, CONTROLS_MS);
    }

    private void togglePause() {
        if (mpv == null) return;
        setPaused(!paused);
    }

    private void setPaused(boolean value) {
        if (mpv == null) return;
        pausedByFocus = false;
        if (!value) requestFocus();
        mpv.setPropertyBoolean("pause", value);
    }

    private void seekBy(long delta) {
        seekTo((seekTarget >= 0 ? seekTarget : currentPosition()) + delta);
    }

    /** Held or repeated presses add up and go to mpv once, when they stop. */
    private void seekTo(long target) {
        if (live || mpv == null || !started) return;
        seekTarget = Math.max(0, duration > 0 ? Math.min(target, Math.max(0, duration - 2000)) : target);
        // The user chose this place: it replaces the position that could not be restored.
        preserveSavedPosition = false;
        updateTimeline(seekTarget);
        showControls(timeline);
        handler.removeCallbacks(commitSeek);
        handler.postDelayed(commitSeek, 350);
    }

    private long currentPosition() {
        Double now = mpv == null ? null : mpv.getPropertyDouble("time-pos");
        return now == null ? position : Math.max(0, Math.round(now * 1000));
    }

    private void updateTimeline() {
        updateTimeline(seekTarget >= 0 ? seekTarget : position);
    }

    private void updateTimeline(long at) {
        timeline.setMax((int) (duration / 1000));
        timeline.setProgress((int) (at / 1000));
        elapsed.setText(clock(at));
        total.setText(duration > 0 ? clock(duration) : "");
    }

    private static String clock(long ms) {
        long s = ms / 1000;
        return s >= 3600
            ? String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
            : String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    private void updateMute(boolean muted) {
        mute.setText(muted ? R.string.native_playback_unmute : R.string.native_playback_mute);
    }

    private static final class Track {
        String id;
        String label;
        boolean selected;
        boolean forced;
    }

    private List<Track> tracks(String type) {
        List<Track> found = new ArrayList<>();
        Integer count = mpv == null ? null : mpv.getPropertyInt("track-list/count");
        for (int i = 0; count != null && i < count; i++) {
            String at = "track-list/" + i + "/";
            if (!type.equals(mpv.getPropertyString(at + "type"))) continue;
            Track track = new Track();
            track.id = mpv.getPropertyString(at + "id");
            if (track.id == null) continue;
            track.selected = Boolean.TRUE.equals(mpv.getPropertyBoolean(at + "selected"));
            track.forced = Boolean.TRUE.equals(mpv.getPropertyBoolean(at + "forced"));
            StringBuilder label = new StringBuilder();
            String language = mpv.getPropertyString(at + "lang");
            if (language != null && !language.isEmpty() && !language.equals("und"))
                append(label, Locale.forLanguageTag(language).getDisplayLanguage());
            append(label, mpv.getPropertyString(at + "title"));
            append(label, mpv.getPropertyString(at + "codec"));
            track.label = label.length() == 0 ? "#" + track.id : label.toString();
            found.add(track);
        }
        return found;
    }

    private static void append(StringBuilder label, String part) {
        if (part == null || part.isEmpty()) return;
        if (label.length() > 0) label.append(" · ");
        label.append(part);
    }

    private void chooseTrack(String type, String property, int title, boolean canDisable, View anchor) {
        List<Track> list = tracks(type);
        if (list.isEmpty()) return;
        List<String> labels = new ArrayList<>();
        List<String> values = new ArrayList<>();
        int selected = canDisable ? 0 : -1;
        if (canDisable) {
            labels.add(getString(R.string.native_playback_subtitles_off));
            values.add("no");
        }
        for (Track track : list) {
            if (track.selected) selected = labels.size();
            labels.add(track.label);
            values.add(track.id);
        }
        show(new AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(labels.toArray(new String[0]), selected, (choice, index) -> {
                if (mpv != null) mpv.setPropertyString(property, values.get(index));
                choice.dismiss();
            }).setNegativeButton(android.R.string.cancel, null).create(), anchor);
    }

    private void choosePicture(View anchor) {
        show(new AlertDialog.Builder(this).setTitle(R.string.native_playback_picture)
            .setSingleChoiceItems(R.array.native_picture_modes, pictureMode, (choice, mode) -> {
                pictureMode = mode;
                if (mpv != null) {
                    // Fit, zoom, stretch, 16:9, 4:3: the order of native_picture_modes.
                    mpv.setPropertyBoolean("keepaspect", mode != 2);
                    mpv.setPropertyDouble("panscan", mode == 1 ? 1.0 : 0.0);
                    mpv.setPropertyString("video-aspect-override", mode == 3 ? "16:9" : mode == 4 ? "4:3" : "no");
                }
                choice.dismiss();
            }).setNegativeButton(android.R.string.cancel, null).create(), anchor);
    }

    private void show(Dialog next, View anchor) {
        if (dialog != null) return;
        dialog = next;
        next.setOnDismissListener(closed -> {
            dialog = null;
            if (!isFinishing()) showControls(anchor);
        });
        next.show();
    }

    private void closeDialog() {
        if (dialog != null) dialog.dismiss();
    }

    // ------------------------------------------------------ touch (phone, tablet)

    private final PlayerTouchGestures.Actions touchActions = new PlayerTouchGestures.Actions() {
        @Override
        public void tap() {
            toggleControls();
        }

        @Override
        public void doubleTap(int side) {
            if (failed) return;
            if (side == 0 || live) togglePause();
            else seekBy(side < 0 ? -15_000 : 30_000);
        }

        @Override
        public void brightness(int percent) {
            showGesture(getString(R.string.mpv_brightness, percent));
        }

        @Override
        public void volume(int percent) {
            showGesture(getString(R.string.mpv_volume, percent));
        }
    };

    private void showGesture(String text) {
        gesture.setText(text);
        gesture.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideGesture);
        handler.postDelayed(hideGesture, GESTURE_MS);
    }

    /** A finger on the menu (dragging the timeline, scrolling the buttons) keeps it open. */
    @Override
    public boolean dispatchTouchEvent(MotionEvent event) {
        if (handheld && mpv != null && controls != null && controls.getVisibility() == View.VISIBLE) scheduleHide();
        return super.dispatchTouchEvent(event);
    }

    // ------------------------------------------------- small window (phone, tablet)

    private boolean enterSmallWindow() {
        if (smallWindow == null || mpv == null || !started || failed || isFinishing()) return false;
        closeDialog();
        // Set first: Android pauses this screen on the way, and playback must go on.
        inSmallWindow = smallWindow.enter(mpv.getPropertyDouble("video-params/aspect"), paused);
        if (inSmallWindow) hideForSmallWindow();
        return inSmallWindow;
    }

    private void hideForSmallWindow() {
        controls.setVisibility(View.GONE);
        gesture.setVisibility(View.GONE);
    }

    @Override
    public void onPictureInPictureModeChanged(boolean small, Configuration config) {
        super.onPictureInPictureModeChanged(small, config);
        // Closing the small window stops this screen, and onStop ends it with its position.
        inSmallWindow = small;
        if (small && controls != null) hideForSmallWindow();
    }

    /** Whether this request plays in the small window, beside a usable app. */
    static boolean isInSmallWindow(String id) {
        MpvPlayerActivity activity = current.get();
        return activity != null && activity.inSmallWindow && id.equals(activity.requestId);
    }

    // ------------------------------------------------------------ remote keys

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        boolean down = event.getAction() == KeyEvent.ACTION_DOWN;
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_MEDIA_STOP) {
            if (down || event.isCanceled()) return true;
            // Back closes the menu first, then the player.
            if (code == KeyEvent.KEYCODE_BACK && controls != null && controls.getVisibility() == View.VISIBLE)
                controls.setVisibility(View.GONE);
            else finish();
            return true;
        }
        if (controls == null || mpv == null) return super.dispatchKeyEvent(event);
        if (failed) return true; // Back is the only way on, as the message says.
        boolean first = down && event.getRepeatCount() == 0;
        switch (code) {
            case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            case KeyEvent.KEYCODE_HEADSETHOOK:
                if (first) togglePause();
                return true;
            case KeyEvent.KEYCODE_MEDIA_PLAY:
                if (first) setPaused(false);
                return true;
            case KeyEvent.KEYCODE_MEDIA_PAUSE:
                if (first) setPaused(true);
                return true;
            case KeyEvent.KEYCODE_MEDIA_REWIND:
                if (down) seekBy(-15_000);
                return true;
            case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD:
                if (down) seekBy(30_000);
                return true;
            case KeyEvent.KEYCODE_CHANNEL_UP:
            case KeyEvent.KEYCODE_PAGE_UP:
                if (first && live) zap("up");
                return true;
            case KeyEvent.KEYCODE_CHANNEL_DOWN:
            case KeyEvent.KEYCODE_PAGE_DOWN:
                if (first && live) zap("down");
                return true;
            case KeyEvent.KEYCODE_MENU:
                if (first && controls.getVisibility() == View.VISIBLE) controls.setVisibility(View.GONE);
                else if (first) showControls(audio.isEnabled() ? audio : playPause);
                return true;
            default:
                break;
        }
        boolean ok = code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER
            || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A;
        // A held OK is one activation.
        if (ok && down && !first) return true;
        boolean up = code == KeyEvent.KEYCODE_DPAD_UP;
        boolean below = code == KeyEvent.KEYCODE_DPAD_DOWN;
        // A channel has one row of buttons, so Up and Down always change the channel.
        if (controls.getVisibility() == View.VISIBLE && !(live && (up || below))) {
            scheduleHide();
            return super.dispatchKeyEvent(event);
        }
        boolean left = code == KeyEvent.KEYCODE_DPAD_LEFT;
        if (!ok && !up && !below && !left && code != KeyEvent.KEYCODE_DPAD_RIGHT)
            return super.dispatchKeyEvent(event);
        if (first) {
            if (live && (up || below)) zap(up ? "up" : "down");
            else if (ok && paused) setPaused(false);
            else if (!live && !ok && !up && !below) seekBy(left ? -15_000 : 30_000);
            else showControls(playPause);
        }
        return true;
    }

    /** The app owns the channel list: it opens the neighbour, which starts this player again. */
    private void zap(String direction) {
        if (isFinishing()) return;
        zap = direction;
        finish();
    }

    // ------------------------------------------------------------ audio focus

    private void requestFocus() {
        AudioManager manager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (manager == null || focus != null) return;
        focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE).build())
            .setOnAudioFocusChangeListener(change -> {
                if (mpv == null) return;
                if (change == AudioManager.AUDIOFOCUS_GAIN) {
                    if (pausedByFocus) setPaused(false);
                } else if (change != AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK && !paused) {
                    setPaused(true);
                    pausedByFocus = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT;
                    if (change == AudioManager.AUDIOFOCUS_LOSS) abandonFocus();
                }
            }, handler).build();
        manager.requestAudioFocus(focus);
    }

    private void abandonFocus() {
        AudioManager manager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        if (manager != null && focus != null) manager.abandonAudioFocusRequest(focus);
        focus = null;
    }

    // -------------------------------------------------- lifecycle and result

    @Override
    protected void onResume() {
        super.onResume();
        if (mpv == null || isFinishing()) return;
        requestFocus();
        handler.removeCallbacks(cacheCheckpoint);
        handler.post(cacheCheckpoint);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) return;
        WindowInsetsControllerCompat bars = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        bars.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        bars.hide(WindowInsetsCompat.Type.systemBars());
    }

    @Override
    protected void onUserLeaveHint() {
        super.onUserLeaveHint();
        // On a phone, Home keeps what is playing in the small window.
        if (inSmallWindow || (!paused && enterSmallWindow())) return;
        // Home can be followed by a launcher relaunch before onStop delivers the result.
        if (!isFinishing()) finish();
    }

    @Override
    protected void onPause() {
        if (inSmallWindow && !isFinishing()) {
            super.onPause();
            return;
        }
        handler.removeCallbacks(cacheCheckpoint);
        if (isFinishing()) {
            // The app may start the next stream before this screen reaches onStop.
            release();
        } else if (mpv != null) {
            mpv.setPropertyBoolean("pause", true);
            if (ownsCheckpoint()) checkpoint = playbackResult();
        }
        super.onPause();
    }

    @Override
    protected void onStop() {
        closeDialog();
        release();
        super.onStop();
        if (!isFinishing()) finish();
    }

    @Override
    protected void onDestroy() {
        release();
        handler.removeCallbacksAndMessages(null);
        if (smallWindow != null) smallWindow.close();
        if (current.get() == this) current.clear();
        super.onDestroy();
    }

    @Override
    public void finish() {
        if (forwarded) {
            super.finish();
            return;
        }
        Intent result = playbackResult();
        if (zap != null) result.putExtra("zap", zap);
        if (ownsCheckpoint() && !isFinishing()) {
            checkpoint = result;
            Bundle content = getIntent().getBundleExtra("checkpointContent");
            if (content != null) new NativePlaybackCheckpoints(this).saveResult(content, requestId, result);
        }
        setResult(RESULT_OK, result);
        // The small window is paused already, so no onPause comes to end the sound at once.
        if (inSmallWindow) release();
        super.finish();
    }

    /** See {@link NativePlayerActivity#finishRequest}. */
    static boolean finishRequest(String id) {
        MpvPlayerActivity activity = current.get();
        if (activity == null || !id.equals(activity.requestId) || activity.forwarded) return false;
        if (!activity.isFinishing()) activity.finish();
        return true;
    }

    static Intent takeCheckpoint(String id) {
        if (!id.equals(checkpointId)) return null;
        Intent result = checkpoint;
        checkpointId = null;
        checkpoint = null;
        return result;
    }

    private boolean ownsCheckpoint() {
        return requestId != null && requestId.equals(checkpointId);
    }

    private void snapshot() {
        if (mpv == null || live || !started || preserveSavedPosition || ended) return;
        if (seekTarget >= 0) position = seekTarget;
        else position = currentPosition();
        positionVerified = true;
        if (duration > 0) position = Math.min(duration, position);
    }

    private Intent playbackResult() {
        snapshot();
        boolean completed = ended && started && !live;
        if (completed) {
            // At the end, the last position gives the length of a stream that never told it.
            duration = Math.max(1000, Math.max(duration, position));
            position = duration;
        }
        boolean savePosition = positionVerified || completed;
        long total = played + (playingSince > 0 ? SystemClock.elapsedRealtime() - playingSince : 0);
        return new Intent().putExtra("savedAt", System.currentTimeMillis())
            .putExtra("position", savePosition ? position : 0L)
            .putExtra("duration", savePosition ? duration : 0L)
            .putExtra("played", total).putExtra("started", started)
            .putExtra("ended", completed).putExtra("failed", failed);
    }
}
