// SPDX-License-Identifier: Apache-2.0
// Host activity for Bob on Android (adapted from qubitpage/rattle-windows android-kit).
// Launches the packaged native binary (libmain.so) from nativeLibraryDir:
// - If the first stdout line is http://127.0.0.1:PORT/..., opens a full-screen WebView.
// - Otherwise displays an interactive monospace console.
package dev.bobdroid.bob;

import android.Manifest;
import android.app.Activity;
import android.app.DownloadManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.inputmethod.EditorInfo;
import android.webkit.URLUtil;
import android.webkit.WebResourceRequest;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String TAG = "BobAndroid";
    private static final int MOST_TEXT = 200_000;

    private Process program;
    private WebView web;
    private TextView text;
    private ScrollView scroll;
    private String address;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                this::back
            );
        }
        showConsole();
        startProgram();
    }

    private void show(View view) {
        LinearLayout frame = new LinearLayout(this);
        int back = isNight() ? Color.rgb(18, 18, 22) : Color.rgb(246, 247, 249);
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
            getWindow().getInsetsController().setSystemBarsAppearance(isNight() ? 0 : light, light);
        }
    }

    @SuppressWarnings("deprecation")
    private void setBarColors(int color) {
        getWindow().setStatusBarColor(color);
        getWindow().setNavigationBarColor(color);
        if (Build.VERSION.SDK_INT < 30 && !isNight()) {
            getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
            );
        }
    }

    private boolean isNight() {
        return (getResources().getConfiguration().uiMode & 0x30) == 0x20;
    }

    private void showConsole() {
        int front = isNight() ? Color.rgb(230, 230, 234) : Color.rgb(24, 24, 28);
        int pad = (int) (12 * getResources().getDisplayMetrics().density);
        text = new TextView(this);
        text.setTypeface(Typeface.MONOSPACE);
        text.setTextColor(front);
        text.setTextIsSelectable(true);
        text.setPadding(pad, pad, pad, pad);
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
        if (program != null && !program.isAlive() && address == null && web == null && text.length() == 0) {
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
        super.onDestroy();
    }
}
