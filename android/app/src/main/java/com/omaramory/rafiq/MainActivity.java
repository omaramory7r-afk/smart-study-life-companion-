package com.omaramory.rafiq;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.view.KeyEvent;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.Locale;

public class MainActivity extends Activity {

    private WebView web;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.addJavascriptInterface(new Bridge(), "RafiqAndroid");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return openOutside(request.getUrl());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return openOutside(Uri.parse(url));
            }
        });
        web.setWebChromeClient(new WebChromeClient());

        setContentView(web);
        web.loadUrl("file:///android_asset/index.html");
        Notifier.ensureChannel(this);
        initTts();
    }

    private void initTts() {
        tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            public void onInit(int status) {
                if (status != TextToSpeech.SUCCESS || tts == null) {
                    return;
                }
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String id) {
                    }

                    @Override
                    public void onDone(String id) {
                        notifySpoken();
                    }

                    @Override
                    public void onError(String id) {
                        notifySpoken();
                    }

                    @Override
                    public void onStop(String id, boolean interrupted) {
                        notifySpoken();
                    }
                });
                ttsReady = true;
            }
        });
    }

    private void notifySpoken() {
        runOnUiThread(new Runnable() {
            public void run() {
                if (web != null) {
                    web.evaluateJavascript("window.__ttsDone&&window.__ttsDone()", null);
                }
            }
        });
    }

    private Locale localeOf(String lang) {
        String s = (lang == null || lang.isEmpty()) ? "ar-EG" : lang;
        s = s.replace('_', '-');
        String[] parts = s.split("-");
        if (parts.length > 1) {
            return new Locale(parts[0], parts[1]);
        }
        return new Locale(parts[0]);
    }

    private boolean openOutside(Uri uri) {
        String scheme = uri.getScheme() == null ? "" : uri.getScheme();
        if (scheme.startsWith("http")) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, uri));
            } catch (Exception ignored) {
            }
            return true;
        }
        return false;
    }

    private class Bridge {
        @JavascriptInterface
        public String notify(String title, String body) {
            try {
                Notifier.post(MainActivity.this, System.currentTimeMillis(), title, body);
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String notifyState() {
            try {
                return Notifier.allowed(MainActivity.this) ? "granted" : "ask";
            } catch (Exception e) {
                return "ask";
            }
        }

        @JavascriptInterface
        public String requestNotifyPermission() {
            try {
                Notifier.ensureChannel(MainActivity.this);
                if (Notifier.allowed(MainActivity.this)) {
                    return "granted";
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    runOnUiThread(new Runnable() {
                        public void run() {
                            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1001);
                        }
                    });
                    return "asked";
                }
                return Notifier.allowed(MainActivity.this) ? "granted" : "denied";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String scheduleReminder(long id, String title, String body, long atMillis) {
            try {
                Reminders.schedule(MainActivity.this, id, title, body, atMillis);
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public void cancelReminder(long id) {
            try {
                Reminders.cancel(MainActivity.this, id);
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public String ttsSpeak(String text, String lang, float rate) {
            if (tts == null || !ttsReady) {
                return "notready";
            }
            try {
                int avail = tts.setLanguage(localeOf(lang));
                if (avail == TextToSpeech.LANG_MISSING_DATA || avail == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.getDefault());
                }
                tts.setSpeechRate(rate > 0 ? rate : 1.0f);
                int r = tts.speak(text == null ? "" : text, TextToSpeech.QUEUE_FLUSH, null, "u" + System.nanoTime());
                return r == TextToSpeech.SUCCESS ? "ok" : "error";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public void ttsStop() {
            try {
                if (tts != null) {
                    tts.stop();
                }
            } catch (Exception ignored) {
            }
        }

        @JavascriptInterface
        public boolean ttsReady() {
            return ttsReady;
        }

        @JavascriptInterface
        public String saveFile(String name, String mime, String base64) {
            try {
                byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
                String safe = (name == null || name.trim().isEmpty()) ? "rafiq-file" : name.replaceAll("[/\\\\:*?\"<>|]", "_");
                String type = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, safe);
                    cv.put(MediaStore.Downloads.MIME_TYPE, type);
                    cv.put(MediaStore.Downloads.IS_PENDING, 1);
                    Uri item = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (item == null) {
                        return "error";
                    }
                    OutputStream out = getContentResolver().openOutputStream(item);
                    if (out == null) {
                        return "error";
                    }
                    out.write(bytes);
                    out.close();
                    cv.clear();
                    cv.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(item, cv, null, null);
                } else {
                    File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!dir.exists()) {
                        dir.mkdirs();
                    }
                    FileOutputStream out = new FileOutputStream(new File(dir, safe));
                    out.write(bytes);
                    out.close();
                }
                final String shown = safe;
                runOnUiThread(new Runnable() {
                    public void run() {
                        Toast.makeText(MainActivity.this, "تم الحفظ في التنزيلات: " + shown, Toast.LENGTH_LONG).show();
                    }
                });
                return "ok";
            } catch (Exception e) {
                return "error: " + e.getMessage();
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == 1001) {
            final String state = (results.length > 0 && results[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) ? "granted" : "denied";
            runOnUiThread(new Runnable() {
                public void run() {
                    if (web != null) {
                        web.evaluateJavascript("window.__notifyPerm&&window.__notifyPerm('" + state + "')", null);
                    }
                }
            });
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (keyCode == KeyEvent.KEYCODE_BACK && web != null && web.canGoBack()) {
            web.goBack();
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        if (web != null) {
            web.destroy();
            web = null;
        }
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Exception ignored) {
            }
            tts = null;
        }
        super.onDestroy();
    }
}
