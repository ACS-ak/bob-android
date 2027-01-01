package dev.bobdroid.bob;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Keeps the app process (and its embedded Bob server) alive while the local MCP endpoint is on.
 * Uses only platform Notification APIs; no AndroidX.
 */
public class BobMcpService extends Service {
    public static final String ACTION_START = "dev.bobdroid.bob.MCP_START";
    public static final String ACTION_STOP = "dev.bobdroid.bob.MCP_STOP";
    public static final String ACTION_STOPPED = "dev.bobdroid.bob.MCP_STOPPED";
    public static final String EXTRA_PORT = "port";
    private static final String CHANNEL = "bob_mcp";
    private static final int NOTIF_ID = 4202;
    private static volatile boolean running = false;
    private String port = "";
    private boolean silentStop = false;

    public static boolean isRunning() {
        return running;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Bob MCP server", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Shown while the local MCP endpoint is running");
                ch.setShowBadge(false);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0);
        PendingIntent content = PendingIntent.getActivity(this, 1, open, flags);
        PendingIntent stop = PendingIntent.getService(this, 2,
                new Intent(this, BobMcpService.class).setAction(ACTION_STOP), flags);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL)
                : new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.stat_notify_sync)
                .setContentTitle("Bob 3D MCP server")
                .setContentText("Running on 127.0.0.1" + (port.isEmpty() ? "" : ":" + port))
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .setContentIntent(content)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Stop", stop);
        if (Build.VERSION.SDK_INT >= 31) {
            // Show the FGS notification right away instead of Android's ~10 s deferral.
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            // Stops requested by the app UI already persisted mcpEnabled=false; only a stop from
            // the notification/system (no from_ui extra) must ask the server to disable MCP.
            silentStop = intent.getBooleanExtra("from_ui", false);
            stopClean();
            return START_NOT_STICKY;
        }
        if (intent != null && intent.getStringExtra(EXTRA_PORT) != null) {
            port = intent.getStringExtra(EXTRA_PORT);
        }
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIF_ID, buildNotification());
        }
        running = true;
        return START_STICKY;
    }

    private void stopClean() {
        boolean was = running;
        running = false;
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        stopSelf();
        if (was && !silentStop) {
            try { MainActivity.mcpServiceStopped(this); } catch (Throwable ignored) { }
            Intent done = new Intent(ACTION_STOPPED).setPackage(getPackageName());
            sendBroadcast(done);
        }
    }

    @Override
    public void onDestroy() {
        boolean was = running;
        running = false;
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        super.onDestroy();
        if (was && !silentStop) {
            try { MainActivity.mcpServiceStopped(this); } catch (Throwable ignored) { }
            Intent done = new Intent(ACTION_STOPPED).setPackage(getPackageName());
            sendBroadcast(done);
        }
        silentStop = false;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
