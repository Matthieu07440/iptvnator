package org.tvshell.iptvnator.ui;

import android.app.Activity;
import android.app.PendingIntent;
import android.app.PictureInPictureParams;
import android.app.RemoteAction;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Build;
import android.util.Rational;

import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;

import org.tvshell.iptvnator.Prefs;
import org.tvshell.iptvnator.R;

import java.util.ArrayList;
import java.util.List;

/** The player's small window on a phone or tablet, with its own buttons. Never used on a TV. */
@RequiresApi(Build.VERSION_CODES.O)
final class PlayerPictureInPicture {
    interface Actions {
        void playPause();

        void seekBy(long delta);
    }

    private static final String ACTION = "org.tvshell.iptvnator.PICTURE_IN_PICTURE";
    private static final int PLAY_PAUSE = 0;
    private static final int REWIND = 1;
    private static final int FORWARD = 2;

    private final Activity activity;
    private final boolean live;
    private final BroadcastReceiver receiver;
    private double aspect = 16.0 / 9;
    private boolean paused;

    static boolean supported(Context context) {
        return !Prefs.isTvDevice(context)
            && context.getPackageManager().hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE);
    }

    PlayerPictureInPicture(Activity activity, boolean live, Actions actions) {
        this.activity = activity;
        this.live = live;
        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                int button = intent.getIntExtra("button", PLAY_PAUSE);
                if (button == PLAY_PAUSE) actions.playPause();
                else actions.seekBy(button == REWIND ? -15_000 : 30_000);
            }
        };
        ContextCompat.registerReceiver(activity, receiver, new IntentFilter(ACTION),
            ContextCompat.RECEIVER_NOT_EXPORTED);
    }

    void close() {
        activity.unregisterReceiver(receiver);
    }

    /** @return false when the user or the device refuses the small window. */
    boolean enter(Double pictureAspect, boolean isPaused) {
        if (pictureAspect != null && pictureAspect > 0) aspect = pictureAspect;
        paused = isPaused;
        try {
            return activity.enterPictureInPictureMode(params());
        } catch (IllegalStateException | IllegalArgumentException refused) {
            return false;
        }
    }

    void setPaused(boolean value) {
        paused = value;
        if (activity.isInPictureInPictureMode()) activity.setPictureInPictureParams(params());
    }

    private PictureInPictureParams params() {
        List<RemoteAction> buttons = new ArrayList<>();
        if (!live) buttons.add(button(REWIND, android.R.drawable.ic_media_rew, R.string.mpv_rewind));
        buttons.add(paused
            ? button(PLAY_PAUSE, android.R.drawable.ic_media_play, R.string.mpv_play)
            : button(PLAY_PAUSE, android.R.drawable.ic_media_pause, R.string.mpv_pause));
        if (!live) buttons.add(button(FORWARD, android.R.drawable.ic_media_ff, R.string.mpv_forward));
        // Android refuses windows narrower than 1:2.39 or wider than 2.39:1.
        double shape = Math.max(0.42, Math.min(2.39, aspect));
        return new PictureInPictureParams.Builder()
            .setAspectRatio(new Rational((int) Math.round(shape * 1000), 1000))
            .setActions(buttons).build();
    }

    private RemoteAction button(int id, int icon, int label) {
        String text = activity.getString(label);
        PendingIntent tap = PendingIntent.getBroadcast(activity, id,
            new Intent(ACTION).setPackage(activity.getPackageName()).putExtra("button", id),
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        return new RemoteAction(Icon.createWithResource(activity, icon), text, text, tap);
    }
}
