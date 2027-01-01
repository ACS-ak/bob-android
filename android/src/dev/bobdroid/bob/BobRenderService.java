// SPDX-License-Identifier: Apache-2.0
// Foreground service used while "Background rendering" is enabled: shows a live progress
// notification (phase title, progress bar, elapsed/ETA, Cancel) and a dismissible
// "Export ready" notification with a Share action when the export finishes.
package dev.bobdroid.bob;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import org.json.JSONObject;

public class BobRenderService extends Service {
    public static final String ACTION_START = "dev.bobdroid.bob.RENDER_START";
    public static final String ACTION_UPDATE = "dev.bobdroid.bob.RENDER_UPDATE";
    public static final String ACTION_FINISH = "dev.bobdroid.bob.RENDER_FINISH";
    public static final String ACTION_CANCEL = "dev.bobdroid.bob.RENDER_CANCEL";
    public static final String ACTION_CANCELLED = "dev.bobdroid.bob.RENDER_CANCELLED";

    public static final String EXTRA_JOB = "job";
    public static final String EXTRA_FORMAT = "format";
    public static final String EXTRA_DATA = "data";

    private static final String CHANNEL = "bob_exports";
    private static final int FGS_ID = 4300;
    private static final int DONE_ID = 4301;

    private static volatile boolean running = false;
    private static volatile String activeJob = "";
    private static volatile String format = "";
    private String job = "";
    private String fmt = "";
    private long startMs = 0;
    private long lastNotifyMs = 0;
    private String lastTitle = "";
    private int lastPct = -1;
    private boolean cancelledShown = false;

    public static boolean isRunning() { return running; }

    public static void start(Context ctx, String jobId, String format) {
        Intent i = new Intent(ctx, BobRenderService.class).setAction(ACTION_START)
                .putExtra(EXTRA_JOB, jobId == null ? "" : jobId)
                .putExtra(EXTRA_FORMAT, format == null ? "" : format);
        try {
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
            else ctx.startService(i);
        } catch (RuntimeException ignored) { }
    }

    public static void update(Context ctx, String json) {
        if (!running) return;
        Intent i = new Intent(ctx, BobRenderService.class).setAction(ACTION_UPDATE).putExtra(EXTRA_DATA, json == null ? "{}" : json);
        try { ctx.startService(i); } catch (RuntimeException ignored) { }
    }

    public static void finish(Context ctx, String json) {
        if (!running) return;
        Intent i = new Intent(ctx, BobRenderService.class).setAction(ACTION_FINISH).putExtra(EXTRA_DATA, json == null ? "{}" : json);
        try { ctx.startService(i); } catch (RuntimeException ignored) { }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Exports", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Rendering progress and finished exports");
                ch.setShowBadge(true);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private int icon() { return android.R.drawable.stat_sys_download; }

    private PendingIntent openApp() {
        Intent open = new Intent(this, MainActivity.class);
        open.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 10, open, flags);
    }

    private Notification buildProgress(String title, String detail, int pct, boolean indeterminate) {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent cancel = PendingIntent.getService(this, 11,
                new Intent(this, BobRenderService.class).setAction(ACTION_CANCEL).putExtra(EXTRA_JOB, job), flags);
        Notification.Builder b = new Notification.Builder(this, CHANNEL)
                .setSmallIcon(icon())
                .setContentTitle(title)
                .setContentText(detail)
                .setStyle(new Notification.BigTextStyle().bigText(detail))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_PROGRESS)
                .setContentIntent(openApp())
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancel);
        if (indeterminate) b.setProgress(0, 0, true);
        else b.setProgress(100, Math.max(0, Math.min(100, pct)), false);
        if (Build.VERSION.SDK_INT >= 31) b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return b.build();
    }

    private static String fmtTime(long ms) {
        long s = Math.max(0, Math.round(ms / 1000.0));
        return (s / 60) + ":" + String.format(java.util.Locale.US, "%02d", s % 60);
    }

    private String progressTitle(String phase, int done, int total, int pct) {
        String f = fmt == null || fmt.isEmpty() ? "FILE" : fmt.toUpperCase(java.util.Locale.US);
        if ("encode".equals(phase)) {
            return total > 0 ? "Encoding " + f + " (" + done + "/" + total + ")" : "Encoding " + f + " (" + Math.max(0, pct) + "%)";
        }
        if ("save".equals(phase) || "saving".equals(phase)) return "Saving " + f;
        if (total > 0) return "Rendering " + f + " (" + done + "/" + total + ")";
        return "Rendering " + f + " (" + Math.max(0, pct) + "%)";
    }

    private String progressDetail(int pct) {
        long el = System.currentTimeMillis() - startMs;
        String eta = "—";
        if (pct >= 3 && pct < 100) eta = fmtTime((long) (el * (100 - pct) / (double) pct));
        else if (pct >= 100) eta = "0:00";
        return "Elapsed " + fmtTime(el) + " · ETA " + eta;
    }

    private void postProgress(String title, String detail, int pct, boolean indeterminate, boolean force) {
        long now = System.currentTimeMillis();
        if (!force && title.equals(lastTitle) && pct == lastPct && now - lastNotifyMs < 900) return;
        lastTitle = title; lastPct = pct; lastNotifyMs = now;
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm == null) return;
        Notification n = buildProgress(title, detail, pct, indeterminate);
        if (Build.VERSION.SDK_INT >= 29) startForeground(FGS_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        else startForeground(FGS_ID, n);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            stopClean();
            return START_NOT_STICKY;
        }
        String action = intent.getAction() == null ? "" : intent.getAction();
        if (ACTION_START.equals(action)) {
            job = intent.getStringExtra(EXTRA_JOB);
            if (job == null) job = "";
            fmt = intent.getStringExtra(EXTRA_FORMAT);
            if (fmt == null) fmt = "";
            activeJob = job;
            format = fmt;
            running = true;
            startMs = System.currentTimeMillis();
            lastTitle = ""; lastPct = -1; lastNotifyMs = 0; cancelledShown = false;
            postProgress(progressTitle("render", 0, 0, 0), progressDetail(0), 0, true, true);
            return START_NOT_STICKY;
        }
        if (ACTION_UPDATE.equals(action)) {
            String data = intent.getStringExtra(EXTRA_DATA);
            try {
                JSONObject o = new JSONObject(data == null ? "{}" : data);
                String j = o.optString("job", "");
                if (activeJob.isEmpty() || (!j.isEmpty() && !j.equals(activeJob))) return START_NOT_STICKY;
                if (cancelledShown) return START_NOT_STICKY;
                String phase = o.optString("phase", "render");
                int done = o.optInt("done", 0);
                int total = o.optInt("total", 0);
                int pct = o.optInt("pct", 0);
                pct = Math.max(0, Math.min(100, pct));
                String title = progressTitle(phase, done, total, pct);
                postProgress(title, progressDetail(pct), pct, false, false);
            } catch (Exception ignored) { }
            return START_NOT_STICKY;
        }
        if (ACTION_CANCEL.equals(action)) {
            String j = intent.getStringExtra(EXTRA_JOB);
            if (j != null && !j.isEmpty() && !j.equals(activeJob)) return START_NOT_STICKY;
            if (!activeJob.isEmpty() && !cancelledShown) {
                cancelledShown = true;
                postProgress("Cancelling export…", "Cleaning up temporary files", lastPct < 0 ? 0 : lastPct, false, true);
                Intent out = new Intent(ACTION_CANCELLED).setPackage(getPackageName()).putExtra(EXTRA_JOB, activeJob);
                sendBroadcast(out);
            }
            return START_NOT_STICKY;
        }
        if (ACTION_FINISH.equals(action)) {
            String data = intent.getStringExtra(EXTRA_DATA);
            JSONObject o;
            try { o = new JSONObject(data == null ? "{}" : data); } catch (Exception e) { o = new JSONObject(); }
            String j = o.optString("job", "");
            if (!activeJob.isEmpty() && !j.isEmpty() && !j.equals(activeJob)) return START_NOT_STICKY;
            boolean ok = o.optBoolean("ok", false);
            String name = o.optString("name", "");
            long size = o.optLong("size", 0);
            String mime = o.optString("mime", "application/octet-stream");
            String error = o.optString("error", "");
            running = false;
            activeJob = "";
            if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
            else stopForeground(true);
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                if (ok) nm.notify(DONE_ID, buildDone(name, size, mime));
                else if (!cancelledShown && !error.isEmpty()) nm.notify(DONE_ID, buildFailed(error));
            }
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_NOT_STICKY;
    }

    private Notification buildDone(String name, long size, String mime) {
        Intent share = new Intent(this, MainActivity.class);
        share.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        share.putExtra(MainActivity.EXTRA_SHARE_NAME, name);
        share.putExtra(MainActivity.EXTRA_SHARE_MIME, mime);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 20, share, flags);
        PendingIntent action = PendingIntent.getActivity(this, 21, new Intent(share), flags);
        String text = "Saved " + name + " (" + MainActivity.fmtSize(size) + ") — tap to share";
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Export ready")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(pi)
                .addAction(android.R.drawable.ic_menu_share, "Share", action)
                .build();
    }

    private Notification buildFailed(String error) {
        String text = error.length() > 300 ? error.substring(0, 300) + "…" : error;
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(android.R.drawable.stat_notify_error)
                .setContentTitle("Export failed")
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openApp())
                .build();
    }

    private void stopClean() {
        running = false;
        activeJob = "";
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        running = false;
        if (activeJob.equals(job) || activeJob.isEmpty()) activeJob = "";
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
