package com.shiran.closet;

import android.app.Activity;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The whole app is one web page (assets/index.html) inside a WebView.
 * This class only gives the page what a web page can't do alone:
 *  - the camera and the gallery (for the file inputs),
 *  - internet calls to Claude (Anthropic API) and to the weather service, without browser limits,
 *  - a small settings store (the API key), kept only on this phone.
 * The closet itself (photos + tags + looks) lives in the page's IndexedDB, inside the app's private data.
 */
public class MainActivity extends Activity {
    private static final int PICK = 7;
    private static final String BASE = "https://closet.local/";
    /** The page is updated from here without a new APK (the repo is public). */
    private static final String UPDATE_URL = "https://raw.githubusercontent.com/shirandavidovich-oss/Closet/main/app/src/main/assets/index.html";
    private long lastCheck = 0;

    private WebView web;
    private ValueCallback<Uri[]> pending;
    private Uri cameraUri;
    private SharedPreferences prefs;
    private final ExecutorService pool = Executors.newFixedThreadPool(3);

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("closet", MODE_PRIVATE);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "Native");

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (pending != null) pending.onReceiveValue(null);
                pending = cb;
                if (p.isCaptureEnabled()) openCamera(); else openGallery();
                return true;
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (u.toString().startsWith(BASE)) return false;
                try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { }
                return true;
            }
        });

        loadPage();
    }

    // ---------- updates: the newest page wins (bundled in the APK, or downloaded from GitHub) ----------
    private File cacheFile() { return new File(getFilesDir(), "index.html"); }

    private static int version(String html) {
        if (html == null || !html.contains("</html>")) return -1;
        Matcher m = Pattern.compile("name=\"closet-version\" content=\"(\\d+)\"").matcher(html);
        return m.find() ? Integer.parseInt(m.group(1)) : -1;
    }

    private String readCache() {
        try (InputStream in = new FileInputStream(cacheFile())) { return readAll(in); } catch (Exception e) { return null; }
    }

    private String bestPage() {
        String bundled = readAsset("index.html"), cached = readCache();
        return version(cached) > version(bundled) ? cached : bundled;
    }

    private void loadPage() {
        web.loadDataWithBaseURL(BASE, bestPage(), "text/html", "UTF-8", null);
    }

    private void checkForUpdate() {
        long now = System.currentTimeMillis();
        if (now - lastCheck < 20 * 60 * 1000) return;
        lastCheck = now;
        pool.execute(() -> {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(UPDATE_URL + "?t=" + now).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(30000);
                c.setUseCaches(false);
                if (c.getResponseCode() != 200) return;
                String html;
                try (InputStream in = c.getInputStream()) { html = readAll(in); }
                if (version(html) <= version(bestPage())) return;
                try (OutputStream o = new FileOutputStream(cacheFile())) { o.write(html.getBytes(StandardCharsets.UTF_8)); }
                runOnUiThread(() -> web.evaluateJavascript("window.onUpdate && onUpdate()", null));
            } catch (Exception ignored) { }
        });
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return readAll(in);
        } catch (Exception e) {
            return "<h1>" + e.getMessage() + "</h1>";
        }
    }

    private static String readAll(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        return out.toString("UTF-8");
    }

    private void openGallery() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT);
        i.setType("image/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(Intent.createChooser(i, "בחירת תמונות"), PICK);
        } catch (Exception e) {
            finishPick(null);
        }
    }

    private void openCamera() {
        try {
            ContentValues v = new ContentValues();
            v.put(MediaStore.Images.Media.DISPLAY_NAME, "closet_" + System.currentTimeMillis() + ".jpg");
            v.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
            v.put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Closet");
            cameraUri = getContentResolver().insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v);
            Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
            cam.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
            cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(cam, PICK);
        } catch (Exception e) {
            dropCameraFile();
            openGallery();
        }
    }

    private void dropCameraFile() {
        if (cameraUri != null) {
            try { getContentResolver().delete(cameraUri, null, null); } catch (Exception ignored) { }
            cameraUri = null;
        }
    }

    @Override
    protected void onActivityResult(int req, int code, Intent data) {
        super.onActivityResult(req, code, data);
        if (req != PICK) return;
        Uri[] res = null;
        if (code == RESULT_OK) {
            if (cameraUri != null) {
                res = new Uri[]{cameraUri};
                cameraUri = null;   // keep the photo (it also stays in the gallery, Pictures/Closet)
            } else if (data != null && data.getClipData() != null) {
                ClipData c = data.getClipData();
                res = new Uri[c.getItemCount()];
                for (int k = 0; k < res.length; k++) res[k] = c.getItemAt(k).getUri();
            } else if (data != null && data.getData() != null) {
                res = new Uri[]{data.getData()};
            }
        }
        dropCameraFile();
        finishPick(res);
    }

    private void finishPick(Uri[] res) {
        if (pending != null) pending.onReceiveValue(res);
        pending = null;
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.goBack ? goBack() : false", v -> {
            if (!"true".equals(v)) finish();
        });
    }

    @Override
    protected void onPause() { super.onPause(); web.onPause(); }

    @Override
    protected void onResume() { super.onResume(); web.onResume(); checkForUpdate(); }

    /** What the page can call as window.Native */
    private class Bridge {
        /** Load the newest page (after an update was downloaded). The closet data stays: same origin. */
        @JavascriptInterface
        public void reload() { runOnUiThread(MainActivity.this::loadPage); }

        @JavascriptInterface
        public String getPref(String k) { return prefs.getString(k, ""); }

        @JavascriptInterface
        public void setPref(String k, String v) { prefs.edit().putString(k, v).apply(); }

        /** An internet call; the answer comes back as window.__native(id, status, text). */
        @JavascriptInterface
        public void request(String id, String method, String url, String headers, String body) {
            pool.execute(() -> {
                int status = 0;
                String text;
                try {
                    URL u = new URL(url);
                    String host = u.getHost();
                    if (!"https".equals(u.getProtocol()) || !(host.equals("api.anthropic.com") || host.endsWith("open-meteo.com")))
                        throw new Exception("blocked host");
                    HttpURLConnection c = (HttpURLConnection) u.openConnection();
                    c.setRequestMethod(method);
                    c.setConnectTimeout(20000);
                    c.setReadTimeout(180000);
                    JSONObject h = new JSONObject(headers == null || headers.isEmpty() ? "{}" : headers);
                    Iterator<String> it = h.keys();
                    while (it.hasNext()) { String k = it.next(); c.setRequestProperty(k, h.getString(k)); }
                    if (body != null && !body.isEmpty()) {
                        c.setDoOutput(true);
                        try (OutputStream o = c.getOutputStream()) { o.write(body.getBytes(StandardCharsets.UTF_8)); }
                    }
                    status = c.getResponseCode();
                    InputStream in = status >= 400 ? c.getErrorStream() : c.getInputStream();
                    text = in == null ? "" : readAll(in);
                } catch (Exception e) {
                    text = String.valueOf(e.getMessage());
                }
                final String js = "window.__native && window.__native(" + JSONObject.quote(id) + "," + status + "," + JSONObject.quote(text) + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
            });
        }
    }
}
