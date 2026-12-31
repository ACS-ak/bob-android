// SPDX-License-Identifier: Apache-2.0
// Host activity for Bob on Android (adapted from qubitpage/rattle-windows android-kit).
// Launches the packaged native binary (libmain.so) from nativeLibraryDir:
// - Shows a branded splash while the embedded server starts.
// - If the first stdout line is http://127.0.0.1:PORT/..., opens a full-screen WebView.
// - Otherwise displays an interactive monospace console.
package dev.bobdroid.bob;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.ClipData;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.webkit.JavascriptInterface;
import android.webkit.URLUtil;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String TAG = "BobAndroid";
    private static final int MOST_TEXT = 200_000;

    private Process program;
    private WebView web;
    private Bridge bridge;
    private TextView text;
    private ScrollView scroll;
    private String address;
    private final StringBuilder earlyLog = new StringBuilder();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::back
            );
        }
        showSplash();
        startProgram();
    }

    private void show(View view) {
        show(view, null);
    }

    private void show(View view, Integer forcedBack) {
        LinearLayout frame = new LinearLayout(this);
        int back = forcedBack != null ? forcedBack : (isNight() ? Color.rgb(18, 18, 22) : Color.rgb(246, 247, 249));
        boolean dark = isDarkColor(back);
        frame.setBackgroundColor(back);
        if (Build.VERSION.SDK_INT < 35) setBarColors(back);
        frame.addView(view, new LinearLayout.LayoutParams(-1, -1));
        if (Build.VERSION.SDK_INT >= 30) {
            frame.setOnApplyWindowInsetsListener((v, insets) -> {
                android.graphics.Insets i = insets.getInsets(
                    WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout()
                        | WindowInsets.Type.ime()
                );
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            });
        } else {
            frame.setFitsSystemWindows(true);
        }
        setContentView(frame);
        if (Build.VERSION.SDK_INT >= 30 && getWindow().getInsetsController() != null) {
            int light = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            Runnable bars = () -> {
                android.view.WindowInsetsController c = getWindow().getInsetsController();
                if (c != null) c.setSystemBarsAppearance(dark ? 0 : light, light);
            };
            bars.run();
            frame.post(bars);
        }
    }

    private static boolean isDarkColor(int color) {
        return (Color.red(color) + Color.green(color) + Color.blue(color)) / 3 < 128;
    }

    @SuppressWarnings("deprecation")
    private void setBarColors(int color) {
        getWindow().setStatusBarColor(color);
        getWindow().setNavigationBarColor(color);
        if (Build.VERSION.SDK_INT < 30 && !isDarkColor(color)) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            );
        }
    }

    private boolean isNight() {
        return (getResources().getConfiguration().uiMode & 0x30) == 0x20;
    }

    private void showSplash() {
        int back = Color.rgb(10, 10, 10);
        float d = getResources().getDisplayMetrics().density;
        int side = Math.max((int) (24 * d), Math.round(getResources().getDisplayMetrics().widthPixels * 0.10f));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER);
        box.setBackgroundColor(back);
        box.setPadding(side, (int) (24 * d), side, (int) (24 * d));

        ImageView logo = new ImageView(this);
        logo.setImageResource(R.drawable.bob_logo);
        logo.setAdjustViewBounds(true);
        box.addView(logo, new LinearLayout.LayoutParams(-1, -2));

        TextView tagline = new TextView(this);
        tagline.setText("A 3D modeling, lighting and rendering engine");
        tagline.setTextColor(Color.rgb(196, 196, 204));
        tagline.setTextSize(15);
        tagline.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(-1, -2);
        tp.topMargin = (int) (16 * d);
        box.addView(tagline, tp);

        TextView starting = new TextView(this);
        starting.setText("Starting Bob 3D\u2026");
        starting.setTextColor(Color.rgb(122, 122, 132));
        starting.setTextSize(12);
        starting.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = (int) (22 * d);
        box.addView(starting, sp);

        show(box, back);
    }

    private void showConsole() {
        int front = isNight() ? Color.rgb(230, 230, 234) : Color.rgb(24, 24, 28);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        text = new TextView(this);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextColor(front);
        text.setTextIsSelectable(true);
        text.setPadding(pad, pad, pad, pad);
        text.setText(earlyLog.toString());
        scroll = new ScrollView(this);
        scroll.addView(text);
        text.setDefaultFocusHighlightEnabled(false);
        scroll.setDefaultFocusHighlightEnabled(false);

        EditText input = new EditText(this);
        input.setSingleLine(true);
        input.setTextColor(front);
        input.setHint("Type a command for Bob");
        input.setHintTextColor(Color.GRAY);
        input.setImeOptions(EditorInfo.IME_ACTION_SEND);
        input.setOnEditorActionListener((v, action, event) -> {
            send(v.getText() + "\n");
            v.setText("");
            return true;
        });

        LinearLayout all = new LinearLayout(this);
        all.setOrientation(LinearLayout.VERTICAL);
        all.setGravity(Gravity.BOTTOM);
        all.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        LinearLayout.LayoutParams below = new LinearLayout.LayoutParams(-1, -2);
        below.setMargins(pad, 0, pad, pad / 2);
        all.addView(input, below);
        input.requestFocus();
        show(all);
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private void showWeb(String url) {
        address = url;
        Uri own = Uri.parse(url);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setBuiltInZoomControls(true);
        web.getSettings().setDisplayZoomControls(false);
        // Debug builds only: allow chrome://inspect / DevTools protocol for automated UI checks.
        if ((getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            WebView.setWebContentsDebuggingEnabled(true);
        }
        bridge = new Bridge();
        web.addJavascriptInterface(bridge, "BobAndroid");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri to = request.getUrl();
                if (own.getAuthority() != null && own.getAuthority().equals(to.getAuthority())) {
                    return false;
                }
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, to));
                } catch (RuntimeException e) {
                    Log.w(TAG, "no app opens " + to.getScheme());
                }
                return true;
            }

            @Override
            public void onPageFinished(WebView view, String page) {
                Log.i(TAG, "page shown: " + view.getTitle());
            }
        });
        web.setDownloadListener((urlStr, userAgent, contentDisposition, mimeType, contentLength) -> {
            try {
                String fileName = URLUtil.guessFileName(urlStr, contentDisposition, mimeType);
                Uri uri = Uri.parse(urlStr);
                if (own.getAuthority() != null && own.getAuthority().equals(uri.getAuthority())) {
                    DownloadManager.Request req = new DownloadManager.Request(uri);
                    req.setMimeType(mimeType);
                    req.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
                    req.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName);
                    DownloadManager dm = (DownloadManager) getSystemService(DOWNLOAD_SERVICE);
                    if (dm != null) {
                        dm.enqueue(req);
                        Toast.makeText(MainActivity.this, "Saved to Downloads/" + fileName, Toast.LENGTH_SHORT).show();
                        return;
                    }
                }
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (RuntimeException e) {
                Log.w(TAG, "download failed: " + e.getMessage());
            }
        });
        show(web);
        web.loadUrl(url);
    }

    private static String jsonString(String s) {
        if (s == null) return "null";
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default:
                    if (c < 32) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
            }
        }
        return b.append('"').toString();
    }

    private void shareExport(Uri uri, String name, String mime) {
        String where = "Downloads/Bob3D/" + name;
        try {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType(mime);
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, name);
            send.setClipData(ClipData.newUri(getContentResolver(), name, uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent chooser = Intent.createChooser(send, "Share " + name);
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(chooser);
            Toast.makeText(MainActivity.this, "Saved to " + where, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "share failed: " + e.getMessage());
            Toast.makeText(MainActivity.this, "Saved to " + where, Toast.LENGTH_LONG).show();
        }
    }

    /** Receives exported bytes from the local UI in chunks, saves them to Downloads/Bob3D and opens the share sheet. */
    private final class Bridge {
        private File tmpFile;
        private String pendingName;
        private String pendingMime;
        private boolean pendingReplace;

        private String cleanName(String name) {
            String n = name == null ? "" : name.trim();
            int slash = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
            if (slash >= 0) n = n.substring(slash + 1);
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < n.length() && b.length() < 96; i++) {
                char c = n.charAt(i);
                if (c >= 32 && c != 127 && c != '"' && c != '\'' && c != '\n' && c != '\r') b.append(c);
            }
            String out = b.toString().trim();
            if (out.isEmpty() || out.equals(".") || out.equals("..")) out = "bob-export.bin";
            return out;
        }

        private String cleanMime(String mime) {
            String m = mime == null ? "" : mime.trim();
            if (m.isEmpty() || m.length() > 100 || !m.matches("[A-Za-z0-9.+\\-]+/[A-Za-z0-9.+\\-]+")) {
                return "application/octet-stream";
            }
            return m;
        }

        private String errorText(Exception e) {
            String m = e.getMessage();
            return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
        }

        synchronized void cleanup() {
            if (tmpFile != null) {
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                tmpFile = null;
            }
            pendingName = null;
            pendingMime = null;
            pendingReplace = false;
        }

        /** Rows of Downloads/Bob3D matching a selection. */
        private android.database.Cursor bob3d(String selection, String[] args) {
            return getContentResolver().query(
                MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE},
                selection, args, MediaStore.MediaColumns.DATE_MODIFIED + " DESC");
        }

        @JavascriptInterface
        public synchronized String fileExists(String name) {
            try (android.database.Cursor c = bob3d(
                MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                new String[]{cleanName(name), Environment.DIRECTORY_DOWNLOADS + "/Bob3D/"})) {
                return c != null && c.getCount() > 0 ? "true" : "false";
            } catch (Exception e) {
                return "false";
            }
        }

        @JavascriptInterface
        public synchronized String listExports() {
            StringBuilder b = new StringBuilder("{\"files\":[");
            try (android.database.Cursor c = bob3d(
                MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                new String[]{Environment.DIRECTORY_DOWNLOADS + "/Bob3D/"})) {
                boolean first = true;
                while (c != null && c.moveToNext()) {
                    if (!first) b.append(',');
                    first = false;
                    b.append("{\"name\":").append(jsonString(c.getString(1)))
                        .append(",\"size\":").append(c.getLong(2)).append('}');
                }
            } catch (Exception e) {
                return "{\"files\":[],\"error\":" + jsonString(errorText(e)) + "}";
            }
            return b.append("]}").toString();
        }

        @JavascriptInterface
        public synchronized String deleteExport(String name) {
            try {
                int gone = getContentResolver().delete(
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                    new String[]{cleanName(name), Environment.DIRECTORY_DOWNLOADS + "/Bob3D/"});
                return gone > 0 ? "{\"ok\":true}" : "{\"ok\":false,\"error\":\"not found\"}";
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + jsonString(errorText(e)) + "}";
            }
        }

        @JavascriptInterface
        public synchronized String clearExports() {
            try {
                int gone = getContentResolver().delete(
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                    MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                    new String[]{Environment.DIRECTORY_DOWNLOADS + "/Bob3D/"});
                return "{\"ok\":true,\"deleted\":" + gone + "}";
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + jsonString(errorText(e)) + "}";
            }
        }

        @JavascriptInterface
        public synchronized String beginExport(String name, String mime, String replace) {
            try {
                cleanup();
                pendingName = cleanName(name);
                pendingMime = cleanMime(mime);
                pendingReplace = "true".equals(String.valueOf(replace));
                File dir = new File(getCacheDir(), "exports");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                tmpFile = new File(dir, "pending.bin");
                //noinspection ResultOfMethodCallIgnored
                tmpFile.delete();
                if (!tmpFile.createNewFile()) return "could not create the temporary export file";
                return "ok";
            } catch (Exception e) {
                cleanup();
                return "could not start export: " + errorText(e);
            }
        }

        @JavascriptInterface
        public synchronized String appendExport(String base64) {
            try {
                if (tmpFile == null) return "no export in progress";
                byte[] data = Base64.decode(base64, Base64.DEFAULT);
                try (FileOutputStream out = new FileOutputStream(tmpFile, true)) {
                    out.write(data);
                }
                return "ok";
            } catch (Exception e) {
                return "could not write export: " + errorText(e);
            }
        }

        @JavascriptInterface
        public synchronized String finishExport() {
            if (tmpFile == null || pendingName == null || pendingMime == null) {
                cleanup();
                return "{\"ok\":false,\"error\":\"no export in progress\"}";
            }
            File src = tmpFile;
            String name = pendingName;
            String mime = pendingMime;
            boolean replace = pendingReplace;
            tmpFile = null;
            pendingName = null;
            pendingMime = null;
            pendingReplace = false;
            if ("video/mp4".equals(mime) && isY4mFile(src)) {
                // The server renders raw Y4M frames; encode them to H.264 MP4 with Android's own codec.
                File mp4 = new File(src.getParentFile(), "pending.mp4");
                try {
                    transcodeY4mToMp4(src, mp4);
                } catch (Exception e) {
                    //noinspection ResultOfMethodCallIgnored
                    src.delete();
                    //noinspection ResultOfMethodCallIgnored
                    mp4.delete();
                    return "{\"ok\":false,\"error\":" + jsonString("MP4 encoding failed: " + errorText(e)) + "}";
                }
                //noinspection ResultOfMethodCallIgnored
                src.delete();
                src = mp4;
            }
            Uri uri = null;
            ContentResolver cr = getContentResolver();
            try {
                if (replace) { // "Replace": drop the old file first so the new one keeps the name.
                    try {
                        cr.delete(
                            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
                            MediaStore.MediaColumns.DISPLAY_NAME + "=? AND " + MediaStore.MediaColumns.RELATIVE_PATH + "=?",
                            new String[]{name, Environment.DIRECTORY_DOWNLOADS + "/Bob3D/"});
                    } catch (RuntimeException ignored) { }
                }
                ContentValues values = new ContentValues();
                values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                values.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                values.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Bob3D");
                values.put(MediaStore.MediaColumns.IS_PENDING, 1);
                Uri collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                uri = cr.insert(collection, values);
                if (uri == null) throw new IOException("could not create a Downloads entry");
                try (InputStream in = new FileInputStream(src); OutputStream out = cr.openOutputStream(uri)) {
                    if (out == null) throw new IOException("could not open the Downloads entry");
                    byte[] buf = new byte[64 * 1024];
                    for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
                    out.flush();
                }
                ContentValues done = new ContentValues();
                done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                cr.update(uri, done, null, null);
                long size = src.length();
                //noinspection ResultOfMethodCallIgnored
                src.delete();
                final String shareName = name, shareMime = mime;
                final Uri shareUri = uri;
                runOnUiThread(() -> shareExport(shareUri, shareName, shareMime));
                return "{\"ok\":true,\"name\":" + jsonString(name) + ",\"size\":" + size + "}";
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                src.delete();
                if (uri != null) {
                    try { cr.delete(uri, null, null); } catch (RuntimeException ignored) { }
                }
                return "{\"ok\":false,\"error\":" + jsonString(errorText(e)) + "}";
            }
        }

        @JavascriptInterface
        public synchronized String abortExport() {
            cleanup();
            return "ok";
        }
    }

    // ---- Y4M (raw video from Bob) -> H.264 MP4 with Android's built-in MediaCodec + MediaMuxer ----

    private static boolean isY4mFile(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] head = new byte[9];
            int n = 0;
            while (n < head.length) {
                int r = in.read(head, n, head.length - n);
                if (r < 0) break;
                n += r;
            }
            return n == 9 && "YUV4MPEG2".equals(new String(head, StandardCharsets.US_ASCII));
        } catch (IOException e) {
            return false;
        }
    }

    private static String readAsciiLine(InputStream in) throws IOException {
        java.io.ByteArrayOutputStream b = new java.io.ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) {
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 4096) break;
        }
        if (c < 0 && b.size() == 0) return null;
        return b.toString("US-ASCII");
    }

    private static void readFully(InputStream in, byte[] buf) throws IOException {
        int off = 0;
        while (off < buf.length) {
            int n = in.read(buf, off, buf.length - off);
            if (n < 0) throw new IOException("unexpected end of Y4M video");
            off += n;
        }
    }

    /** Copies one I420 frame into the encoder's input image, honoring the image's row/pixel strides. */
    private static void fillImage(Image img, byte[] y, byte[] u, byte[] v, int w, int h, int encW, int encH) throws IOException {
        Image.Plane[] pl = img.getPlanes();
        if (pl.length < 3) throw new IOException("unexpected encoder image layout");
        ByteBuffer p0 = pl[0].getBuffer();
        int r0 = pl[0].getRowStride(), px0 = pl[0].getPixelStride();
        for (int row = 0; row < encH; row++) {
            int srow = Math.min(row, h - 1) * w, base = row * r0;
            for (int x = 0; x < encW; x++) p0.put(base + x * px0, y[srow + Math.min(x, w - 1)]);
        }
        int cw = (w + 1) / 2, ch = (h + 1) / 2, ecw = encW / 2, ech = encH / 2;
        for (int ci = 1; ci <= 2; ci++) {
            ByteBuffer pb = pl[ci].getBuffer();
            int rs = pl[ci].getRowStride(), ps = pl[ci].getPixelStride();
            byte[] c = ci == 1 ? u : v;
            for (int row = 0; row < ech; row++) {
                int srow = Math.min(row, ch - 1) * cw, base = row * rs;
                for (int x = 0; x < ecw; x++) pb.put(base + x * ps, c[srow + Math.min(x, cw - 1)]);
            }
        }
    }

    private static void transcodeY4mToMp4(File src, File dst) throws Exception {
        MediaCodec codec = null;
        MediaMuxer muxer = null;
        boolean muxStarted = false;
        try (InputStream in = new java.io.BufferedInputStream(new FileInputStream(src), 1 << 20)) {
            String header = readAsciiLine(in);
            if (header == null || !header.startsWith("YUV4MPEG2")) throw new IOException("not a Y4M video");
            int w = 0, h = 0, fpsNum = 24, fpsDen = 1;
            for (String tok : header.split(" ")) {
                try {
                    if (tok.startsWith("W")) w = Integer.parseInt(tok.substring(1));
                    else if (tok.startsWith("H")) h = Integer.parseInt(tok.substring(1));
                    else if (tok.startsWith("F")) {
                        String[] p = tok.substring(1).split(":");
                        fpsNum = Integer.parseInt(p[0]);
                        if (p.length > 1) fpsDen = Math.max(1, Integer.parseInt(p[1]));
                    }
                } catch (NumberFormatException ignored) { }
            }
            if (w <= 0 || h <= 0 || (long) w * h > 40_000_000L) throw new IOException("unsupported video size in the Y4M header");
            int fps = Math.max(1, Math.min(240, Math.round((float) fpsNum / Math.max(1, fpsDen))));
            int encW = (w + 1) & ~1, encH = (h + 1) & ~1;
            int cw = (w + 1) / 2, ch = (h + 1) / 2;
            byte[] y = new byte[w * h], u = new byte[cw * ch], v = new byte[cw * ch];

            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", encW, encH);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            // Roughly 0.10 bits per pixel per frame, clamped: small files that still look clean for previews.
            long bitrate = Math.max(200_000L, Math.min(6_000_000L, (long) encW * encH * fps * 10L / 100L));
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, (int) bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            try {
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            } catch (RuntimeException ignored) { }
            codec = MediaCodec.createEncoderByType("video/avc");
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            muxer = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int track = -1;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean eosQueued = false;
            long frames = 0;
            long deadline = System.currentTimeMillis() + 180_000L;
            while (true) {
                if (System.currentTimeMillis() > deadline) throw new IOException("the device encoder timed out");
                if (!eosQueued) {
                    int inIndex = codec.dequeueInputBuffer(10_000);
                    if (inIndex >= 0) {
                        String fl = readAsciiLine(in);
                        if (fl == null) {
                            codec.queueInputBuffer(inIndex, 0, 0, frames * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosQueued = true;
                        } else {
                            if (!fl.startsWith("FRAME")) throw new IOException("corrupt Y4M frame marker");
                            readFully(in, y); readFully(in, u); readFully(in, v);
                            Image img = codec.getInputImage(inIndex);
                            if (img == null) throw new IOException("the device encoder did not provide an input image");
                            fillImage(img, y, u, v, w, h, encW, encH);
                            codec.queueInputBuffer(inIndex, 0, encW * encH * 3 / 2, frames * 1_000_000L / fps, 0);
                            frames++;
                        }
                    }
                }
                int outIndex = codec.dequeueOutputBuffer(info, eosQueued ? 10_000 : 5_000);
                if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!muxStarted) {
                        track = muxer.addTrack(codec.getOutputFormat());
                        muxer.start();
                        muxStarted = true;
                    }
                } else if (outIndex >= 0) {
                    ByteBuffer buf = codec.getOutputBuffer(outIndex);
                    if (buf != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxStarted) {
                        buf.position(info.offset);
                        buf.limit(info.offset + info.size);
                        muxer.writeSampleData(track, buf, info);
                    }
                    codec.releaseOutputBuffer(outIndex, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                }
            }
            if (frames == 0) throw new IOException("the Y4M video has no frames");
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                try { codec.release(); } catch (Exception ignored) { }
            }
            if (muxer != null) {
                try { if (muxStarted) muxer.stop(); } catch (Exception ignored) { }
                try { muxer.release(); } catch (Exception ignored) { }
            }
        }
    }

    private void startProgram() {
        address = null;
        try {
            File bin = new File(getApplicationInfo().nativeLibraryDir, "libmain.so");
            File workDir = new File(getFilesDir(), "workspace");
            //noinspection ResultOfMethodCallIgnored
            workDir.mkdirs();
            ProcessBuilder builder = new ProcessBuilder(bin.getPath(), "serve");
            Map<String, String> variables = builder.environment();
            variables.put("HOME", getFilesDir().getPath());
            variables.put("TMPDIR", getCacheDir().getPath());
            variables.put("BOB_WORK_DIR", workDir.getPath());
            builder.directory(workDir);
            program = builder.start();
        } catch (IOException e) {
            showConsole();
            print("Failed to start Bob native binary: " + e.getMessage() + "\n");
            return;
        }
        Process mine = program;
        Thread errors = readStream(mine, mine.getErrorStream(), false);
        Thread output = readStream(mine, mine.getInputStream(), true);
        new Thread(() -> {
            try {
                int code = mine.waitFor();
                output.join();
                errors.join();
                Log.i(TAG, "Bob process exited with code " + code);
                runOnUiThread(() -> {
                    if (mine != program || isFinishing()) return;
                    if (address != null) {
                        address = null;
                        web = null;
                        showConsole();
                    }
                    print("\n[Bob exited with code " + code + "]\n");
                });
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "bob-waiter").start();
    }

    private Thread readStream(Process from, InputStream stream, boolean mayShow) {
        Thread thread = new Thread(() -> {
            boolean isFirst = mayShow;
            try (BufferedReader lines = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
                for (String line; (line = lines.readLine()) != null; isFirst = false) {
                    String it = line.trim();
                    if (isFirst && it.startsWith("http://127.0.0.1:")) {
                        runOnUiThread(() -> {
                            if (from == program) showWeb(it);
                        });
                        continue;
                    }
                    Log.i(TAG, line);
                    final String msg = line + "\n";
                    runOnUiThread(() -> {
                        if (from == program && address == null) print(msg);
                    });
                }
            } catch (IOException e) {
                Log.w(TAG, "stream read ended: " + e.getMessage());
            }
        }, mayShow ? "bob-stdout" : "bob-stderr");
        thread.start();
        return thread;
    }

    private void print(String more) {
        earlyLog.append(more);
        if (earlyLog.length() > MOST_TEXT * 2) {
            earlyLog.delete(0, earlyLog.length() - MOST_TEXT);
        }
        if (text == null) return;
        text.append(more);
        int size = text.length();
        if (size > MOST_TEXT) {
            text.setText(text.getText().subSequence(size - MOST_TEXT / 2, size));
        }
        scroll.post(() -> scroll.fullScroll(View.FOCUS_DOWN));
    }

    private void send(String line) {
        Process to = program;
        if (to == null) return;
        print(line);
        new Thread(() -> {
            try {
                OutputStream out = to.getOutputStream();
                out.write(line.getBytes(StandardCharsets.UTF_8));
                out.flush();
            } catch (IOException e) {
                Log.w(TAG, "stdin closed: " + e.getMessage());
            }
        }, "bob-stdin").start();
    }

    @Override
    protected void onRestart() {
        super.onRestart();
        if (program != null && !program.isAlive() && address == null && web == null && (text == null || text.length() == 0)) {
            showSplash();
            startProgram();
        }
    }

    @Override
    public void onBackPressed() {
        back();
    }

    private void back() {
        if (web != null && web.canGoBack()) {
            web.goBack();
        } else {
            moveTaskToBack(true);
        }
    }

    @Override
    protected void onDestroy() {
        Process mine = program;
        program = null;
        if (mine != null) {
            mine.destroy();
        }
        if (bridge != null) bridge.cleanup();
        super.onDestroy();
    }
}
