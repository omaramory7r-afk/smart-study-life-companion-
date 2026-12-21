package com.omaramory.rafiq;

import android.content.Context;
import android.os.Build;
import android.util.Log;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;

/**
 * الجسر بين الواجهة (JS) و llama.cpp اللي جوه التطبيق.
 * كل حاجة بتشتغل على الجهاز: تنزيل الموديل، التحقق من بصمته، تحميله، والتوليد.
 */
public class LlamaBridge {

    private static final String TAG = "LumenLLM";

    /** مكتبة llama.cpp بتيجي مع نسخ البيلد اللي فيها الموديل على الجهاز.
     *  لو مش موجودة، الكلاس بيفضل يتحمّل عادي والواجهة بتقول «مش متاح» بدل ما التطبيق يقع. */
    private static final boolean NATIVE_OK;
    static {
        boolean ok = false;
        try {
            System.loadLibrary("lumenllama");
            ok = true;
        } catch (Throwable t) {
            Log.w(TAG, "liblumenllama not packaged: " + t);
        }
        NATIVE_OK = ok;
    }

    private final Context ctx;
    private final WebView web;
    private volatile boolean generating = false;
    private volatile boolean downloading = false;

    public LlamaBridge(Context c, WebView w) {
        ctx = c.getApplicationContext();
        web = w;
        if (NATIVE_OK) {
            try {
                nativeBind(this);
            } catch (Throwable t) {
                Log.e(TAG, "bind failed: " + t);
            }
        }
    }

    private void js(String code) {
        try {
            web.post(() -> {
                try {
                    web.evaluateJavascript(code, null);
                } catch (Throwable ignored) {
                }
            });
        } catch (Throwable ignored) {
        }
    }

    private File dir() {
        File d = new File(ctx.getFilesDir(), "models");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    private File fileFor(String name) {
        String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
        return new File(dir(), safe);
    }

    /* ---------------- اللي الواجهة بتناديه ---------------- */

    @JavascriptInterface
    public String info() {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", NATIVE_OK);
            o.put("sdk", Build.VERSION.SDK_INT);
            o.put("abi", Build.SUPPORTED_ABIS.length > 0 ? Build.SUPPORTED_ABIS[0] : "");
            android.app.ActivityManager am =
                    (android.app.ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
            android.app.ActivityManager.MemoryInfo mi = new android.app.ActivityManager.MemoryInfo();
            if (am != null) {
                am.getMemoryInfo(mi);
                o.put("ramMb", mi.totalMem / (1024 * 1024));
                o.put("freeMb", mi.availMem / (1024 * 1024));
            }
            o.put("cores", Runtime.getRuntime().availableProcessors());
            o.put("loaded", NATIVE_OK && nativeLoaded());
            o.put("dir", dir().getAbsolutePath());
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false,\"err\":" + JSONObject.quote(String.valueOf(t)) + "}";
        }
    }

    @JavascriptInterface
    public String fileState(String name) {
        try {
            File f = fileFor(name);
            JSONObject o = new JSONObject();
            o.put("exists", f.exists());
            o.put("bytes", f.exists() ? f.length() : 0);
            o.put("path", f.getAbsolutePath());
            File part = new File(f.getAbsolutePath() + ".part");
            o.put("part", part.exists() ? part.length() : 0);
            return o.toString();
        } catch (Throwable t) {
            return "{\"exists\":false,\"bytes\":0,\"part\":0}";
        }
    }

    @JavascriptInterface
    public void delete(String name) {
        try {
            File f = fileFor(name);
            if (f.exists()) f.delete();
            File part = new File(f.getAbsolutePath() + ".part");
            if (part.exists()) part.delete();
            js("window.__llmProg && window.__llmProg(-1,0,0,'deleted')");
        } catch (Throwable ignored) {
        }
    }

    /** بينزّل الموديل على الجهاز مع استكمال لو النت قطع، وبعدها بيتأكد من SHA-256. */
    @JavascriptInterface
    public void download(final String url, final String name, final long bytes, final String sha) {
        if (downloading) return;
        downloading = true;
        new Thread(() -> {
            File f = fileFor(name);
            File part = new File(f.getAbsolutePath() + ".part");
            String err = null;
            try {
                long have = part.exists() ? part.length() : 0;
                if (have > bytes) {
                    part.delete();
                    have = 0;
                }
                HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(20000);
                c.setReadTimeout(30000);
                c.setInstanceFollowRedirects(true);
                if (have > 0) c.setRequestProperty("Range", "bytes=" + have + "-");
                c.connect();
                int code = c.getResponseCode();
                if (code != 200 && code != 206) throw new RuntimeException("HTTP " + code);
                if (code == 200) have = 0;
                InputStream in = c.getInputStream();
                FileOutputStream out = new FileOutputStream(part, have > 0);
                byte[] buf = new byte[262144];
                long done = have, last = 0;
                int r;
                while ((r = in.read(buf)) > 0) {
                    out.write(buf, 0, r);
                    done += r;
                    long now = System.currentTimeMillis();
                    if (now - last > 400) {
                        last = now;
                        js("window.__llmProg && window.__llmProg(" + done + "," + bytes + ",0,'')");
                    }
                }
                out.flush();
                out.close();
                in.close();
                if (bytes > 0 && part.length() != bytes) throw new RuntimeException("size_mismatch");
                String got = sha256(part);
                js("window.__llmProg && window.__llmProg(" + part.length() + "," + bytes + ",0,'')");
                if (sha != null && sha.length() > 20 && !got.equalsIgnoreCase(sha))
                    throw new RuntimeException("sha_mismatch");
                if (f.exists()) f.delete();
                if (!part.renameTo(f)) throw new RuntimeException("rename_failed");
                js("window.__llmProg && window.__llmProg(" + f.length() + "," + bytes + ",1,'')");
            } catch (Throwable t) {
                err = String.valueOf(t.getMessage());
                js("window.__llmProg && window.__llmProg(-1," + bytes + ",0," + JSONObject.quote(err) + ")");
            } finally {
                downloading = false;
            }
        }).start();
    }

    @JavascriptInterface
    public void load(final String name, final int threads, final int nctx) {
        if (!NATIVE_OK) { js("window.__llmLoaded && window.__llmLoaded(false,'no_native')"); return; }
        new Thread(() -> {
            boolean ok;
            String err = "";
            try {
                File f = fileFor(name);
                ok = f.exists() && nativeLoad(f.getAbsolutePath(), threads, nctx);
                if (!ok && err.isEmpty()) err = f.exists() ? "load_failed" : "no_file";
            } catch (Throwable t) {
                ok = false;
                err = String.valueOf(t);
            }
            final boolean fok = ok;
            final String ferr = err;
            js("window.__llmLoaded && window.__llmLoaded(" + (fok ? "true" : "false") + "," + JSONObject.quote(ferr) + ")");
        }).start();
    }

    @JavascriptInterface
    public void unload() {
        if (!NATIVE_OK) return;
        try {
            nativeUnload();
        } catch (Throwable ignored) {
        }
        js("window.__llmLoaded && window.__llmLoaded(false,'unloaded')");
    }

    @JavascriptInterface
    public boolean isLoaded() {
        if (!NATIVE_OK) return false;
        try {
            return nativeLoaded();
        } catch (Throwable t) {
            return false;
        }
    }

    @JavascriptInterface
    public void start(final String prompt, final int maxTokens, final int reqId) {
        if (!NATIVE_OK) { js("window.__llmDone && window.__llmDone(" + reqId + ",'',0,0,'no_native')"); return; }
        if (generating) {
            js("window.__llmDone && window.__llmDone(" + reqId + ",'',0,0,'busy')");
            return;
        }
        generating = true;
        new Thread(() -> {
            try {
                nativeGenerate(prompt, maxTokens, reqId);
            } catch (Throwable t) {
                js("window.__llmDone && window.__llmDone(" + reqId + ",'',0,0," + JSONObject.quote(String.valueOf(t)) + ")");
            } finally {
                generating = false;
            }
        }).start();
    }

    @JavascriptInterface
    public void cancel() {
        try {
            nativeCancel();
        } catch (Throwable ignored) {
        }
    }

    @JavascriptInterface
    public String sha256Of(String name) {
        try {
            return sha256(fileFor(name));
        } catch (Throwable t) {
            return "";
        }
    }

    /* ---------------- كولباك من الـ native ---------------- */

    public void onPiece(int id, String text, int tokens, double tps, String err) {
        js("window.__llmPiece && window.__llmPiece(" + id + "," + JSONObject.quote(text == null ? "" : text) + ")");
    }

    public void onDone(int id, String text, int tokens, double tps, String err) {
        js("window.__llmDone && window.__llmDone(" + id + "," + JSONObject.quote(text == null ? "" : text) + ","
                + tokens + "," + String.format(Locale.US, "%.2f", tps) + ","
                + (err == null ? "null" : JSONObject.quote(err)) + ")");
    }

    private static String sha256(File f) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        FileInputStream in = new FileInputStream(f);
        byte[] buf = new byte[262144];
        int r;
        while ((r = in.read(buf)) > 0) md.update(buf, 0, r);
        in.close();
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    /* ---------------- native ---------------- */
    private static native void nativeBind(Object o);
    private static native boolean nativeLoad(String path, int threads, int nctx);
    private static native void nativeUnload();
    private static native boolean nativeLoaded();
    private static native void nativeGenerate(String prompt, int maxTokens, int reqId);
    private static native void nativeCancel();
}
