package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.content.Context;
import android.media.AudioManager;
import android.provider.Settings;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;

/**
 * Phone and tablet gestures over the picture: tap for the menu, double tap to go back, pause or
 * go forward, slide up and down for brightness (left half) and volume (right half).
 * A television never creates this.
 */
final class PlayerTouchGestures extends GestureDetector.SimpleOnGestureListener implements View.OnTouchListener {
    interface Actions {
        void tap();

        /** @param side -1 for the left third, 0 for the middle, 1 for the right third. */
        void doubleTap(int side);

        void brightness(int percent);

        void volume(int percent);
    }

    private final Activity activity;
    private final View picture;
    private final Actions actions;
    private final GestureDetector detector;
    private final AudioManager audio;
    private boolean decided;
    private boolean sliding;
    private boolean leftHalf;
    private float level;

    PlayerTouchGestures(Activity activity, View picture, Actions actions) {
        this.activity = activity;
        this.picture = picture;
        this.actions = actions;
        audio = (AudioManager) activity.getSystemService(Context.AUDIO_SERVICE);
        detector = new GestureDetector(activity, this);
        detector.setIsLongpressEnabled(false);
    }

    @Override
    public boolean onTouch(View view, MotionEvent event) {
        detector.onTouchEvent(event);
        return true;
    }

    @Override
    public boolean onDown(MotionEvent event) {
        decided = false;
        sliding = false;
        return true;
    }

    @Override
    public boolean onSingleTapConfirmed(MotionEvent event) {
        actions.tap();
        return true;
    }

    @Override
    public boolean onDoubleTap(MotionEvent event) {
        float third = picture.getWidth() / 3f;
        actions.doubleTap(event.getX() < third ? -1 : event.getX() > 2 * third ? 1 : 0);
        return true;
    }

    @Override
    public boolean onScroll(MotionEvent start, MotionEvent now, float distanceX, float distanceY) {
        int height = picture.getHeight();
        if (start == null || height <= 0 || now.getPointerCount() > 1) return false;
        if (!decided) {
            decided = true;
            // The first and last tenth belong to Android's own swipes (status bar, Home).
            sliding = Math.abs(distanceY) > Math.abs(distanceX)
                && start.getY() > height * 0.1f && start.getY() < height * 0.9f;
            leftHalf = start.getX() < picture.getWidth() / 2f;
            level = leftHalf ? brightness() : volume();
        }
        if (!sliding) return false;
        level = Math.max(0f, Math.min(1f, level + distanceY / (height * 0.8f)));
        if (leftHalf) setBrightness(level);
        else setVolume(level);
        return true;
    }

    private float brightness() {
        float own = activity.getWindow().getAttributes().screenBrightness;
        if (own >= 0f) return own;
        return Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128) / 255f;
    }

    /** Only this window: the phone's own brightness returns when the player closes. */
    private void setBrightness(float value) {
        WindowManager.LayoutParams window = activity.getWindow().getAttributes();
        window.screenBrightness = Math.max(0.01f, value);
        activity.getWindow().setAttributes(window);
        actions.brightness(Math.round(value * 100));
    }

    private float volume() {
        if (audio == null) return 0f;
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC)
            / (float) Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
    }

    private void setVolume(float value) {
        if (audio == null || audio.isVolumeFixed()) return;
        int step = Math.round(value * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
        try {
            if (step != audio.getStreamVolume(AudioManager.STREAM_MUSIC))
                audio.setStreamVolume(AudioManager.STREAM_MUSIC, step, 0);
        } catch (SecurityException doNotDisturb) {
            return;
        }
        actions.volume(Math.round(value * 100));
    }
}
