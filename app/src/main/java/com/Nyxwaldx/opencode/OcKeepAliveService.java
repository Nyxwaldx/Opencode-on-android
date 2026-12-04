package com.Nyxwaldx.opencode;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.util.Log;

/**
 * Keeps the terminal sessions alive while the app is in the background.
 *
 * <p>wtermd/proot/opencode all run as child processes of this app, so Android is
 * free to freeze or kill the whole process as soon as the activity is no longer
 * visible. A foreground service pins the process, and (optionally) a partial
 * wake lock keeps the CPU running while the screen is off.
 */
public class OcKeepAliveService extends Service {

    private static final String TAG = "OcKeepAlive";

    public static final String ACTION_START = "com.Nyxwaldx.opencode.BG_START";
    public static final String ACTION_STOP_ALL = "com.Nyxwaldx.opencode.STOP_ALL";

    public static final String EXTRA_COUNT = "count";
    public static final String EXTRA_WAKE = "wake";

    private static final String CHANNEL_ID = "oc_background";
    private static final int NOTI_ID = 1001;

    private PowerManager.WakeLock wakeLock;
    private boolean foregroundStarted;

    // ------------------------------------------------------------- public API

    public static void ensureChannel(Context c) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm =
                (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null || nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(
                CHANNEL_ID, c.getString(R.string.bg_channel_name),
                NotificationManager.IMPORTANCE_LOW);
        ch.setDescription(c.getString(R.string.bg_channel_desc));
        ch.setShowBadge(false);
        ch.enableVibration(false);
        ch.setSound(null, null);
        nm.createNotificationChannel(ch);
    }

    /** Starts (or refreshes) the keep-alive notification. */
    public static void start(Context c, int count, boolean wake) {
        Intent i = new Intent(c, OcKeepAliveService.class)
                .setAction(ACTION_START)
                .putExtra(EXTRA_COUNT, Math.max(1, count))
                .putExtra(EXTRA_WAKE, wake);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i);
            else c.startService(i);
        } catch (Exception e) {
            // Background start restrictions (Android 12+ for targetSdk 31+);
            // our targetSdk is 28, but OEM ROMs are creative.
            Log.w(TAG, "startForegroundService failed: " + e);
        }
    }

    public static void stop(Context c) {
        try {
            c.stopService(new Intent(c, OcKeepAliveService.class));
        } catch (Exception ignored) {
        }
    }

    // ---------------------------------------------------------------- service

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        int count = intent == null ? 1 : intent.getIntExtra(EXTRA_COUNT, 1);
        boolean wake = intent == null || intent.getBooleanExtra(EXTRA_WAKE, true);
        ensureChannel(this);
        Notification n = buildNotification(count, wake);
        try {
            startForeground(NOTI_ID, n);
            foregroundStarted = true;
        } catch (Exception e) {
            Log.w(TAG, "startForeground failed: " + e);
        }
        setWakeLock(wake);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        setWakeLock(false);
        if (foregroundStarted) {
            try {
                stopForeground(true);
            } catch (Exception ignored) {
            }
            foregroundStarted = false;
        }
        super.onDestroy();
    }

    // ---------------------------------------------------------------- helpers

    private void setWakeLock(boolean on) {
        if (on) {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm == null) return;
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "OpenCode::background");
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                try {
                    wakeLock.acquire();
                } catch (Exception e) {
                    Log.w(TAG, "acquire wakelock failed: " + e);
                }
            }
        } else if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
    }

    private PendingIntent openIntent() {
        Intent i = new Intent(this, MainActivity.class);
        i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 0, i, flags);
    }

    private PendingIntent stopAllIntent() {
        Intent i = new Intent(ACTION_STOP_ALL).setPackage(getPackageName());
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getBroadcast(this, 1, i, flags);
    }

    private Notification buildNotification(int count, boolean wake) {
        String text = count + " 个会话运行中" + (wake ? " · CPU 保持唤醒" : "");
        Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setSmallIcon(R.drawable.ic_stat_terminal)
                .setContentTitle(getString(R.string.bg_title))
                .setContentText(text)
                .setTicker(getString(R.string.bg_title))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setColor(0xFF2D5C8A)
                .setContentIntent(openIntent());
        // Deprecated since API 23 but still the simplest way to support API 24.
        b.addAction(0, getString(R.string.bg_stop_all), stopAllIntent());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            b.setVisibility(Notification.VISIBILITY_PUBLIC);
        }
        return b.build();
    }
}
