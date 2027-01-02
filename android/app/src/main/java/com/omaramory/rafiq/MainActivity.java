package com.omaramory.rafiq;

import android.app.Activity;
import android.app.AlarmManager;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Message;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.view.KeyEvent;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_PICK_FILE = 4101;
    private static final int REQ_LOCATION = 4102;

    private WebView web;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private volatile int ttsAt = 0;
    private final java.util.Map<String, File> ttsFiles = new java.util.concurrent.ConcurrentHashMap<String, File>();
    private final java.util.Map<String, String> ttsOut = new java.util.concurrent.ConcurrentHashMap<String, String>();
    private final java.util.Map<String, OutputStream> outStreams = new java.util.concurrent.ConcurrentHashMap<String, OutputStream>();
    private final java.util.Map<String, Uri> outUris = new java.util.concurrent.ConcurrentHashMap<String, Uri>();
    private PowerManager.WakeLock audioLock;
    private ValueCallback<Uri[]> fileCallback;
    private GeolocationPermissions.Callback geoCallback;
    private String geoOrigin;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        /* كل تشغيل: نضمن إن الإشعارات والقناة موجودين، ونعيد تسليح كل التنبيهات
           لأن أندرويد بيلغيها لو التطبيق اتقفل بالقوة أو اتحدّث. */
        try {
            Notifier.ensureChannel(this);
        } catch (Exception ignored) {
        }
        try {
            Reminders.restore(this);
        } catch (Exception ignored) {
        }
        try {
            Auto.rearm(this, true);
        } catch (Exception ignored) {
        }

        web = new WebView(this);
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setSupportMultipleWindows(true);
        s.setGeolocationEnabled(true);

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

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                    fileCallback = null;
                }
                fileCallback = callback;
                try {
                    Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                    i.addCategory(Intent.CATEGORY_OPENABLE);
                    i.setType("*/*");
                    List<String> types = acceptedTypes(params);
                    if (!types.isEmpty()) {
                        i.putExtra(Intent.EXTRA_MIME_TYPES, types.toArray(new String[0]));
                    }
                    if (params != null && params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                    }
                    startActivityForResult(i, REQ_PICK_FILE);
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
            }

            @Override
            public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
                if (Build.VERSION.SDK_INT < 23
                        || checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                        || checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                    callback.invoke(origin, true, false);
                    return;
                }
                geoCallback = callback;
                geoOrigin = origin;
                requestPermissions(new String[]{
                        android.Manifest.permission.ACCESS_FINE_LOCATION,
                        android.Manifest.permission.ACCESS_COARSE_LOCATION}, REQ_LOCATION);
            }

            @Override
            public boolean onCreateWindow(WebView view, boolean isDialog, boolean isUserGesture, Message resultMsg) {
                final WebView probe = new WebView(MainActivity.this);
                probe.setWebViewClient(new WebViewClient() {
                    @Override
                    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest request) {
                        openOutside(request.getUrl());
                        probe.destroy();
                        return true;
                    }

                    @Override
                    @SuppressWarnings("deprecation")
                    public boolean shouldOverrideUrlLoading(WebView v, String url) {
                        openOutside(Uri.parse(url));
                        probe.destroy();
                        return true;
                    }
                });
                WebView.WebViewTransport transport = (WebView.WebViewTransport) resultMsg.obj;
                transport.setWebView(probe);
                resultMsg.sendToTarget();
                return true;
            }
        });

        /* أندرويد 15 (API 35) بقى بيفرض الرسم تحت أشرطة النظام (edge-to-edge) على أي
           تطبيق targetSdk بتاعه 35 أو أكتر، ومفيش طريقة ترجع لتحت. بدل ما المحتوى
           يتغطى بشريط الحالة، بنحط هوامش النظام كـ padding على الـ WebView نفسه،
           فالواجهة تفضل بالظبط زي ما هي على أندرويد 14 وأقل. */
        if (Build.VERSION.SDK_INT >= 35) {
            getWindow().setDecorFitsSystemWindows(false);
            web.setOnApplyWindowInsetsListener(new android.view.View.OnApplyWindowInsetsListener() {
                @Override
                public android.view.WindowInsets onApplyWindowInsets(android.view.View v, android.view.WindowInsets insets) {
                    android.graphics.Insets bars = insets.getInsets(
                            android.view.WindowInsets.Type.systemBars()
                                    | android.view.WindowInsets.Type.displayCutout());
                    android.graphics.Insets ime = insets.getInsets(android.view.WindowInsets.Type.ime());
                    v.setPadding(bars.left, bars.top, bars.right, Math.max(bars.bottom, ime.bottom));
                    return android.view.WindowInsets.CONSUMED;
                }
            });
        }
        setContentView(web);
        String startTab = tabFrom(getIntent());
        web.loadUrl(startTab == null
                ? "file:///android_asset/index.html"
                : "file:///android_asset/index.html#" + startTab);
        Notifier.ensureChannel(this);
        initTts();
    }

    private List<String> acceptedTypes(WebChromeClient.FileChooserParams params) {
        List<String> out = new ArrayList<>();
        String[] raw = params == null ? null : params.getAcceptTypes();
        if (raw != null) {
            for (String t : raw) {
                if (t == null) {
                    continue;
                }
                String v = t.trim().toLowerCase(Locale.ROOT);
                if (v.isEmpty()) {
                    continue;
                }
                if (v.startsWith(".")) {
                    if (v.equals(".pdf")) {
                        v = "application/pdf";
                    } else if (v.equals(".txt")) {
                        v = "text/plain";
                    } else if (v.equals(".md")) {
                        v = "text/markdown";
                    } else if (v.equals(".json")) {
                        v = "application/json";
                    } else if (v.equals(".png")) {
                        v = "image/png";
                    } else if (v.equals(".jpg") || v.equals(".jpeg")) {
                        v = "image/jpeg";
                    } else {
                        continue;
                    }
                }
                if (!v.contains("/")) {
                    continue;
                }
                if (!out.contains(v)) {
                    out.add(v);
                }
            }
        }
        return out;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_PICK_FILE) {
            Uri[] result = null;
            if (resultCode == Activity.RESULT_OK && data != null) {
                ClipData clip = data.getClipData();
                if (clip != null && clip.getItemCount() > 0) {
                    result = new Uri[clip.getItemCount()];
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        result[i] = clip.getItemAt(i).getUri();
                    }
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            if (fileCallback != null) {
                fileCallback.onReceiveValue(result);
                fileCallback = null;
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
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

    private void initTts() {
        tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            public void onInit(int status) {
                if (status != TextToSpeech.SUCCESS || tts == null) {
                    return;
                }
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String id) {
                        try {
                            if (id != null && id.length() > 1 && id.charAt(0) == 'p') {
                                int k = Integer.parseInt(id.substring(1));
                                ttsAt = k;
                                notifyAt(k);
                            }
                        } catch (Exception ignored) {
                        }
                    }

                    @Override
                    public void onDone(String id) {
                        File f = ttsFiles.remove(id);
                        if (f != null) {
                            String b64 = "";
                            try {
                                java.io.FileInputStream in = new java.io.FileInputStream(f);
                                byte[] buf = new byte[(int) f.length()];
                                int off = 0, r;
                                while (off < buf.length && (r = in.read(buf, off, buf.length - off)) > 0) off += r;
                                in.close();
                                b64 = Base64.encodeToString(buf, Base64.NO_WRAP);
                            } catch (Exception e) {
                                b64 = "";
                            }
                            try { f.delete(); } catch (Exception e) {}
                            ttsOut.put(id, b64);
                            return;
                        }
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

    private void notifyAt(final int k) {
        runOnUiThread(new Runnable() {
            public void run() {
                if (web != null) {
                    web.evaluateJavascript("window.__ttsAt&&window.__ttsAt(" + k + ")", null);
                }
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

    private class Bridge {

        /* 3.5: الحلقة بتتسمع من ملف صوت محفوظ. نخلي المعالج صاحي وقت التشغيل
           عشان الصوت يكمّل والشاشة مقفولة. */
        @JavascriptInterface
        public String audioKeep(boolean on) {
            try {
                if (on) {
                    if (audioLock == null) {
                        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                        audioLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "lumen:podcast");
                        audioLock.setReferenceCounted(false);
                    }
                    audioLock.acquire(60 * 60 * 1000L);
                    return "on";
                }
                if (audioLock != null && audioLock.isHeld()) {
                    audioLock.release();
                }
                return "off";
            } catch (Exception e) {
                return "err";
            }
        }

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
        public String widgetUpdate(String json) {
            try {
                JSONObject o = new JSONObject(json == null ? "{}" : json);
                SharedPreferences.Editor e = getSharedPreferences(Widget.PREFS, 0).edit();
                e.putString("head", o.optString("head", ""));
                e.putString("time", o.optString("time", ""));
                e.putString("wird", o.optString("wird", ""));
                e.putString("foot", o.optString("foot", ""));
                e.apply();
                Widget.refresh(MainActivity.this);
                return "ok";
            } catch (Exception ex) {
                return "error";
            }
        }
        @JavascriptInterface
        public String copyText(String text) {
            try {
                android.content.ClipboardManager cm = (android.content.ClipboardManager)
                        getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                if (cm == null || text == null) return "error";
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Lumen", text));
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String shareText(String text) {
            try {
                if (text == null) return "error";
                Intent send = new Intent(Intent.ACTION_SEND);
                send.setType("text/plain");
                send.putExtra(Intent.EXTRA_TEXT, text);
                Intent chooser = Intent.createChooser(send, "مشاركة الآية");
                chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(chooser);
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

        /* الواجهة تبعت المدينة والطريقة والجدول، وأندرويد يجدول كل التنبيهات بنفسه */
        @JavascriptInterface
        public String configureAlarms(String json) {
            try {
                Auto.configure(MainActivity.this, json);
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public int alarmCount() {
            try {
                return Auto.count(MainActivity.this);
            } catch (Exception e) {
                return 0;
            }
        }

        /* حالة الإشعارات والمنبهات والبطارية — الواجهة بتعرضها وتصلّحها */
        @JavascriptInterface
        public String alarmStatus() {
            JSONObject o = new JSONObject();
            try {
                o.put("notif", Notifier.allowed(MainActivity.this) ? "granted" : "ask");
                AlarmManager am = (AlarmManager) getSystemService(ALARM_SERVICE);
                boolean exact = Build.VERSION.SDK_INT < 31 || (am != null && am.canScheduleExactAlarms());
                o.put("exact", exact);
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                o.put("battery", pm != null && pm.isIgnoringBatteryOptimizations(getPackageName()));
                o.put("sdk", Build.VERSION.SDK_INT);
                o.put("pending", Reminders.pendingIds(MainActivity.this).size());
                o.put("alarms", Auto.count(MainActivity.this));
            } catch (Exception e) {
            }
            return o.toString();
        }

        @JavascriptInterface
        public String openExactSettings() {
            try {
                if (Build.VERSION.SDK_INT >= 31) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                    return "opened";
                }
            } catch (Exception ignored) {
            }
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return "opened";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String openBatterySettings() {
            try {
                if (Build.VERSION.SDK_INT >= 23) {
                    Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
                    i.setData(Uri.parse("package:" + getPackageName()));
                    startActivity(i);
                    return "opened";
                }
            } catch (Exception ignored) {
            }
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
                return "opened";
            } catch (Exception e) {
                return "error";
            }
        }

        /* إعادة تسليح كل التنبيهات فورًا */
        @JavascriptInterface
        public String rearmNow() {
            try {
                Reminders.restore(MainActivity.this);
                Auto.rearm(MainActivity.this, true);
                Widget.refresh(MainActivity.this);
                Widget.scheduleTick(MainActivity.this);
                StudyWidget.refresh(MainActivity.this);
                StudyWidget.scheduleTick(MainActivity.this);
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        /* هل النظام شايف الويدجت أصلًا؟ */
        @JavascriptInterface
        public String widgetStatus() {
            JSONObject o = new JSONObject();
            try {
                AppWidgetManager m = AppWidgetManager.getInstance(MainActivity.this);
                JSONArray prov = new JSONArray();
                List<AppWidgetProviderInfo> list;
                if (Build.VERSION.SDK_INT >= 26) {
                    list = m.getInstalledProvidersForPackage(getPackageName(), android.os.Process.myUserHandle());
                } else {
                    list = m.getInstalledProviders();
                }
                if (list != null) {
                    for (AppWidgetProviderInfo info : list) {
                        if (info != null && info.provider != null
                                && getPackageName().equals(info.provider.getPackageName())) {
                            prov.put(info.provider.getClassName());
                        }
                    }
                }
                o.put("providers", prov);
                o.put("canPin", Build.VERSION.SDK_INT >= 26 && m.isRequestPinAppWidgetSupported());
                int[] a = m.getAppWidgetIds(new ComponentName(MainActivity.this, Widget.class));
                int[] b = m.getAppWidgetIds(new ComponentName(MainActivity.this, StudyWidget.class));
                o.put("placed", (a == null ? 0 : a.length) + (b == null ? 0 : b.length));
            } catch (Exception e) {
            }
            return o.toString();
        }

        /* إضافة الويدجت للشاشة من غير قائمة الويدجت */
        @JavascriptInterface
        public String pinWidget(String which) {
            try {
                if (Build.VERSION.SDK_INT < 26) {
                    return "unsupported";
                }
                AppWidgetManager m = AppWidgetManager.getInstance(MainActivity.this);
                if (!m.isRequestPinAppWidgetSupported()) {
                    return "unsupported";
                }
                Class<?> cls = "study".equals(which) ? StudyWidget.class : Widget.class;
                ComponentName cn = new ComponentName(MainActivity.this, cls);
                m.requestPinAppWidget(cn, null, null);
                return "asked";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String appVersion() {
            try {
                android.content.pm.PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
                return pi.versionName == null ? "" : pi.versionName;
            } catch (Exception e) {
                return "";
            }
        }

        /* قراءة نص من جيتهاب فقط، لفحص التحديث من داخل التطبيق */
        @JavascriptInterface
        public String httpGet(String url) {
            java.net.HttpURLConnection con = null;
            try {
                if (url == null || !(url.startsWith("https://api.github.com/") || url.startsWith("https://raw.githubusercontent.com/"))) {
                    return "error:url";
                }
                con = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
                con.setConnectTimeout(8000);
                con.setReadTimeout(8000);
                con.setRequestProperty("Accept", "application/vnd.github+json");
                con.setRequestProperty("User-Agent", "Lumen-Android");
                int code = con.getResponseCode();
                if (code != 200) {
                    return "error:http" + code;
                }
                java.io.InputStream in = con.getInputStream();
                java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int r, total = 0;
                while ((r = in.read(buf)) > 0) {
                    total += r;
                    if (total > 200000) {
                        break;
                    }
                    bos.write(buf, 0, r);
                }
                in.close();
                return new String(bos.toByteArray(), "UTF-8");
            } catch (Exception e) {
                return "error:" + e.getMessage();
            } finally {
                if (con != null) {
                    try {
                        con.disconnect();
                    } catch (Exception ignored) {
                    }
                }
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

        /* بودكاست: طابور كامل مرة واحدة، فالصوت بيكمل والشاشة مقفولة */
        @JavascriptInterface
        public String ttsPlay(String partsJoined, String lang, float rate, int from) {
            if (tts == null || !ttsReady) {
                return "notready";
            }
            try {
                if (partsJoined == null || partsJoined.trim().isEmpty()) {
                    return "empty";
                }
                String[] raw = partsJoined.split("\\|\\|\\|");
                java.util.ArrayList<String> parts = new java.util.ArrayList<String>();
                for (int i = 0; i < raw.length; i++) {
                    if (raw[i] != null && !raw[i].trim().isEmpty()) {
                        parts.add(raw[i]);
                    }
                }
                if (parts.isEmpty()) {
                    return "empty";
                }
                try {
                    int avail = tts.setLanguage(localeOf(lang));
                    if (avail == TextToSpeech.LANG_MISSING_DATA || avail == TextToSpeech.LANG_NOT_SUPPORTED) {
                        tts.setLanguage(Locale.getDefault());
                    }
                } catch (Exception ignored) {
                }
                tts.setSpeechRate(rate > 0 ? rate : 1.0f);
                int start = Math.max(0, Math.min(from, parts.size() - 1));
                boolean first = true;
                for (int i = start; i < parts.size(); i++) {
                    Bundle prm = new Bundle();
                    int r = tts.speak(parts.get(i), first ? TextToSpeech.QUEUE_FLUSH : TextToSpeech.QUEUE_ADD, prm, "p" + i);
                    if (r != TextToSpeech.SUCCESS) {
                        return first ? "error" : "ok";
                    }
                    first = false;
                }
                ttsAt = start;
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public int ttsIndex() {
            return ttsAt;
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
        public String ttsToFile(String text, String lang, String id) {
            try {
                if (tts == null || !ttsReady || text == null || text.trim().isEmpty() || id == null) return "error";
                try { tts.setLanguage(localeOf(lang)); } catch (Exception e) {}
                File f = new File(getCacheDir(), "synth_" + id + ".wav");
                ttsFiles.put(id, f);
                ttsOut.remove(id);
                Bundle p = new Bundle();
                int r = tts.synthesizeToFile(text, p, f, id);
                if (r != TextToSpeech.SUCCESS) {
                    ttsFiles.remove(id);
                    return "error";
                }
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String ttsTake(String id) {
            if (id == null) return "";
            String v = ttsOut.remove(id);
            return v == null ? "" : v;
        }

        @JavascriptInterface
        public boolean ttsReady() {
            return ttsReady;
        }

        /* حفظ الملفات الكبيرة على أجزاء: لا نمرّر الفيديو كله كنص واحد */
        @JavascriptInterface
        public String fileBegin(String name, String mime) {
            try {
                String safe = (name == null || name.trim().isEmpty()) ? "lumen-file" : name.replaceAll("[/\\\\:*?\"<>|]", "_");
                String type = (mime == null || mime.isEmpty()) ? "application/octet-stream" : mime;
                String id = "f" + System.currentTimeMillis();
                if (Build.VERSION.SDK_INT >= 29) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.DISPLAY_NAME, safe);
                    cv.put(MediaStore.Downloads.MIME_TYPE, type);
                    cv.put(MediaStore.Downloads.IS_PENDING, 1);
                    Uri item = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                    if (item == null) return "error";
                    OutputStream out = getContentResolver().openOutputStream(item);
                    if (out == null) return "error";
                    outStreams.put(id, out);
                    outUris.put(id, item);
                } else {
                    File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                    if (!dir.exists()) dir.mkdirs();
                    outStreams.put(id, new FileOutputStream(new File(dir, safe)));
                }
                return "ok:" + id;
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String fileAppend(String id, String base64) {
            try {
                OutputStream out = outStreams.get(id);
                if (out == null || base64 == null) return "error";
                out.write(Base64.decode(base64, Base64.DEFAULT));
                return "ok";
            } catch (Exception e) {
                return "error";
            }
        }

        @JavascriptInterface
        public String fileFinish(String id) {
            try {
                OutputStream out = outStreams.remove(id);
                if (out == null) return "error";
                out.flush();
                out.close();
                Uri item = outUris.remove(id);
                if (item != null) {
                    ContentValues cv = new ContentValues();
                    cv.put(MediaStore.Downloads.IS_PENDING, 0);
                    getContentResolver().update(item, cv, null, null);
                }
                return "ok";
            } catch (Exception e) {
                return "error";
            }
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
            final String state = (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) ? "granted" : "denied";
            runOnUiThread(new Runnable() {
                public void run() {
                    if (web != null) {
                        web.evaluateJavascript("window.__notifyPerm&&window.__notifyPerm('" + state + "')", null);
                    }
                }
            });
            return;
        }
        if (code == REQ_LOCATION) {
            boolean granted = false;
            for (int r : results) {
                if (r == PackageManager.PERMISSION_GRANTED) {
                    granted = true;
                    break;
                }
            }
            if (geoCallback != null) {
                geoCallback.invoke(geoOrigin, granted, false);
                geoCallback = null;
                geoOrigin = null;
            }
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

    /* التبويب المطلوب فتح التطبيق عليه (من ويدجت المذاكرة) */
    private String tabFrom(Intent i) {
        try {
            if (i == null) return null;
            String t = i.getStringExtra("tab");
            if (t == null) return null;
            t = t.trim();
            return t.matches("[a-z]{2,10}") ? t : null;
        } catch (Exception e) {
            return null;
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        try {
            setIntent(intent);
            final String t = tabFrom(intent);
            if (t != null && web != null) {
                web.evaluateJavascript("try{go('" + t + "')}catch(e){}", null);
            }
        } catch (Exception ignored) {
        }
    }
}
