package il.moti.audiowa;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.OpenableColumns;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Runs the conversion as a foreground service, so it keeps going at full speed when the app
 * is in the background or the screen is off. Shows progress in a notification and, when done,
 * a notification with a "send in WhatsApp" button.
 */
public class ConvertService extends Service {

    static final String EXTRA_URIS = "uris";
    static final String ACTION_CANCEL = "il.moti.audiowa.CANCEL";
    static final String CH_PROGRESS = "progress";
    static final String CH_DONE = "done";
    static final int NOTIF_PROGRESS = 1;
    static final int NOTIF_DONE = 2;

    /** Shared state the activity shows. Changed only on the main thread. */
    static class Job {
        static boolean running;
        static float progress;
        static String fileLabel = "";
        static List<File> outputs = new ArrayList<>();
        static String error;
        static int bitrate;
        static String format = "";
        static long outputMs;
        static boolean copied;
        static long totalMs;
        static boolean hasResult;
        static Runnable listener;
        static Converter converter;

        static void changed() {
            if (listener != null) listener.run();
        }
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private NotificationManager nm;
    private int lastNotifPct = -1;

    static void start(Context ctx, List<Uri> uris) {
        Intent i = new Intent(ctx, ConvertService.class);
        i.putParcelableArrayListExtra(EXTRA_URIS, new ArrayList<>(uris));
        // Pass on our read permission for the shared recordings.
        ClipData cd = null;
        for (Uri u : uris) {
            if (cd == null) cd = ClipData.newRawUri("audio", u);
            else cd.addItem(new ClipData.Item(u));
        }
        i.setClipData(cd);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ctx.startForegroundService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        nm = getSystemService(NotificationManager.class);
        NotificationChannel p = new NotificationChannel(CH_PROGRESS, "התקדמות ההמרה", NotificationManager.IMPORTANCE_LOW);
        p.setShowBadge(false);
        nm.createNotificationChannel(p);
        nm.createNotificationChannel(new NotificationChannel(CH_DONE, "המרה הסתיימה", NotificationManager.IMPORTANCE_HIGH));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
            if (Job.converter != null) Job.converter.cancel();
            return START_NOT_STICKY;
        }
        startForeground(NOTIF_PROGRESS, progressNotification(0, "מתחיל…"), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        ArrayList<Uri> uris = intent == null ? null : intent.getParcelableArrayListExtra(EXTRA_URIS);
        if (uris == null || uris.isEmpty() || Job.running) {
            if (!Job.running) stopSelf();
            return START_NOT_STICKY;
        }
        nm.cancel(NOTIF_DONE);
        PowerManager pm = getSystemService(PowerManager.class);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "audiowa:convert");
        wakeLock.acquire(3 * 60 * 60 * 1000L);

        Job.running = true;
        Job.progress = 0;
        Job.error = null;
        Job.hasResult = false;
        Job.outputs = new ArrayList<>();
        Job.fileLabel = "";
        android.content.SharedPreferences prefs = getSharedPreferences(MainActivity.PREFS, MODE_PRIVATE);
        Job.converter = new Converter(this,
                prefs.getBoolean(MainActivity.PREF_BOOST, false),
                false) // shortening pauses: turned off by request
                .oneFile(prefs.getBoolean(MainActivity.PREF_ONE_FILE, true));
        Job.changed();
        final Converter conv = Job.converter;

        new Thread(() -> run(conv, uris), "convert").start();
        return START_NOT_STICKY;
    }

    private void run(Converter conv, List<Uri> uris) {
        File dir = OutputProvider.outDir(this);
        File[] old = dir.listFiles();
        if (old != null) for (File f : old) f.delete();
        List<File> all = new ArrayList<>();
        Set<String> used = new HashSet<>();
        String error = null;
        int lastBitrate = 0;
        long totalMs = 0;
        long outMs = 0;
        boolean allCopied = true;
        Set<String> formats = new java.util.LinkedHashSet<>();
        try {
            for (int k = 0; k < uris.size(); k++) {
                final int idx = k;
                final int count = uris.size();
                Uri u = uris.get(k);
                String base = unique(baseName(this, u), used);
                final String label = (count > 1 ? "קובץ " + (idx + 1) + " מתוך " + count + "\n" : "") + base;
                ui.post(() -> { Job.fileLabel = label; Job.changed(); });
                Converter.Result r = conv.convert(u, dir, base, f -> ui.post(() -> onProgress((idx + f) / count, base)));
                all.addAll(r.files);
                lastBitrate = r.bitrate;
                if (!r.format.isEmpty()) formats.add(r.format);
                totalMs += r.durationMs;
                outMs += r.outputMs;
                allCopied &= r.copied;
            }
        } catch (InterruptedException e) {
            error = "ההמרה בוטלה";
        } catch (Throwable e) {
            error = "לא הצלחתי להמיר את הקובץ.\n" + (e.getMessage() == null ? e.toString() : e.getMessage());
        }
        final String err = error;
        final int br = lastBitrate;
        final long ms = totalMs;
        final String fmt = String.join(", ", formats);
        final long oms = outMs;
        final boolean cp = allCopied && !all.isEmpty();
        ui.post(() -> { Job.format = fmt; Job.outputMs = oms; Job.copied = cp; done(all, err, br, ms); });
    }

    private void onProgress(float p, String name) {
        Job.progress = p;
        Job.changed();
        int pct = (int) (p * 100);
        if (pct != lastNotifPct) {
            lastNotifPct = pct;
            nm.notify(NOTIF_PROGRESS, progressNotification(pct, name));
        }
    }

    private void done(List<File> files, String error, int bitrate, long totalMs) {
        Job.running = false;
        Job.converter = null;
        Job.outputs = files;
        Job.error = error != null ? error : (files.isEmpty() ? "לא נוצר קובץ" : null);
        Job.bitrate = bitrate;
        Job.totalMs = totalMs;
        Job.hasResult = true;
        Job.progress = 1;
        Job.changed();
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        stopForeground(STOP_FOREGROUND_REMOVE);
        if (Job.error == null || !"ההמרה בוטלה".equals(Job.error)) nm.notify(NOTIF_DONE, doneNotification());
        stopSelf();
    }

    private PendingIntent openApp(String action, int req) {
        Intent i = new Intent(this, MainActivity.class);
        if (action != null) i.setAction(action);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(this, req, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification progressNotification(int pct, String name) {
        Intent cancel = new Intent(this, ConvertService.class).setAction(ACTION_CANCEL);
        PendingIntent cancelPi = PendingIntent.getService(this, 3, cancel, PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CH_PROGRESS)
                .setSmallIcon(R.drawable.ic_notif)
                .setContentTitle("ממיר… " + pct + "%")
                .setContentText(name)
                .setProgress(100, pct, false)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp(null, 1))
                .addAction(new Notification.Action.Builder(null, "ביטול", cancelPi).build())
                .build();
    }

    private Notification doneNotification() {
        Notification.Builder b = new Notification.Builder(this, CH_DONE)
                .setSmallIcon(R.drawable.ic_notif)
                .setAutoCancel(true)
                .setContentIntent(openApp(null, 1));
        if (Job.error != null) {
            b.setContentTitle("ההמרה נכשלה").setContentText(Job.error.replace('\n', ' '));
        } else {
            String names = Job.outputs.size() == 1 ? Job.outputs.get(0).getName() : Job.outputs.size() + " חלקים";
            b.setContentTitle("✓ ההקלטה מוכנה לשליחה")
                    .setContentText(names)
                    .addAction(new Notification.Action.Builder(null, "שלח בווצאפ",
                            openApp(MainActivity.ACTION_SEND_WA, 2)).build());
        }
        return b.build();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------- naming ----------

    static String baseName(Context ctx, Uri u) {
        String title = null, artist = null;
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            r.setDataSource(ctx, u);
            title = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE);
            artist = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
        } catch (Exception ignored) {
        } finally {
            try { r.release(); } catch (Exception ignored) { }
        }
        String now = new SimpleDateFormat("dd.MM.yy HH-mm", Locale.US).format(new Date());
        String name;
        if (notEmpty(title)) name = notEmpty(artist) ? title + " - " + artist : title;
        else if (notEmpty(artist)) name = artist + " " + now;
        else {
            name = displayName(ctx, u);
            if (name != null) {
                int dot = name.lastIndexOf('.');
                if (dot > 0) name = name.substring(0, dot);
            }
            if (!notEmpty(name) || name.matches("[0-9a-fA-F-]{16,}")) name = "הקלטה " + now;
        }
        name = name.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]", " ").replaceAll("\\s+", " ").trim();
        if (name.length() > 80) name = name.substring(0, 80).trim();
        return name.isEmpty() ? "הקלטה" : name;
    }

    private static boolean notEmpty(String s) {
        return s != null && !s.trim().isEmpty();
    }

    private static String unique(String base, Set<String> used) {
        String n = base;
        int i = 2;
        while (used.contains(n)) n = base + " (" + i++ + ")";
        used.add(n);
        return n;
    }

    private static String displayName(Context ctx, Uri u) {
        if ("file".equals(u.getScheme())) return u.getLastPathSegment();
        try (Cursor c = ctx.getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) return c.getString(0);
        } catch (Exception ignored) { }
        return u.getLastPathSegment();
    }
}
