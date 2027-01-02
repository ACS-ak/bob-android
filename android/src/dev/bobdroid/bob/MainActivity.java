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
import android.content.BroadcastReceiver;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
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
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String TAG = "BobAndroid";
    private static final int MOST_TEXT = 200_000;

    private Process program;
    private static Process sProgram;
    private static String sAddress;
    private WebView web;
    private Bridge bridge;
    private TextView text;
    private ScrollView scroll;
    private String address;
    private final StringBuilder earlyLog = new StringBuilder();
    private ChatAgent chat;
    private Storage storage;
    private boolean debugBuild = false;
    private PowerManager.WakeLock exportWake;
    private int exportWakeCount = 0;
    private BroadcastReceiver mcpReceiver;
    private static final int REQ_NOTIFY = 1001;
    private static final int REQ_AUDIO = 1002;
    private static final int REQ_PICK = 1003;
    private static final int REQ_FOLDER = 1004;
    private static final long VOICE_SILENCE_MS = 5000L;
    private boolean receiverRegistered = false;
    private final List<Runnable> afterNotify = new ArrayList<>();
    private boolean notifyWaiting = false;
    private boolean pendingFolderCopy = false;
    private SpeechRecognizer speech;
    private boolean voiceStopping = false;
    private boolean voiceStarting = false;
    private boolean voiceSessionActive = false;
    private int voiceSessionSeq = 0;
    private final android.os.Handler voiceHandler = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable voiceStartTimeout = new Runnable() {
        @Override public void run() {
            if (!voiceStarting) return;
            voiceStarting = false;
            voiceSessionActive = false;
            voiceSessionSeq++;
            pendingVoiceText = "";
            try { if (speech != null) speech.cancel(); } catch (RuntimeException ignored) { }
            emitVoice("{\"state\":\"error\",\"error\":\"Voice input could not start. Check that a speech recognition service is installed and enabled.\"}");
        }
    };
    private String pendingVoiceText = "";
    private volatile String renderBgJob = "";
    private String pendingShareName = "";
    private String pendingShareMime = "";

    public static final String EXTRA_SHARE_NAME = "dev.bobdroid.bob.SHARE_NAME";
    public static final String EXTRA_SHARE_MIME = "dev.bobdroid.bob.SHARE_MIME";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::back
            );
        }
        storage = new Storage(this);
        debugBuild = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        handleShareIntent(getIntent());
        chat = new ChatAgent(new ChatAgent.Host() {
            @Override public File nativeBinary() { return new File(getApplicationInfo().nativeLibraryDir, "libmain.so"); }
            @Override public File filesDir() { return getFilesDir(); }
            @Override public File cacheDir() { return getCacheDir(); }
            @Override public File workDir() { File d = new File(getFilesDir(), "workspace"); //noinspection ResultOfMethodCallIgnored
                d.mkdirs(); return d; }
            @Override public boolean debugBuild() { return debugBuild; }
            @Override public void emitChatEvent(String json) { emitToWeb("window.__bobChat&&window.__bobChat(" + jsonString(json) + ")"); }
            @Override public JSONObject saveExport(String name, String mime, boolean replace, File src) throws Exception {
                Bridge b = bridge;
                if (b == null) throw new IOException("The app UI is not ready yet");
                return b.saveFile(name, mime, replace, src, false);
            }
        }, storage, this);
        mcpReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                if (BobMcpService.ACTION_STOPPED.equals(intent.getAction())) {
                    emitToWeb("window.__mcpServiceStopped&&window.__mcpServiceStopped()");
                } else if (BobRenderService.ACTION_CANCELLED.equals(intent.getAction())) {
                    final String job = intent.getStringExtra(BobRenderService.EXTRA_JOB);
                    emitToWeb("window.__renderCancelled&&window.__renderCancelled(" + jsonString(job == null ? "" : job) + ")");
                }
            }
        };
        IntentFilter filter = new IntentFilter(BobMcpService.ACTION_STOPPED);
        filter.addAction(BobRenderService.ACTION_CANCELLED);
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(mcpReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else registerReceiver(mcpReceiver, filter);
        receiverRegistered = true;
        showSplash();
        startProgram();
    }

    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String name = intent.getStringExtra(EXTRA_SHARE_NAME);
        if (name != null && !name.isEmpty()) {
            pendingShareName = name;
            String mime = intent.getStringExtra(EXTRA_SHARE_MIME);
            pendingShareMime = mime == null ? "" : mime;
        }
    }

    private void sharePending() {
        final String name = pendingShareName;
        if (name == null || name.isEmpty() || storage == null) return;
        pendingShareName = "";
        try {
            JSONObject r = storage.resolveExport(name);
            if (!r.optBoolean("ok", false)) return;
            Uri uri = Uri.parse(r.optString("uri", ""));
            String shown = r.optString("name", name);
            String mime = r.optString("mime", pendingShareMime.isEmpty() ? "application/octet-stream" : pendingShareMime);
            shareExport(uri, shown, mime, false);
        } catch (Exception e) {
            Log.w(TAG, "share pending failed: " + e.getMessage());
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent == null) return;
        // Tapping the "Export ready" notification passes the saved file name.
        String name = intent.getStringExtra(EXTRA_SHARE_NAME);
        if (name != null && !name.isEmpty()) {
            pendingShareName = name;
            String mime = intent.getStringExtra(EXTRA_SHARE_MIME);
            pendingShareMime = mime == null ? "" : mime;
            sharePending();
        }
    }

    private void withNotifyPermission(Runnable action) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            action.run();
            return;
        }
        afterNotify.add(action);
        if (!notifyWaiting) {
            notifyWaiting = true;
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFY);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIFY) {
            notifyWaiting = false;
            List<Runnable> run = new ArrayList<>(afterNotify);
            afterNotify.clear();
            for (Runnable r : run) {
                try { r.run(); } catch (RuntimeException e) { Log.w(TAG, "after notify: " + e.getMessage()); }
            }
        } else if (requestCode == REQ_AUDIO) {
            boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (ok) startVoiceNow();
            else emitVoice("{\"state\":\"error\",\"error\":\"Microphone permission is needed for voice input.\"}");
        }
    }

    // ---- voice input (platform SpeechRecognizer; continuous dictation with partial results) ----

    private void emitVoice(String json) {
        emitToWeb("window.__bobVoice&&window.__bobVoice(" + jsonString(json) + ")");
    }

    private void requestVoiceStart() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        startVoiceNow();
    }

    private Intent voiceIntent() {
        Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, VOICE_SILENCE_MS);
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, VOICE_SILENCE_MS);
        return i;
    }

    private static String joinVoice(String committed, String piece) {
        String a = committed == null ? "" : committed.trim();
        String b = piece == null ? "" : piece.trim();
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        String la = a.toLowerCase(java.util.Locale.ROOT), lb = b.toLowerCase(java.util.Locale.ROOT);
        if (la.equals(lb) || la.endsWith(" " + lb) || la.endsWith(lb)) return a;
        if (lb.startsWith(la + " ")) return b;
        // Drop a repeated word overlap between the end of the committed text and the start of the new piece.
        String[] aw = a.split("\\s+"), bw = b.split("\\s+");
        int max = Math.min(aw.length, bw.length);
        for (int k = max; k >= 1; k--) {
            boolean same = true;
            for (int i = 0; i < k; i++) {
                if (!aw[aw.length - k + i].equalsIgnoreCase(bw[i])) { same = false; break; }
            }
            if (same) {
                StringBuilder sb = new StringBuilder(a);
                for (int i = k; i < bw.length; i++) sb.append(' ').append(bw[i]);
                return sb.toString();
            }
        }
        return a + " " + b;
    }

    /** Adds a finished utterance to the accumulated transcript without duplicating repeated results. */
    private void appendCommittedVoice(String text) {
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) return;
        String cur = pendingVoiceText == null ? "" : pendingVoiceText.trim();
        if (cur.isEmpty()) { pendingVoiceText = t; return; }
        String lowCur = cur.toLowerCase(java.util.Locale.ROOT);
        String lowT = t.toLowerCase(java.util.Locale.ROOT);
        if (lowCur.equals(lowT) || lowCur.endsWith(" " + lowT) || lowCur.endsWith(lowT)) return;
        if (lowT.startsWith(lowCur + " ")) { pendingVoiceText = t; return; }
        pendingVoiceText = cur + " " + t;
    }

    private void scheduleVoiceRestart() {
        final int session = voiceSessionSeq;
        voiceHandler.postDelayed(() -> {
            if (voiceStopping || speech == null || session != voiceSessionSeq) return;
            try {
                voiceStarting = true;
                voiceHandler.removeCallbacks(voiceStartTimeout);
                voiceHandler.postDelayed(voiceStartTimeout, 6000L);
                speech.startListening(voiceIntent());
            } catch (RuntimeException e) {
                voiceStarting = false;
                voiceHandler.removeCallbacks(voiceStartTimeout);
            }
        }, 150L);
    }

    private void startVoiceNow() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            emitVoice("{\"state\":\"error\",\"error\":\"Speech recognition is not available on this device.\"}");
            return;
        }
        try {
            if (speech == null) {
                speech = SpeechRecognizer.createSpeechRecognizer(this);
                speech.setRecognitionListener(new RecognitionListener() {
                    @Override public void onReadyForSpeech(Bundle params) {
                        voiceStarting = false;
                        voiceHandler.removeCallbacks(voiceStartTimeout);
                        if (voiceStopping) return;
                        emitVoice("{\"state\":\"listening\"}");
                    }
                    @Override public void onBeginningOfSpeech() { }
                    @Override public void onRmsChanged(float rmsdB) { }
                    @Override public void onBufferReceived(byte[] buffer) { }
                    @Override public void onEndOfSpeech() {
                        if (!voiceStopping) emitVoice("{\"state\":\"processing\"}");
                    }
                    @Override public void onError(int error) {
                        voiceStarting = false;
                        voiceHandler.removeCallbacks(voiceStartTimeout);
                        if (voiceStopping) {
                            voiceStopping = false;
                            voiceSessionActive = false;
                            pendingVoiceText = "";
                            emitVoice("{\"state\":\"idle\"}");
                            return;
                        }
                        if (error == SpeechRecognizer.ERROR_NO_MATCH || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                            // Silence or no match: keep the session alive and keep listening after a short gap.
                            scheduleVoiceRestart();
                            return;
                        }
                        voiceSessionActive = false;
                        voiceSessionSeq++;
                        pendingVoiceText = "";
                        String msg;
                        switch (error) {
                            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS: msg = "Microphone permission is needed for voice input."; break;
                            case SpeechRecognizer.ERROR_NETWORK:
                            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT: msg = "Voice recognition needs a network connection."; break;
                            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY: msg = "Voice recognition is busy — try again."; break;
                            default: msg = "Voice input stopped (error " + error + ")."; break;
                        }
                        try {
                            JSONObject o = new JSONObject();
                            o.put("state", "error");
                            o.put("code", error);
                            o.put("error", msg);
                            emitVoice(o.toString());
                        } catch (Exception ignored) { }
                    }
                    @Override public void onResults(Bundle results) {
                        voiceStarting = false;
                        voiceHandler.removeCallbacks(voiceStartTimeout);
                        if (voiceStopping) {
                            voiceStopping = false;
                            voiceSessionActive = false;
                            pendingVoiceText = "";
                            emitVoice("{\"state\":\"idle\"}");
                            return;
                        }
                        ArrayList<String> list = results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        String text = list != null && !list.isEmpty() && list.get(0) != null ? list.get(0).trim() : "";
                        appendCommittedVoice(text);
                        try {
                            JSONObject o = new JSONObject();
                            o.put("state", "final");
                            o.put("text", pendingVoiceText);
                            emitVoice(o.toString());
                        } catch (Exception ignored) { }
                        // Continuous dictation: restart listening for the next phrase.
                        scheduleVoiceRestart();
                    }
                    @Override public void onPartialResults(Bundle partialResults) {
                        if (voiceStopping) return;
                        ArrayList<String> list = partialResults == null ? null : partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                        if (list == null || list.isEmpty()) return;
                        String partial = list.get(0) == null ? "" : list.get(0).trim();
                        try {
                            JSONObject o = new JSONObject();
                            o.put("state", "partial");
                            o.put("text", joinVoice(pendingVoiceText, partial));
                            emitVoice(o.toString());
                        } catch (Exception ignored) { }
                    }
                    @Override public void onEvent(int eventType, Bundle params) { }
                });
            }
            pendingVoiceText = "";
            voiceStopping = false;
            voiceStarting = true;
            voiceSessionActive = true;
            voiceSessionSeq++;
            emitVoice("{\"state\":\"starting\"}");
            voiceHandler.removeCallbacks(voiceStartTimeout);
            voiceHandler.postDelayed(voiceStartTimeout, 6000L);
            speech.startListening(voiceIntent());
        } catch (RuntimeException e) {
            voiceStarting = false;
            voiceSessionActive = false;
            voiceHandler.removeCallbacks(voiceStartTimeout);
            emitVoice("{\"state\":\"error\",\"error\":" + jsonString("Could not start voice input: " + errorText(e)) + "}");
        }
    }

    private void requestVoiceStop() {
        voiceStopping = true;
        voiceStarting = false;
        voiceSessionActive = false;
        voiceSessionSeq++;
        pendingVoiceText = "";
        voiceHandler.removeCallbacks(voiceStartTimeout);
        try { if (speech != null) speech.stopListening(); } catch (RuntimeException ignored) { }
    }

    /** Ends any voice session (e.g. when the Activity goes to the background) so dictation never restarts unseen. */
    private void stopVoiceForPause() {
        if (!voiceSessionActive && !voiceStarting) return;
        voiceStopping = true;
        voiceStarting = false;
        voiceSessionActive = false;
        voiceSessionSeq++;
        pendingVoiceText = "";
        voiceHandler.removeCallbacks(voiceStartTimeout);
        try { if (speech != null) speech.cancel(); } catch (RuntimeException ignored) { }
        emitVoice("{\"state\":\"idle\"}");
    }

    @Override
    protected void onPause() {
        stopVoiceForPause();
        super.onPause();
    }

    // ---- attachments (ACTION_OPEN_DOCUMENT; images downscaled to <=1600 px JPEG) ----

    private static String errorText(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    static String fmtSize(long n) {
        if (n < 1024) return n + " B";
        if (n < 1024L * 1024L) return String.format(Locale.US, "%.1f KB", n / 1024.0);
        return String.format(Locale.US, "%.1f MB", n / (1024.0 * 1024.0));
    }

    private void emitAttachment(String json) {
        emitToWeb("window.__bobAttachment&&window.__bobAttachment(" + jsonString(json) + ")");
    }

    private void pickAttachment(String kind) {
        runOnUiThread(() -> {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                String k = kind == null ? "" : kind.trim().toLowerCase(Locale.ROOT);
                if ("image".equals(k)) i.setType("image/*");
                else if ("video".equals(k)) i.setType("video/*");
                else i.setType("*/*");
                startActivityForResult(i, REQ_PICK);
            } catch (RuntimeException e) {
                emitAttachment("{\"ok\":false,\"error\":" + jsonString("Could not open the file picker: " + errorText(e)) + "}");
            }
        });
    }

    private static byte[] readAllLimited(InputStream in, long limit) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        long total = 0;
        for (int n; (n = in.read(buf)) > 0; ) {
            total += n;
            if (total > limit) throw new IOException("File is too large to send inline (max 15 MB).");
            b.write(buf, 0, n);
        }
        return b.toByteArray();
    }

    private static boolean looksBinary(byte[] data) {
        int n = Math.min(data.length, 4096);
        for (int i = 0; i < n; i++) if (data[i] == 0) return true;
        return false;
    }

    private static boolean isTextLike(String mime, String lowName) {
        if (mime != null) {
            String m = mime.toLowerCase(Locale.ROOT);
            if (m.startsWith("text/") || m.equals("application/json") || m.equals("application/xml")
                    || m.equals("application/javascript") || m.equals("application/x-yaml")
                    || m.endsWith("+json") || m.endsWith("+xml")) return true;
        }
        String[] exts = {".txt", ".md", ".pipe", ".json", ".js", ".mjs", ".css", ".html", ".htm", ".xml",
                ".yaml", ".yml", ".csv", ".tsv", ".rs", ".py", ".java", ".c", ".h", ".cpp", ".hpp", ".toml",
                ".ini", ".cfg", ".conf", ".log", ".glsl", ".wgsl", ".svg", ".sh", ".bat", ".ps1", ".sql", ".tex"};
        for (String e : exts) if (lowName.endsWith(e)) return true;
        return false;
    }

    private static String guessMime(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".bmp")) return "image/bmp";
        if (n.endsWith(".svg")) return "image/svg+xml";
        if (n.endsWith(".mp4")) return "video/mp4";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".txt") || n.endsWith(".log")) return "text/plain";
        if (n.endsWith(".md")) return "text/markdown";
        if (n.endsWith(".pipe") || n.endsWith(".bob")) return "text/plain";
        if (n.endsWith(".json")) return "application/json";
        if (n.endsWith(".html") || n.endsWith(".htm")) return "text/html";
        if (n.endsWith(".xml")) return "application/xml";
        if (n.endsWith(".csv")) return "text/csv";
        if (n.endsWith(".rs")) return "text/x-rust";
        if (n.endsWith(".py")) return "text/x-python";
        if (n.endsWith(".js") || n.endsWith(".mjs")) return "text/javascript";
        if (n.endsWith(".glb")) return "model/gltf-binary";
        if (n.endsWith(".gltf")) return "model/gltf+json";
        if (n.endsWith(".stl")) return "model/stl";
        if (n.endsWith(".pdf")) return "application/pdf";
        if (n.endsWith(".zip")) return "application/zip";
        return "application/octet-stream";
    }

    private void handlePickedAttachment(final Uri uri) {
        new Thread(() -> {
            JSONObject out = new JSONObject();
            try {
                String name = "attachment";
                String mime = null;
                long size = -1;
                try {
                    mime = getContentResolver().getType(uri);
                } catch (RuntimeException ignored) { }
                try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE}, null, null, null)) {
                    if (c != null && c.moveToFirst()) {
                        if (!c.isNull(0)) name = c.getString(0);
                        if (!c.isNull(1)) size = c.getLong(1);
                    }
                } catch (RuntimeException ignored) { }
                if (name == null || name.trim().isEmpty()) name = "attachment";
                String lowName = name.toLowerCase(Locale.ROOT);
                if (mime == null || mime.trim().isEmpty()) mime = guessMime(name);
                boolean isImage = mime.startsWith("image/") && !mime.equals("image/svg+xml");
                boolean isVideo = mime.startsWith("video/");
                if (isImage) {
                    byte[] raw;
                    try (InputStream in = getContentResolver().openInputStream(uri)) {
                        if (in == null) throw new IOException("Could not open the image.");
                        raw = readAllLimited(in, 40L * 1024 * 1024);
                    }
                    BitmapFactory.Options bounds = new BitmapFactory.Options();
                    bounds.inJustDecodeBounds = true;
                    BitmapFactory.decodeByteArray(raw, 0, raw.length, bounds);
                    int w = bounds.outWidth, h = bounds.outHeight;
                    if (w <= 0 || h <= 0) throw new IOException("Unsupported image format.");
                    int sample = 1;
                    while (Math.max(w, h) / sample > 3200) sample *= 2;
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inSampleSize = sample;
                    opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
                    Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
                    if (bmp == null) throw new IOException("Unsupported image format.");
                    int bw = bmp.getWidth(), bh = bmp.getHeight(), max = Math.max(bw, bh);
                    if (max > 1600) {
                        float sc = 1600f / max;
                        Bitmap scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bw * sc)), Math.max(1, Math.round(bh * sc)), true);
                        if (scaled != bmp) bmp.recycle();
                        bmp = scaled;
                    }
                    ByteArrayOutputStream bo = new ByteArrayOutputStream();
                    bmp.compress(Bitmap.CompressFormat.JPEG, 85, bo);
                    bmp.recycle();
                    byte[] jpg = bo.toByteArray();
                    String b64 = Base64.encodeToString(jpg, Base64.NO_WRAP);
                    if (b64.length() > 15 * 1024 * 1024) throw new IOException("Image is too large to send inline (max 15 MB).");
                    out.put("ok", true);
                    out.put("name", name);
                    out.put("mime", "image/jpeg");
                    out.put("kind", "image");
                    out.put("data", b64);
                    out.put("size", jpg.length);
                } else if (isVideo) {
                    if (size > 15L * 1024 * 1024) {
                        String note = "Video file exceeds 15 MB limit and cannot be sent inline to the chat model.";
                        out.put("ok", true);
                        out.put("name", name);
                        out.put("mime", mime);
                        out.put("kind", "other");
                        out.put("size", Math.max(0, size));
                        out.put("note", note);
                    } else {
                        byte[] raw;
                        try (InputStream in = getContentResolver().openInputStream(uri)) {
                            if (in == null) throw new IOException("Could not read the video.");
                            raw = readAllLimited(in, 15L * 1024 * 1024);
                        }
                        String b64 = Base64.encodeToString(raw, Base64.NO_WRAP);
                        out.put("ok", true);
                        out.put("name", name);
                        out.put("mime", mime);
                        out.put("kind", "video");
                        out.put("data", b64);
                        out.put("size", raw.length);
                    }
                } else {
                    if (size > 15L * 1024 * 1024) throw new IOException("File is too large to send inline (max 15 MB).");
                    if (isTextLike(mime, lowName)) {
                        byte[] raw;
                        try (InputStream in = getContentResolver().openInputStream(uri)) {
                            if (in == null) throw new IOException("Could not read the file.");
                            raw = readAllLimited(in, 15L * 1024 * 1024);
                        }
                        if (looksBinary(raw)) {
                            out.put("ok", true);
                            out.put("name", name);
                            out.put("mime", mime);
                            out.put("kind", "other");
                            out.put("size", raw.length);
                            out.put("note", "This file looks binary, so its contents cannot be sent inline to the chat model.");
                        } else {
                            out.put("ok", true);
                            out.put("name", name);
                            out.put("mime", mime);
                            out.put("kind", "text");
                            out.put("text", new String(raw, StandardCharsets.UTF_8));
                            out.put("size", raw.length);
                        }
                    } else {
                        String note = "This file type (" + mime + ") can't be sent inline to the chat model. Attach images, videos, or text files instead.";
                        out.put("ok", true);
                        out.put("name", name);
                        out.put("mime", mime);
                        out.put("kind", "other");
                        out.put("size", Math.max(0, size));
                        out.put("note", note);
                    }
                }
            } catch (Throwable e) {
                try {
                    out = new JSONObject();
                    out.put("ok", false);
                    out.put("error", e.getMessage() == null || e.getMessage().isEmpty() ? e.getClass().getSimpleName() : e.getMessage());
                } catch (Exception ignored) { }
            }
            emitAttachment(out.toString());
        }, "bob-attachment").start();
    }

    // ---- storage folder picker ----

    private void chooseFolder(boolean copyExisting) {
        pendingFolderCopy = copyExisting;
        runOnUiThread(() -> {
            try {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                        | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
                startActivityForResult(i, REQ_FOLDER);
            } catch (RuntimeException e) {
                refreshStorageInfo();
                emitToWeb("window.__bobStorageNote&&window.__bobStorageNote(" + jsonString("Could not open the folder picker: " + errorText(e)) + ")");
            }
        });
    }

    private String folderLabelFor(Uri tree) {
        try {
            Uri doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree));
            try (Cursor c = getContentResolver().query(doc, new String[]{android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME}, null, null, null)) {
                if (c != null && c.moveToFirst() && c.getString(0) != null && !c.getString(0).trim().isEmpty()) {
                    return c.getString(0).trim();
                }
            }
        } catch (RuntimeException ignored) { }
        String seg = tree.getLastPathSegment();
        if (seg != null) {
            int colon = seg.indexOf(':');
            String tail = colon >= 0 && colon + 1 < seg.length() ? seg.substring(colon + 1) : (colon >= 0 ? "" : seg);
            if (tail.contains("/")) tail = tail.substring(tail.lastIndexOf('/') + 1);
            if (!tail.trim().isEmpty()) return tail.trim();
        }
        return "Chosen folder";
    }

    private void refreshStorageInfo() {
        if (storage == null) return;
        emitToWeb("window.__bobStorage&&window.__bobStorage(" + jsonString(storage.info().toString()) + ")");
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK) {
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                handlePickedAttachment(data.getData());
            }
            return;
        }
        if (requestCode == REQ_FOLDER) {
            if (resultCode != RESULT_OK || data == null || data.getData() == null) {
                pendingFolderCopy = false;
                refreshStorageInfo();
                return;
            }
            Uri tree = data.getData();
            try {
                getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            } catch (RuntimeException ignored) { }
            final boolean copy = pendingFolderCopy;
            pendingFolderCopy = false;
            storage.setTree(tree, folderLabelFor(tree));
            refreshStorageInfo();
            if (copy) {
                new Thread(() -> {
                    storage.copyExistingToSaf();
                    refreshStorageInfo();
                }, "bob-storage-copy").start();
            }
        }
    }

    // ---- open exported HTML in a real browser (never the bare AOSP HTML viewer) ----

    private void openHtmlInBrowser(Uri uri, String name) {
        try {
            Intent view = new Intent(Intent.ACTION_VIEW);
            view.setDataAndType(uri, "text/html");
            view.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            ArrayList<ComponentName> exclude = new ArrayList<>();
            exclude.add(new ComponentName("com.android.htmlviewer", "com.android.htmlviewer.HTMLViewerActivity"));
            try {
                for (ResolveInfo ri : getPackageManager().queryIntentActivities(view, 0)) {
                    if (ri.activityInfo != null && "com.android.htmlviewer".equals(ri.activityInfo.packageName)) {
                        exclude.add(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
                    }
                }
            } catch (RuntimeException ignored) { }
            try {
                Intent pkg = new Intent(view).setPackage("com.android.htmlviewer");
                for (ResolveInfo ri : getPackageManager().queryIntentActivities(pkg, 0)) {
                    if (ri.activityInfo != null) exclude.add(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
                }
            } catch (RuntimeException ignored) { }
            Intent chooser = Intent.createChooser(view, "Open " + name);
            chooser.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            chooser.putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, exclude.toArray(new ComponentName[0]));
            startActivity(chooser);
        } catch (RuntimeException e) {
            Log.w(TAG, "open html failed: " + e.getMessage());
            Toast.makeText(this, "Saved to " + storage.where(name), Toast.LENGTH_SHORT).show();
        }
    }

    private void emitToWeb(String js) {
        runOnUiThread(() -> {
            if (web != null) web.evaluateJavascript(js, null);
        });
    }

    private synchronized void holdExportWake(boolean on) {
        try {
            if (on) {
                if (exportWakeCount++ == 0) {
                    PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                    if (pm != null) {
                        exportWake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Bob3D:export");
                        exportWake.setReferenceCounted(false);
                        exportWake.acquire(30 * 60 * 1000L);
                    }
                }
            } else {
                if (exportWakeCount > 0) exportWakeCount--;
                if (exportWakeCount == 0 && exportWake != null) {
                    try { if (exportWake.isHeld()) exportWake.release(); } catch (RuntimeException ignored) { }
                    exportWake = null;
                }
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "wake lock: " + e.getMessage());
        }
    }

    private void startMcpService(String port) {
        final String p = port;
        // Wait for the notification permission result before starting the foreground service,
        // otherwise the service can start (and miss its notification) while the dialog is up.
        withNotifyPermission(() -> startMcpServiceNow(p));
    }

    private void startMcpServiceNow(String port) {
        try {
            Intent si = new Intent(this, BobMcpService.class).setAction(BobMcpService.ACTION_START);
            if (port != null) si.putExtra(BobMcpService.EXTRA_PORT, port);
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(si);
            else startService(si);
        } catch (RuntimeException e) {
            Log.w(TAG, "could not start MCP service: " + e.getMessage());
        }
    }

    private void stopMcpService() {
        try {
            Intent si = new Intent(this, BobMcpService.class).setAction(BobMcpService.ACTION_STOP);
            si.putExtra("from_ui", true);
            startService(si);
        } catch (RuntimeException e) {
            stopService(new Intent(this, BobMcpService.class));
        }
    }

    /** Called when the MCP foreground service stops (e.g. from its notification Stop action). */
    static void mcpServiceStopped(Context ctx) {
        final String addr = sAddress;
        if (addr == null || addr.isEmpty()) return;
        new Thread(() -> {
            HttpURLConnection c = null;
            try {
                Uri u = Uri.parse(addr);
                String key = u.getQueryParameter("k");
                URL url = new URL(u.getScheme() + "://" + u.getAuthority() + "/settings" + (key != null ? "?k=" + Uri.encode(key) : ""));
                c = (HttpURLConnection) url.openConnection();
                c.setConnectTimeout(3000);
                c.setReadTimeout(3000);
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                byte[] body = "{\"mcpEnabled\":false}".getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = c.getOutputStream()) { os.write(body); }
                c.getResponseCode();
            } catch (Exception ignored) {
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
            }
        }, "bob-mcp-off").start();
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
                view.postDelayed(() -> {
                    if (!isFinishing()) {
                        refreshStorageInfo();
                        sharePending();
                    }
                }, 400);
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

    private void shareExport(Uri uri, String name, String mime, boolean toast) {
        String where = storage == null ? "Downloads/Bob3D/" + name : storage.where(name);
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
            if (toast) Toast.makeText(MainActivity.this, "Saved to " + where, Toast.LENGTH_SHORT).show();
        } catch (RuntimeException e) {
            Log.w(TAG, "share failed: " + e.getMessage());
            if (toast) Toast.makeText(MainActivity.this, "Saved to " + where, Toast.LENGTH_LONG).show();
        }
    }

    /** Receives exported bytes from the local UI in chunks, saves them to Downloads/Bob3D and opens the share sheet. */
    private final class Bridge {
        private File tmpFile;
        private String pendingName;
        private String pendingMime;
        private boolean pendingReplace;
        private volatile boolean mp4Cancel = false;
        private volatile String mp4ActiveJob = "";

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
            try {
                return storage != null && storage.fileExists(cleanName(name)) ? "true" : "false";
            } catch (Exception e) {
                return "false";
            }
        }

        @JavascriptInterface
        public synchronized String listExports() {
            if (storage == null) return "{\"files\":[]}";
            return storage.listExports().toString();
        }

        @JavascriptInterface
        public synchronized String deleteExport(String name) {
            if (storage == null) return "{\"ok\":false,\"error\":\"storage unavailable\"}";
            return storage.deleteExport(cleanName(name)).toString();
        }

        @JavascriptInterface
        public synchronized String clearExports() {
            if (storage == null) return "{\"ok\":false,\"error\":\"storage unavailable\"}";
            return storage.clearExports().toString();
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
                // Fallback synchronous path: raw Y4M frames -> H.264 MP4 with Android's own codec.
                File mp4 = new File(src.getParentFile(), "pending.mp4");
                try {
                    transcodeY4mToMp4(src, mp4, null, null);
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
            return saveFile(name, mime, replace, src, true).toString();
        }

        /** Saves one completed file into the active storage (chosen SAF folder or Downloads/Bob3D). */
        JSONObject saveFile(String name, String mime, boolean replace, File src, boolean openShare) {
            JSONObject out = new JSONObject();
            String clean = cleanName(name);
            String cleanM = cleanMime(mime);
            try {
                if (storage == null) throw new IOException("storage unavailable");
                out = storage.saveExport(clean, cleanM, replace, src);
                if (out.optBoolean("ok", false)) {
                    String actual = out.optString("name", clean);
                    out.put("where", storage.where(actual));
                    String uriStr = out.optString("uri", "");
                    if (!uriStr.isEmpty()) {
                        final Uri uri = Uri.parse(uriStr);
                        final String shown = actual;
                        final String mimeOut = cleanM;
                        final boolean html = "text/html".equals(cleanM) || shown.toLowerCase(Locale.ROOT).endsWith(".html") || shown.toLowerCase(Locale.ROOT).endsWith(".htm");
                        runOnUiThread(() -> {
                            if (web != null) {
                                web.postDelayed(() -> {
                                    if (isFinishing()) return;
                                    if (html) openHtmlInBrowser(uri, shown);
                                    else if (openShare) MainActivity.this.shareExport(uri, shown, mimeOut, true);
                                }, 350);
                            } else if (!html && openShare) {
                                MainActivity.this.shareExport(uri, shown, mimeOut, true);
                            }
                        });
                    }
                }
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                src.delete();
                try { out.put("ok", false); out.put("error", errorText(e)); } catch (Exception ignored) { }
            }
            refreshStorageInfo();
            return out;
        }

        /** Opens the Android share sheet for a saved export (active storage first, then Downloads/Bob3D). */
        @JavascriptInterface
        public synchronized String shareExport(String name) {
            String clean = cleanName(name);
            try {
                if (storage == null) return "{\"ok\":false,\"error\":\"storage unavailable\"}";
                JSONObject r = storage.resolveExport(clean);
                if (!r.optBoolean("ok", false)) return "{\"ok\":false,\"error\":\"not found\"}";
                final Uri uri = Uri.parse(r.optString("uri", ""));
                final String shown = r.optString("name", clean);
                final String mime = r.optString("mime", "application/octet-stream");
                runOnUiThread(() -> MainActivity.this.shareExport(uri, shown, mime, false));
                return "{\"ok\":true}";
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + jsonString(errorText(e)) + "}";
            }
        }

        /** Opens an exported HTML viewer in a real browser/chooser (never the AOSP HTML viewer). */
        @JavascriptInterface
        public synchronized String openHtml(String name) {
            String clean = cleanName(name);
            try {
                if (storage == null) return "{\"ok\":false,\"error\":\"storage unavailable\"}";
                JSONObject r = storage.resolveExport(clean);
                if (!r.optBoolean("ok", false)) return "{\"ok\":false,\"error\":\"not found\"}";
                final Uri uri = Uri.parse(r.optString("uri", ""));
                final String shown = r.optString("name", clean);
                runOnUiThread(() -> openHtmlInBrowser(uri, shown));
                return "{\"ok\":true}";
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + jsonString(errorText(e)) + "}";
            }
        }

        private void emitMp4(String json) {
            runOnUiThread(() -> {
                if (web != null) web.evaluateJavascript("window.__mp4Progress&&window.__mp4Progress(" + jsonString(json) + ")", null);
            });
        }

        /**
         * Phase 2 of MP4 export: transcodes the already-received Y4M chunks on a background thread and
         * reports frame progress via window.__mp4Progress({jobId, phase:'encode', ...}).
         */
        @JavascriptInterface
        public String startMp4Encode(String jobId) {
            final File src, dst;
            final String name, mime;
            final boolean replace;
            final String jid = jobId == null ? "" : jobId;
            synchronized (this) {
                if (tmpFile == null || pendingName == null || pendingMime == null) {
                    return "{\"ok\":false,\"error\":\"no export in progress\"}";
                }
                if (!"video/mp4".equals(pendingMime) || !isY4mFile(tmpFile)) {
                    return "{\"ok\":false,\"error\":\"not a Y4M MP4 export\"}";
                }
                src = tmpFile;
                name = pendingName;
                mime = pendingMime;
                replace = pendingReplace;
                tmpFile = null;
                pendingName = null;
                pendingMime = null;
                pendingReplace = false;
                dst = new File(src.getParentFile(), "pending.mp4");
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
                mp4Cancel = false;
                mp4ActiveJob = jid;
            }
            holdExportWake(true);
            Thread t = new Thread(() -> {
                try {
                    ExportProgress progress = (done, total) -> {
                        if (!jid.equals(mp4ActiveJob)) return; // stale job: never emit
                        try {
                            JSONObject p = new JSONObject();
                            p.put("jobId", jid);
                            p.put("phase", "encode");
                            p.put("status", "busy");
                            p.put("done", done);
                            p.put("total", total);
                            p.put("pct", total > 0 ? (int) Math.round(100.0 * done / total) : 0);
                            p.put("text", "Encoding MP4 · " + done + "/" + total);
                            emitMp4(p.toString());
                        } catch (Exception ignored) { }
                    };
                    transcodeY4mToMp4(src, dst, progress, () -> mp4Cancel && jid.equals(mp4ActiveJob));
                    JSONObject ev = new JSONObject();
                    ev.put("jobId", jid);
                    ev.put("phase", "encode");
                    ev.put("done", true);
                    if (mp4Cancel) {
                        ev.put("status", "cancelled");
                        ev.put("text", "Encoding cancelled.");
                        Log.i(TAG, "MP4 phase=encode cancelled job=" + jid);
                    } else {
                        JSONObject saved = saveFile(name, mime, replace, dst, true);
                        boolean ok = saved.optBoolean("ok", false);
                        ev.put("status", ok ? "ok" : "error");
                        if (ok) {
                            ev.put("name", saved.optString("name", name));
                            ev.put("size", saved.optLong("size", 0));
                        } else {
                            ev.put("error", saved.optString("error", "could not save the MP4"));
                        }
                        Log.i(TAG, "MP4 phase=encode status=" + (ok ? "ok" : "error") + " job=" + jid);
                    }
                    emitMp4(ev.toString());
                } catch (Exception e) {
                    try {
                        JSONObject ev = new JSONObject();
                        ev.put("jobId", jid);
                        ev.put("phase", "encode");
                        ev.put("done", true);
                        if (mp4Cancel) {
                            ev.put("status", "cancelled");
                            ev.put("text", "Encoding cancelled.");
                            Log.i(TAG, "MP4 phase=encode cancelled job=" + jid + " (" + errorText(e) + ")");
                        } else {
                            ev.put("status", "error");
                            ev.put("error", errorText(e));
                            Log.w(TAG, "MP4 phase=encode failed job=" + jid + ": " + errorText(e));
                        }
                        emitMp4(ev.toString());
                    } catch (Exception ignored) { }
                } finally {
                    // Always remove the temporary Y4M source and any partial/leftover MP4.
                    //noinspection ResultOfMethodCallIgnored
                    src.delete();
                    //noinspection ResultOfMethodCallIgnored
                    dst.delete();
                    if (jid.equals(mp4ActiveJob)) mp4ActiveJob = "";
                    holdExportWake(false);
                }
            }, "bob-mp4-encode");
            t.setDaemon(true);
            t.start();
            return "ok";
        }

        @JavascriptInterface
        public String cancelMp4Encode(String jobId) {
            if (jobId == null || jobId.equals(mp4ActiveJob)) {
                mp4Cancel = true;
                return "ok";
            }
            return "stale";
        }

        @JavascriptInterface
        public void wakeExport(String active) {
            holdExportWake("true".equals(String.valueOf(active)));
        }

        @JavascriptInterface
        public String getChatConfig() {
            return chat == null ? "{}" : chat.getConfigJson();
        }

        @JavascriptInterface
        public String saveChatConfig(String json) {
            return chat == null ? "{\"ok\":false}" : chat.saveConfigJson(json);
        }

        @JavascriptInterface
        public String chatSend(String json) {
            if (chat == null) return "{\"ok\":false}";
            try {
                JSONObject o = new JSONObject(json);
                JSONArray atts = o.optJSONArray("attachments");
                String script = o.has("script") && !o.isNull("script") ? o.optString("script", "") : null;
                chat.send(o.optString("id", ""), o.optString("text", ""), script, atts, o.optString("chatId", ""));
                return "{\"ok\":true}";
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + jsonString(errorText(e)) + "}";
            }
        }

        @JavascriptInterface
        public String saveUiChat(String json) {
            return chat == null ? "{\"ok\":false}" : chat.saveUiChatJson(json);
        }

        @JavascriptInterface
        public String saveChatThumb(String chatId, String dataUrl) {
            if (chat == null || storage == null) return "{\"ok\":false}";
            try {
                Bitmap thumb = Storage.createThumbFromDataUrl(dataUrl, 480);
                if (thumb == null) return "{\"ok\":false,\"error\":\"could not create thumbnail\"}";
                String fileName = storage.saveChatThumb(chatId, thumb);
                thumb.recycle();
                if (fileName == null) return "{\"ok\":false,\"error\":\"could not save thumbnail\"}";
                chat.setChatThumb(chatId, fileName);
                JSONObject r = new JSONObject();
                r.put("ok", true);
                r.put("thumb", fileName);
                return r.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + jsonString(errorText(e)) + "}";
            }
        }

        @JavascriptInterface
        public String listChats() {
            return chat == null ? "{\"chats\":[]}" : chat.listChatsJson();
        }

        @JavascriptInterface
        public String openChat(String id) {
            return chat == null ? "{\"ok\":false}" : chat.openChatJson(id);
        }

        @JavascriptInterface
        public String loadChatThumb(String fileName) {
            if (storage == null) return "{\"ok\":false}";
            try {
                Bitmap thumb = storage.loadChatThumb(fileName);
                if (thumb == null) return "{\"ok\":false}";
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                thumb.compress(Bitmap.CompressFormat.JPEG, 75, baos);
                thumb.recycle();
                String b64 = Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
                JSONObject r = new JSONObject();
                r.put("ok", true);
                r.put("data", "data:image/jpeg;base64," + b64);
                return r.toString();
            } catch (Exception e) {
                return "{\"ok\":false,\"error\":" + jsonString(errorText(e)) + "}";
            }
        }

        @JavascriptInterface
        public String deleteChat(String id) {
            return chat == null ? "{\"ok\":false}" : chat.deleteChatJson(id);
        }

        @JavascriptInterface
        public String fetchModels(String req) {
            return chat == null ? "{\"ok\":false,\"error\":\"chat unavailable\"}" : chat.fetchModelsJson(req);
        }

        @JavascriptInterface
        public String getModelName() {
            return chat == null ? "bob-model" : chat.getModelName();
        }

        @JavascriptInterface
        public String setModelName(String name) {
            if (chat != null) chat.setModelName(name);
            try {
                return new JSONObject().put("ok", true).put("name", chat == null ? "bob-model" : chat.getModelName()).toString();
            } catch (Exception e) {
                return "{\"ok\":false}";
            }
        }

        @JavascriptInterface
        public String storageInfo() {
            return storage == null ? "{}" : storage.info().toString();
        }

        @JavascriptInterface
        public String useAppStorage() {
            if (storage != null) storage.setApp();
            refreshStorageInfo();
            return storage == null ? "{}" : storage.info().toString();
        }

        @JavascriptInterface
        public void chooseFolder(String copyExisting) {
            boolean copy = "true".equals(String.valueOf(copyExisting)) || "1".equals(String.valueOf(copyExisting));
            MainActivity.this.chooseFolder(copy);
        }

        @JavascriptInterface
        public void pickAttachment(String kind) {
            MainActivity.this.pickAttachment(kind);
        }

        @JavascriptInterface
        public void startVoice() {
            runOnUiThread(MainActivity.this::requestVoiceStart);
        }

        @JavascriptInterface
        public void stopVoice() {
            runOnUiThread(MainActivity.this::requestVoiceStop);
        }

        @JavascriptInterface
        public void setBackgroundRender(String on) {
            boolean enabled = "true".equals(String.valueOf(on)) || "1".equals(String.valueOf(on));
            try {
                storage.prefs().edit().putBoolean("backgroundRender", enabled).apply();
            } catch (RuntimeException ignored) { }
        }

        @JavascriptInterface
        public void renderBegin(String jobId, String format) {
            final String job = jobId == null ? "" : jobId;
            final String fmt = format == null ? "" : format;
            renderBgJob = job;
            runOnUiThread(() -> {
                boolean enabled = storage != null && storage.prefs().getBoolean("backgroundRender", false);
                if (!enabled) return;
                withNotifyPermission(() -> {
                    // Only start the foreground service if this export is still running and notifications are allowed;
                    // otherwise the in-app UI progress is used and no invisible/stale service is left behind.
                    if (storage == null || !storage.prefs().getBoolean("backgroundRender", false)) return;
                    if (!job.equals(renderBgJob)) return;
                    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return;
                    BobRenderService.start(MainActivity.this, job, fmt);
                });
            });
        }

        @JavascriptInterface
        public void renderUpdate(String json) {
            if (BobRenderService.isRunning()) BobRenderService.update(MainActivity.this, json);
        }

        @JavascriptInterface
        public void renderFinish(String json) {
            renderBgJob = "";
            if (BobRenderService.isRunning()) BobRenderService.finish(MainActivity.this, json);
        }

        @JavascriptInterface
        public void chatStop() {
            if (chat != null) chat.stop();
        }

        @JavascriptInterface
        public void chatRetry() {
            if (chat != null) chat.retryNow();
        }

        @JavascriptInterface
        public void chatReset() {
            if (chat != null) chat.reset();
        }

        @JavascriptInterface
        public String copyText(String s) {
            try {
                final String txt = s == null ? "" : s;
                runOnUiThread(() -> {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Bob 3D", txt));
                });
                return "ok";
            } catch (RuntimeException e) {
                return "no";
            }
        }

        @JavascriptInterface
        public void startMcpService(String port) {
            runOnUiThread(() -> MainActivity.this.startMcpService(port));
        }

        @JavascriptInterface
        public void stopMcpService() {
            runOnUiThread(MainActivity.this::stopMcpService);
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

    public interface ExportProgress {
        void onProgress(int done, int total);
    }

    public interface CancelCheck {
        boolean isCancelled();
    }

    /**
     * Hardened Y4M (raw I420 video from Bob) -> H.264 MP4 encoder using MediaCodec + MediaMuxer.
     * Feeds input frames while draining all available output buffers; waits for the codec's
     * output EOS before stopping; only starts the muxer after INFO_OUTPUT_FORMAT_CHANGED;
     * uses strict monotonic PTS, reports per-frame progress, and cancels cleanly.
     */
    public static void transcodeY4mToMp4(File src, File dst, ExportProgress cb, CancelCheck cancel) throws Exception {
        MediaCodec codec = null;
        MediaMuxer muxer = null;
        boolean muxStarted = false;
        boolean success = false;
        long framesRead = 0, framesQueued = 0, framesWritten = 0;
        int tryAgainIn = 0, tryAgainOut = 0;
        boolean eosQueued = false, outEos = false;
        long lastPtsUs = -1L;
        try {
            // Read the Y4M header once to get dimensions/fps and the exact byte length of the header line.
            int w = 0, h = 0, fpsNum = 24, fpsDen = 1;
            long headerLen = 0;
            String header;
            try (FileInputStream fis = new FileInputStream(src)) {
                java.io.ByteArrayOutputStream hb = new java.io.ByteArrayOutputStream();
                int c;
                while ((c = fis.read()) >= 0) {
                    hb.write(c);
                    headerLen++;
                    if (c == '\n') break;
                    if (headerLen > 4096) break;
                }
                header = hb.toString("US-ASCII").trim();
            }
            if (!header.startsWith("YUV4MPEG2")) throw new IOException("not a Y4M video");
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
            if (header.contains("C422") || header.contains("C444") || header.contains("Cmono"))
                throw new IOException("unsupported Y4M chroma (expected 4:2:0)");
            if (w <= 0 || h <= 0 || (long) w * h > 40_000_000L) throw new IOException("unsupported video size in the Y4M header");
            int fps = Math.max(1, Math.min(240, Math.round((float) fpsNum / Math.max(1, fpsDen))));
            int encW = (w + 1) & ~1, encH = (h + 1) & ~1;
            int cw = (w + 1) / 2, ch = (h + 1) / 2;
            int frameBytes = 6 + w * h + cw * ch * 2; // "FRAME\n" + Y + U + V
            long dataLen = Math.max(0, src.length() - headerLen);
            int totalFrames = (int) Math.max(1, dataLen / frameBytes);
            byte[] y = new byte[w * h], u = new byte[cw * ch], v = new byte[cw * ch];

            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", encW, encH);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
            long bitrate = Math.max(200_000L, Math.min(6_000_000L, (long) encW * encH * fps * 10L / 100L));
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, (int) bitrate);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            try {
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            } catch (RuntimeException ignored) { }

            Log.i(TAG, "MP4 phase=encode start " + encW + "x" + encH + " @" + fps + "fps frames=" + totalFrames + " bitrate=" + bitrate);
            codec = MediaCodec.createEncoderByType("video/avc");
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            //noinspection ResultOfMethodCallIgnored
            dst.delete();
            muxer = new MediaMuxer(dst.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int track = -1;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long deadline = System.currentTimeMillis() + 300_000L;

            try (InputStream in = new java.io.BufferedInputStream(new FileInputStream(src), 1 << 20)) {
                readAsciiLine(in); // skip the header line (already parsed)
                while (!outEos) {
                    if (cancel != null && cancel.isCancelled()) throw new IOException("cancelled");
                    if (System.currentTimeMillis() > deadline) throw new IOException("the device encoder timed out");

                    // Feed one input frame when an input buffer is free (short 10 ms wait).
                    if (!eosQueued) {
                        int inIndex = codec.dequeueInputBuffer(10_000);
                        if (inIndex >= 0) {
                            String fl = readAsciiLine(in);
                            if (fl == null) {
                                codec.queueInputBuffer(inIndex, 0, 0, framesQueued * 1_000_000L / fps, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                eosQueued = true;
                            } else {
                                if (!fl.startsWith("FRAME")) throw new IOException("corrupt Y4M frame marker");
                                readFully(in, y); readFully(in, u); readFully(in, v);
                                Image img = codec.getInputImage(inIndex);
                                if (img == null) throw new IOException("the device encoder did not provide an input image");
                                fillImage(img, y, u, v, w, h, encW, encH);
                                codec.queueInputBuffer(inIndex, 0, encW * encH * 3 / 2, framesQueued * 1_000_000L / fps, 0);
                                framesQueued++;
                                framesRead++;
                            }
                        } else if (inIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            tryAgainIn++;
                        }
                    }

                    // Drain every available output buffer (10 ms wait when waiting for encoder EOS/completion).
                    int waitUs = eosQueued ? 10_000 : 0;
                    for (;;) {
                        int outIndex = codec.dequeueOutputBuffer(info, waitUs);
                        waitUs = 0;
                        if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                            tryAgainOut++;
                            break;
                        }
                        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            if (!muxStarted) {
                                track = muxer.addTrack(codec.getOutputFormat());
                                muxer.start();
                                muxStarted = true;
                            }
                            continue;
                        }
                        if (outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) continue;
                        if (outIndex < 0) continue;
                        ByteBuffer ob = codec.getOutputBuffer(outIndex);
                        if (ob != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxStarted) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            if (info.presentationTimeUs <= lastPtsUs) info.presentationTimeUs = lastPtsUs + 1; // strictly monotonic
                            muxer.writeSampleData(track, ob, info);
                            lastPtsUs = info.presentationTimeUs;
                            framesWritten++;
                            if (cb != null) {
                                int done = (int) Math.min(totalFrames, framesWritten);
                                cb.onProgress(done, totalFrames);
                            }
                        }
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        codec.releaseOutputBuffer(outIndex, false);
                        if (eos) {
                            outEos = true;
                            break;
                        }
                    }
                }
            }
            if (framesWritten == 0) throw new IOException("the Y4M video has no frames");
            success = true;
            Log.i(TAG, "MP4 phase=encode done inputFrames=" + framesRead + " queued=" + framesQueued + " written=" + framesWritten
                    + " total=" + totalFrames + " tryAgainIn=" + tryAgainIn + " tryAgainOut=" + tryAgainOut + " eosQueued=" + eosQueued + " eosOut=" + outEos);
        } catch (Exception e) {
            Log.w(TAG, "MP4 phase=encode failed/cancelled: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                    + " read=" + framesRead + " queued=" + framesQueued + " written=" + framesWritten
                    + " tryAgainIn=" + tryAgainIn + " tryAgainOut=" + tryAgainOut + " eosQueued=" + eosQueued + " eosOut=" + outEos);
            throw e;
        } finally {
            if (codec != null) {
                try { codec.stop(); } catch (Exception ignored) { }
                try { codec.release(); } catch (Exception ignored) { }
            }
            if (muxer != null) {
                try { if (muxStarted) muxer.stop(); } catch (Exception ignored) { }
                try { muxer.release(); } catch (Exception ignored) { }
            }
            if (!success) {
                // Partial MP4 is never left behind on failure or cancellation.
                //noinspection ResultOfMethodCallIgnored
                dst.delete();
            }
        }
    }

    private void startProgram() {
        address = null;
        if (sProgram != null && sProgram.isAlive() && sAddress != null) {
            program = sProgram;
            address = sAddress;
            runOnUiThread(() -> showWeb(sAddress));
            return;
        }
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
            sProgram = program;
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
                        sAddress = it;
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
        if (receiverRegistered && mcpReceiver != null) {
            try { unregisterReceiver(mcpReceiver); } catch (RuntimeException ignored) { }
            receiverRegistered = false;
        }
        Process mine = program;
        program = null;
        // While the MCP foreground service runs, keep the embedded server (and its stable port/token)
        // alive in this app process when the Activity goes away; a later Activity reuses it.
        if (mine != null && !BobMcpService.isRunning()) {
            mine.destroy();
            sProgram = null;
            sAddress = null;
        }
        if (bridge != null) bridge.cleanup();
        voiceSessionActive = false;
        voiceSessionSeq++;
        voiceHandler.removeCallbacks(voiceStartTimeout);
        if (speech != null) {
            try { speech.destroy(); } catch (RuntimeException ignored) { }
            speech = null;
        }
        holdExportWake(false);
        holdExportWake(false);
        super.onDestroy();
    }
}
