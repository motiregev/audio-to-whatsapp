package il.moti.audiowa;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadataRetriever;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.Parcelable;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 1;
    private static final int GREEN = Color.parseColor("#25D366");
    private static final int DARK_GREEN = Color.parseColor("#075E54");
    private static final int TEXT = Color.parseColor("#111B21");
    private static final int MUTED = Color.parseColor("#667781");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView status, details;
    private ProgressBar progress;
    private Button cancelBtn, whatsappBtn, shareBtn, saveBtn, pickBtn, updateBtn, renameBtn;
    private TextView versionText;
    private String updateUrl;
    private int updateBuild;
    private boolean downloading;
    private static final String RELEASE_API = "https://api.github.com/repos/motiregev/audio-to-whatsapp/releases/tags/latest";
    private LinearLayout filesBox;
    private boolean busy;
    private final List<File> outputs = new ArrayList<>();
    private MediaPlayer player;
    private File playing;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        buildUi();
        render();
        handleIntent(getIntent());
        checkForUpdate(false);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    @Override
    protected void onDestroy() {
        stopPlayer();
        super.onDestroy();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ConvertService.Job.listener = this::render;
        render();
    }

    @Override
    protected void onPause() {
        if (ConvertService.Job.listener != null) ConvertService.Job.listener = null;
        super.onPause();
    }

    // ---------- UI ----------

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setLayoutDirection(View.LAYOUT_DIRECTION_RTL);

        TextView bar = new TextView(this);
        bar.setText(getString(R.string.app_name));
        bar.setTextColor(Color.WHITE);
        bar.setTextSize(22);
        bar.setTypeface(Typeface.DEFAULT_BOLD);
        bar.setBackgroundColor(DARK_GREEN);
        bar.setPadding(dp(20), dp(18), dp(20), dp(18));
        bar.setGravity(Gravity.START);
        root.addView(bar, new LinearLayout.LayoutParams(-1, -2));

        ScrollView scroll = new ScrollView(this);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setPadding(dp(16), dp(16), dp(16), dp(24));
        scroll.addView(col);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));

        updateBtn = button("", Color.parseColor("#FFB300"), TEXT);
        updateBtn.setVisibility(View.GONE);
        updateBtn.setOnClickListener(v -> downloadAndInstall());
        LinearLayout.LayoutParams up = lp(-1, dp(56), 0);
        up.bottomMargin = dp(14);
        col.addView(updateBtn, up);

        LinearLayout card = card();
        status = text(20, TEXT, true);
        details = text(15, MUTED, false);
        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(1000);
        progress.setProgressTintList(android.content.res.ColorStateList.valueOf(GREEN));
        card.addView(status);
        card.addView(details, lp(-1, -2, 6));
        card.addView(progress, lp(-1, dp(14), 14));
        cancelBtn = button("ביטול", Color.WHITE, TEXT);
        cancelBtn.setOnClickListener(v -> { if (ConvertService.Job.converter != null) ConvertService.Job.converter.cancel(); });
        card.addView(cancelBtn, lp(-1, -2, 8));
        col.addView(card);

        filesBox = new LinearLayout(this);
        filesBox.setOrientation(LinearLayout.VERTICAL);
        col.addView(filesBox, lp(-1, -2, 12));

        whatsappBtn = button("שלח בווצאפ", GREEN, Color.WHITE);
        whatsappBtn.setTextSize(20);
        whatsappBtn.setOnClickListener(v -> shareToWhatsApp());
        col.addView(whatsappBtn, lp(-1, dp(64), 16));

        shareBtn = button("שתף לאפליקציה אחרת…", Color.WHITE, DARK_GREEN);
        shareBtn.setOnClickListener(v -> startActivity(Intent.createChooser(buildShareIntent(), "שתף את ההקלטה")));
        col.addView(shareBtn, lp(-1, dp(52), 10));

        renameBtn = button("✎ שנה את שם הקובץ", Color.WHITE, DARK_GREEN);
        renameBtn.setOnClickListener(v -> renameDialog());
        col.addView(renameBtn, lp(-1, dp(52), 10));

        saveBtn = button("שמור בטלפון (תיקיית מוזיקה)", Color.WHITE, DARK_GREEN);
        saveBtn.setOnClickListener(v -> saveToPhone());
        col.addView(saveBtn, lp(-1, dp(52), 10));

        pickBtn = button("בחר הקלטה מהטלפון", Color.WHITE, TEXT);
        pickBtn.setOnClickListener(v -> pickFile());
        col.addView(pickBtn, lp(-1, dp(52), 24));

        col.addView(settingsCard(), lp(-1, -2, 0));

        TextView help = text(14, MUTED, false);
        help.setText("איך משתמשים:\n"
                + "1. באפליקציה שמקליטה, לוחצים \"שיתוף\" על ההקלטה ובוחרים \"ממיר לווצאפ\".\n"
                + "2. האפליקציה מזהה לבד את סוג הקובץ (OGG, OPUS, MP3, M4A, WAV, AMR, FLAC וגם סרטונים) וממירה לבד – לקובץ M4A שכל טלפון ומחשב פותחים, תמיד מתחת ל-16 מגה.\n"
                + "3. לוחצים \"שלח בווצאפ\" ובוחרים למי.\n\n"
                + "הקלטה ארוכה מאוד (מעל כשעתיים) נשלחת כקובץ אחד כמסמך בווצאפ (או מתחלקת לחלקים, לפי ההגדרות).\n\nאפשר לצאת מהאפליקציה בזמן ההמרה – היא ממשיכה ברקע, ומגיעה הודעה עם כפתור \"שלח בווצאפ\" כשהיא מוכנה.");
        col.addView(help, lp(-1, -2, 20));

        versionText = text(13, MUTED, false);
        versionText.setText("גרסה " + currentBuild() + " · לחץ כאן לבדיקת עדכונים");
        versionText.setPadding(0, dp(12), 0, dp(12));
        versionText.setOnClickListener(v -> checkForUpdate(true));
        col.addView(versionText, lp(-1, -2, 16));

        setContentView(root);
    }

    private LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(dp(14));
        c.setBackground(bg);
        c.setElevation(dp(2));
        return c;
    }

    private TextView text(int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setTextDirection(View.TEXT_DIRECTION_RTL);
        t.setGravity(Gravity.START);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    private Button button(String label, int bg, int fg) {
        Button btn = new Button(this);
        btn.setText(label);
        btn.setAllCaps(false);
        btn.setTextSize(17);
        btn.setTextColor(fg);
        btn.setTypeface(Typeface.DEFAULT_BOLD);
        GradientDrawable d = new GradientDrawable();
        d.setColor(bg);
        d.setCornerRadius(dp(26));
        if (bg == Color.WHITE) d.setStroke(dp(1), Color.parseColor("#D1D7DB"));
        btn.setBackground(d);
        btn.setStateListAnimator(null);
        return btn;
    }

    private LinearLayout.LayoutParams lp(int w, int h, int topDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h);
        p.topMargin = dp(topDp);
        return p;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void showIdle() {
        status.setText("שתף לכאן הקלטה");
        details.setText("או בחר קובץ מהטלפון בכפתור למטה.");
        progress.setVisibility(View.GONE);
        cancelBtn.setVisibility(View.GONE);
        setResultButtons(false);
    }

    private void setResultButtons(boolean on) {
        int v = on ? View.VISIBLE : View.GONE;
        whatsappBtn.setVisibility(v);
        shareBtn.setVisibility(v);
        saveBtn.setVisibility(v);
        renameBtn.setVisibility(v);
        filesBox.setVisibility(v);
        pickBtn.setText(on ? "המר הקלטה אחרת" : "בחר הקלטה מהטלפון");
    }

    // ---------- In-app update (from the "latest" GitHub release) ----------

    private long currentBuild() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).getLongVersionCode();
        } catch (Exception e) {
            return 0;
        }
    }

    private void checkForUpdate(boolean manual) {
        if (manual) versionText.setText("בודק עדכונים…");
        new Thread(() -> {
            String msg = null;
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(RELEASE_API).openConnection();
                c.setRequestProperty("Accept", "application/vnd.github+json");
                c.setConnectTimeout(10000);
                c.setReadTimeout(15000);
                InputStream in = c.getInputStream();
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                in.close();
                JSONObject j = new JSONObject(bo.toString("UTF-8"));
                Matcher m = Pattern.compile("build (\\d+)").matcher(j.optString("name"));
                JSONArray assets = j.getJSONArray("assets");
                String url = null;
                for (int i = 0; i < assets.length(); i++) {
                    String u = assets.getJSONObject(i).getString("browser_download_url");
                    if (u.endsWith(".apk")) url = u;
                }
                if (m.find() && url != null) {
                    int latest = Integer.parseInt(m.group(1));
                    if (latest > currentBuild()) {
                        final String fu = url;
                        ui.post(() -> showUpdate(fu, latest));
                    } else {
                        msg = "יש לך את הגרסה האחרונה";
                    }
                }
            } catch (Exception e) {
                msg = "אין חיבור לבדיקת עדכונים";
            }
            final String fm = msg;
            ui.post(() -> {
                versionText.setText("גרסה " + currentBuild() + " · לחץ כאן לבדיקת עדכונים");
                if (manual && fm != null) Toast.makeText(this, fm, Toast.LENGTH_SHORT).show();
            });
        }).start();
    }

    private void showUpdate(String url, int build) {
        updateUrl = url;
        updateBuild = build;
        updateBtn.setText("⬆ יש גרסה חדשה – לחץ לעדכון");
        updateBtn.setVisibility(View.VISIBLE);
    }

    private File updateFile() {
        return new File(OutputProvider.updateDir(this), "audio-to-whatsapp-" + updateBuild + ".apk");
    }

    private void downloadAndInstall() {
        if (downloading || updateUrl == null) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            Toast.makeText(this, "אשר \"התקנת אפליקציות\" לממיר, חזור ולחץ שוב על העדכון", Toast.LENGTH_LONG).show();
            startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + getPackageName())));
            return;
        }
        File f = updateFile();
        if (f.exists() && f.length() > 0) {
            install(f);
            return;
        }
        downloading = true;
        updateBtn.setText("מוריד עדכון…");
        new Thread(() -> {
            File tmp = new File(f.getPath() + ".part");
            boolean ok = false;
            try {
                File[] old = OutputProvider.updateDir(this).listFiles();
                if (old != null) for (File o : old) o.delete();
                HttpURLConnection c = (HttpURLConnection) new URL(updateUrl).openConnection();
                c.setInstanceFollowRedirects(true);
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                long total = c.getContentLengthLong();
                try (InputStream in = c.getInputStream(); OutputStream out = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[65536];
                    long got = 0;
                    int n;
                    int lastPct = -1;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n);
                        got += n;
                        if (total > 0) {
                            int pct = (int) (100 * got / total);
                            if (pct != lastPct) {
                                lastPct = pct;
                                ui.post(() -> updateBtn.setText("מוריד עדכון… " + pct + "%"));
                            }
                        }
                    }
                }
                ok = tmp.renameTo(f);
            } catch (Exception e) {
                tmp.delete();
            }
            final boolean fok = ok;
            ui.post(() -> {
                downloading = false;
                if (fok) {
                    updateBtn.setText("⬆ התקן את העדכון");
                    install(f);
                } else {
                    updateBtn.setText("⬆ ההורדה נכשלה – לחץ לנסות שוב");
                }
            });
        }).start();
    }

    private void install(File apk) {
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(OutputProvider.uriFor(apk), "application/vnd.android.package-archive");
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            startActivity(i);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, "לא ניתן לפתוח את ההתקנה", Toast.LENGTH_SHORT).show();
        }
    }

    // ---------- Input ----------

    private void handleIntent(Intent in) {
        if (in == null) return;
        List<Uri> uris = new ArrayList<>();
        String action = in.getAction();
        if (ACTION_SEND_WA.equals(action)) {
            in.setAction(Intent.ACTION_MAIN);
            getSystemService(android.app.NotificationManager.class).cancel(ConvertService.NOTIF_DONE);
            render();
            shareToWhatsApp();
            return;
        }
        if (Intent.ACTION_SEND.equals(action)) {
            Parcelable p = in.getParcelableExtra(Intent.EXTRA_STREAM);
            if (p instanceof Uri) uris.add((Uri) p);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Parcelable> list = in.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (list != null) for (Parcelable p : list) if (p instanceof Uri) uris.add((Uri) p);
        } else if (Intent.ACTION_VIEW.equals(action) && in.getData() != null) {
            uris.add(in.getData());
        }
        if (uris.isEmpty() && in.getClipData() != null && !Intent.ACTION_MAIN.equals(action)) {
            ClipData cd = in.getClipData();
            for (int i = 0; i < cd.getItemCount(); i++) {
                Uri u = cd.getItemAt(i).getUri();
                if (u != null) uris.add(u);
            }
        }
        if (!uris.isEmpty()) {
            // Don't re-run the same share when the activity is recreated.
            in.setAction(Intent.ACTION_MAIN);
            start(uris);
        }
    }

    private void pickFile() {
        if (busy) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"audio/*", "application/ogg", "video/*"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_PICK);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (!uris.isEmpty()) start(uris);
    }

    // ---------- Conversion ----------

    static final String ACTION_SEND_WA = "il.moti.audiowa.SEND_WA";
    static final String PREFS = "settings";
    static final String PREF_BOOST = "boost";
    static final String PREF_ONE_FILE = "oneFile";
    /** WhatsApp sends audio only up to 16 MB; anything bigger is shared as a document. */
    static final long WA_AUDIO_LIMIT = 16L * 1024 * 1024 - 64 * 1024;
    private List<File> renderedFiles;

    private void start(List<Uri> uris) {
        if (ConvertService.Job.running) {
            Toast.makeText(this, "ממתין לסיום ההמרה הנוכחית", Toast.LENGTH_SHORT).show();
            return;
        }
        stopPlayer();
        if (android.os.Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 5);
        }
        ConvertService.start(this, uris);
        render();
    }

    /** Shows the current state of the conversion (it runs in ConvertService, also in the background). */
    private void render() {
        if (ConvertService.Job.running) {
            busy = true;
            pickBtn.setEnabled(false);
            progress.setVisibility(View.VISIBLE);
            progress.setProgress((int) (1000 * ConvertService.Job.progress));
            cancelBtn.setVisibility(View.VISIBLE);
            status.setText("ממיר… " + (int) (100 * ConvertService.Job.progress) + "%");
            details.setText(ConvertService.Job.fileLabel
                    + "\n\nאפשר לצאת מהאפליקציה או לכבות מסך – ההמרה ממשיכה, ותקבל הודעה כשהיא מוכנה.");
            setResultButtons(false);
            outputs.clear();
            renderedFiles = null;
            return;
        }
        busy = false;
        pickBtn.setEnabled(true);
        progress.setVisibility(View.GONE);
        cancelBtn.setVisibility(View.GONE);
        List<File> files;
        String title;
        String info = "";
        if (ConvertService.Job.hasResult) {
            if (ConvertService.Job.error != null) {
                status.setText(ConvertService.Job.error);
                details.setText("");
                outputs.clear();
                setResultButtons(false);
                return;
            }
            files = ConvertService.Job.outputs;
            long total = 0;
            for (File f : files) total += f.length();
            title = files.size() == 1 ? "✓ מוכן לשליחה" : "✓ מוכן לשליחה – " + files.size() + " חלקים";
            long outMs = ConvertService.Job.outputMs;
            String len = formatDuration(ConvertService.Job.totalMs);
            if (outMs > 0 && outMs < ConvertService.Job.totalMs - 5000)
                len = formatDuration(outMs) + " (קוצר מ-" + len + ")";
            info = String.format(Locale.US, "אורך %s · איכות %d kbps · סה\"כ %.1f מגה",
                    len, ConvertService.Job.bitrate / 1000, total / 1048576.0);
            boolean asDoc = false;
            for (File f : files) asDoc |= f.length() > WA_AUDIO_LIMIT;
            if (asDoc) info += "\nגדול מ-16 מגה – יישלח בווצאפ כמסמך (נפתח ומתנגן כרגיל).";
            if (ConvertService.Job.copied) info = "הקובץ כבר מתאים לווצאפ, אז הוא נשלח כמו שהוא – בלי המרה.\n" + info;
            if (!ConvertService.Job.format.isEmpty()) info = "סוג הקובץ המקורי: " + ConvertService.Job.format + "\n" + info;
        } else {
            // App was reopened: show the last converted files, if any are still here.
            File[] last = OutputProvider.outDir(this).listFiles((d, n) -> n.endsWith(".m4a") || n.endsWith(".mp3"));
            if (last == null || last.length == 0) {
                showIdle();
                return;
            }
            java.util.Arrays.sort(last);
            files = new ArrayList<>(java.util.Arrays.asList(last));
            title = "ההמרה האחרונה – מוכנה לשליחה";
        }
        status.setText(title);
        details.setText(info);
        if (!files.equals(renderedFiles)) {
            outputs.clear();
            outputs.addAll(files);
            renderedFiles = new ArrayList<>(files);
            buildFileRows();
        }
        setResultButtons(true);
    }

    private void buildFileRows() {
        filesBox.removeAllViews();
        for (File f : outputs) {
            LinearLayout row = card();
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), dp(12), dp(14), dp(12));
            TextView name = text(15, TEXT, false);
            name.setText(f.getName() + "\n" + String.format(Locale.US, "%.1f מגה", f.length() / 1048576.0));
            row.addView(name, new LinearLayout.LayoutParams(0, -2, 1));
            Button play = button("▶ האזן", Color.WHITE, DARK_GREEN);
            play.setTextSize(14);
            play.setOnClickListener(v -> togglePlay(f, (Button) v));
            row.addView(play, new LinearLayout.LayoutParams(dp(100), dp(44)));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, -2);
            p.bottomMargin = dp(8);
            filesBox.addView(row, p);
        }
    }

    private static String formatDuration(long ms) {
        long s = ms / 1000;
        long h = s / 3600, m = (s % 3600) / 60, sec = s % 60;
        return h > 0 ? String.format(Locale.US, "%d:%02d:%02d", h, m, sec) : String.format(Locale.US, "%d:%02d", m, sec);
    }

    // ---------- Output ----------

    private Intent buildShareIntent() {
        Intent s;
        ContentResolver cr = getContentResolver();
        if (outputs.size() == 1) {
            Uri u = OutputProvider.uriFor(outputs.get(0));
            s = new Intent(Intent.ACTION_SEND);
            s.putExtra(Intent.EXTRA_STREAM, u);
            s.setClipData(ClipData.newUri(cr, outputs.get(0).getName(), u));
        } else {
            ArrayList<Uri> list = new ArrayList<>();
            ClipData cd = null;
            for (File f : outputs) {
                Uri u = OutputProvider.uriFor(f);
                list.add(u);
                if (cd == null) cd = ClipData.newUri(cr, f.getName(), u);
                else cd.addItem(new ClipData.Item(u));
            }
            s = new Intent(Intent.ACTION_SEND_MULTIPLE);
            s.putParcelableArrayListExtra(Intent.EXTRA_STREAM, list);
            s.setClipData(cd);
        }
        s.setType(mimeFor(outputs));
        s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        return s;
    }

    private static String mimeFor(List<File> files) {
        boolean mp3 = false, m4a = false;
        for (File f : files) {
            if (f.getName().endsWith(".mp3")) mp3 = true;
            else m4a = true;
        }
        for (File f : files) {
            // Too big for a WhatsApp audio message: share it as a document instead.
            if (f.length() > WA_AUDIO_LIMIT) return "application/octet-stream";
        }
        return mp3 && m4a ? "audio/*" : mp3 ? "audio/mpeg" : "audio/mp4";
    }

    // ---------- Settings ----------

    private View settingsCard() {
        LinearLayout c = card();
        TextView t = text(17, TEXT, true);
        t.setText("הגדרות");
        c.addView(t);
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        c.addView(settingSwitch(prefs, PREF_BOOST, "הגברת הקלטות חלשות",
                false, "מגביר הקלטה חלשה לעוצמה רגילה, כמו להגביר ווליום – בלי עיוות ובלי צרימות. בהקלטה שכבר חזקה כמעט לא משנה."), lp(-1, -2, 12));
        c.addView(settingSwitch(prefs, PREF_ONE_FILE, "הקלטה ארוכה מאוד – קובץ אחד כמסמך", true,
                "הקלטה שלא נכנסת ב-16 מגה (מעל כשעתיים) נשארת קובץ אחד באיכות טובה, ונשלחת בווצאפ כמסמך במקום להתחלק לחלקים."), lp(-1, -2, 12));
        TextView note = text(13, MUTED, false);
        note.setText("כשההגברה דלוקה, גם קובץ MP3/M4A קטן עובר המרה (כדי להגביר אותו).");
        c.addView(note, lp(-1, -2, 10));
        return c;
    }

    private View settingSwitch(android.content.SharedPreferences prefs, String key, String title, boolean def, String desc) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setText(title);
        sw.setTextSize(16);
        sw.setTextColor(TEXT);
        sw.setChecked(prefs.getBoolean(key, def));
        sw.setOnCheckedChangeListener((b, on) -> prefs.edit().putBoolean(key, on).apply());
        box.addView(sw, new LinearLayout.LayoutParams(-1, -2));
        TextView d = text(13, MUTED, false);
        d.setText(desc);
        box.addView(d);
        return box;
    }

    // ---------- Rename ----------

    private void renameDialog() {
        if (outputs.isEmpty()) return;
        String cur = outputs.get(0).getName().replaceAll("\\.(m4a|mp3)$", "").replaceAll(" - חלק \\d+$", "");
        android.widget.EditText et = new android.widget.EditText(this);
        et.setText(cur);
        et.setSelectAllOnFocus(true);
        et.setTextDirection(View.TEXT_DIRECTION_RTL);
        et.setSingleLine(true);
        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(dp(20), dp(8), dp(20), 0);
        wrap.addView(et, new LinearLayout.LayoutParams(-1, -2));
        new android.app.AlertDialog.Builder(this)
                .setTitle("שם הקובץ")
                .setView(wrap)
                .setPositiveButton("שמור", (d, w) -> doRename(et.getText().toString()))
                .setNegativeButton("ביטול", null)
                .show();
        et.requestFocus();
    }

    private void doRename(String name) {
        name = name.replaceAll("[\\\\/:*?\"<>|\\n\\r\\t]", " ").replaceAll("\\s+", " ").trim();
        if (name.length() > 80) name = name.substring(0, 80).trim();
        if (name.isEmpty()) return;
        stopPlayer();
        List<File> renamed = new ArrayList<>();
        boolean ok = true;
        for (int i = 0; i < outputs.size(); i++) {
            File f = outputs.get(i);
            String ext = f.getName().endsWith(".mp3") ? ".mp3" : ".m4a";
            String n = outputs.size() == 1 ? name + ext : name + " - חלק " + (i + 1) + ext;
            File nf = new File(f.getParentFile(), n);
            if (nf.equals(f)) {
                renamed.add(f);
            } else if (f.renameTo(nf)) {
                renamed.add(nf);
            } else {
                renamed.add(f);
                ok = false;
            }
        }
        if (ConvertService.Job.hasResult) ConvertService.Job.outputs = renamed;
        outputs.clear();
        outputs.addAll(renamed);
        renderedFiles = null;
        render();
        Toast.makeText(this, ok ? "השם עודכן" : "לא הצלחתי לשנות את השם", Toast.LENGTH_SHORT).show();
    }

    private void shareToWhatsApp() {
        if (outputs.isEmpty()) return;
        stopPlayer();
        for (String pkg : new String[]{"com.whatsapp", "com.whatsapp.w4b"}) {
            Intent s = buildShareIntent();
            s.setPackage(pkg);
            try {
                startActivity(s);
                return;
            } catch (ActivityNotFoundException ignored) {
            }
        }
        Toast.makeText(this, "ווצאפ לא נמצא – בחר אפליקציה", Toast.LENGTH_SHORT).show();
        startActivity(Intent.createChooser(buildShareIntent(), "שתף את ההקלטה"));
    }

    private void saveToPhone() {
        int ok = 0;
        for (File f : outputs) {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Audio.Media.DISPLAY_NAME, f.getName());
            v.put(MediaStore.Audio.Media.MIME_TYPE, f.getName().endsWith(".mp3") ? "audio/mpeg" : "audio/mp4");
            v.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/ממיר לווצאפ");
            v.put(MediaStore.Audio.Media.IS_PENDING, 1);
            ContentResolver cr = getContentResolver();
            Uri dest = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
            if (dest == null) continue;
            try (InputStream in = new FileInputStream(f); OutputStream out = cr.openOutputStream(dest)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                ContentValues done = new ContentValues();
                done.put(MediaStore.Audio.Media.IS_PENDING, 0);
                cr.update(dest, done, null, null);
                ok++;
            } catch (Exception e) {
                cr.delete(dest, null, null);
            }
        }
        Toast.makeText(this, ok == outputs.size()
                ? "נשמר בתיקייה: מוזיקה / ממיר לווצאפ"
                : "השמירה נכשלה", Toast.LENGTH_LONG).show();
    }

    private void togglePlay(File f, Button btn) {
        boolean wasThis = f.equals(playing);
        stopPlayer();
        resetPlayButtons();
        if (wasThis) return;
        try {
            player = new MediaPlayer();
            player.setDataSource(f.getAbsolutePath());
            player.setOnCompletionListener(mp -> { stopPlayer(); resetPlayButtons(); });
            player.prepare();
            player.start();
            playing = f;
            btn.setText("■ עצור");
        } catch (Exception e) {
            stopPlayer();
            Toast.makeText(this, "לא ניתן לנגן", Toast.LENGTH_SHORT).show();
        }
    }

    private void resetPlayButtons() {
        for (int i = 0; i < filesBox.getChildCount(); i++) {
            View row = filesBox.getChildAt(i);
            if (row instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) row;
                View last = g.getChildAt(g.getChildCount() - 1);
                if (last instanceof Button) ((Button) last).setText("▶ האזן");
            }
        }
    }

    private void stopPlayer() {
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) { }
            player.release();
            player = null;
        }
        playing = null;
    }
}
