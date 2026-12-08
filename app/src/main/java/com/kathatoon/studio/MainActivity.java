package com.kathatoon.studio;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Base64;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.FileProvider;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * KathaToon Studio: hosts the animation studio page in a WebView and gives it
 * native powers the browser lacks: Android text-to-speech rendered to audio
 * (so voices end up inside exported videos), microphone access, file picking,
 * and saving / sharing videos to the phone's gallery.
 */
public class MainActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START_URL = "https://" + HOST + "/index.html";
    private static final int REQ_FILE = 11;
    private static final int REQ_MIC = 12;
    private static final String REPO = "prasanthrama007-sys/kathatoon-android";

    private SharedPreferences prefs;
    private volatile boolean pendingInstall = false;
    private volatile File updateFile;

    private WebView web;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private final Object ttsLock = new Object();
    private final Map<String, File> synthFiles = new HashMap<>();

    private ValueCallback<Uri[]> fileCallback;
    private PermissionRequest pendingPermission;

    private OutputStream outStream;
    private File outFile;
    private String outName;
    private String outMime;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        prefs = getSharedPreferences("kathatoon", MODE_PRIVATE);
        web = new WebView(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(0xFFE5412D);
        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);
        // Full screen: bars are hidden, so only the keyboard and a camera cutout push the page in.
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.ime() | WindowInsets.Type.displayCutout());
                v.setPadding(i.left, i.top, i.right, i.bottom);
                return WindowInsets.CONSUMED;
            }
            return insets;
        });
        goFullScreen();
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "AndroidBridge");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (!HOST.equals(u.getHost())) return null;
                String path = u.getPath();
                if (path == null || path.equals("/") || path.isEmpty()) path = "/index.html";
                try {
                    InputStream in = getAssets().open(path.substring(1));
                    return new WebResourceResponse(mimeOf(path), "utf-8", in);
                } catch (IOException e) {
                    return new WebResourceResponse("text/plain", "utf-8", 404, "Not found",
                            new HashMap<String, String>(), new ByteArrayInputStream(new byte[0]));
                }
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                Uri u = request.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (Exception ignored) {
                }
                return true;
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(() -> {
                    boolean wantsMic = false;
                    for (String r : request.getResources()) {
                        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(r)) wantsMic = true;
                    }
                    if (!wantsMic) {
                        request.deny();
                        return;
                    }
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                        request.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
                    } else {
                        pendingPermission = request;
                        requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                    }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent pick;
                try {
                    pick = params.createIntent();
                } catch (Exception e) {
                    pick = new Intent(Intent.ACTION_GET_CONTENT);
                    pick.setType("*/*");
                }
                pick.addCategory(Intent.CATEGORY_OPENABLE);
                Intent chooser = Intent.createChooser(pick, "Choose a file");
                String[] accept = params.getAcceptTypes();
                boolean audio = accept != null && accept.length > 0 && accept[0] != null && accept[0].startsWith("audio");
                if (audio) {
                    Intent rec = new Intent(MediaStore.Audio.Media.RECORD_SOUND_ACTION);
                    chooser.putExtra(Intent.EXTRA_INITIAL_INTENTS, new Intent[]{rec});
                }
                try {
                    startActivityForResult(chooser, REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });

        tts = new TextToSpeech(this, status -> {
            ttsReady = status == TextToSpeech.SUCCESS;
            if (ttsReady) {
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String id) {
                    }

                    @Override
                    public void onDone(String id) {
                        finished(id, true);
                    }

                    @Override
                    @SuppressWarnings("deprecation")
                    public void onError(String id) {
                        finished(id, false);
                    }

                    @Override
                    public void onError(String id, int code) {
                        finished(id, false);
                    }

                    @Override
                    public void onStop(String id, boolean interrupted) {
                        finished(id, false);
                    }
                });
            }
            js("window.__ttsReady&&window.__ttsReady()");
        });

        web.loadUrl(START_URL);
    }

    private void finished(String id, boolean ok) {
        File f;
        synchronized (synthFiles) {
            f = synthFiles.remove(id);
        }
        if (f == null) return;
        String b64 = null;
        if (ok) {
            try {
                b64 = Base64.encodeToString(readAll(f), Base64.NO_WRAP);
            } catch (IOException ignored) {
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
        String arg = b64 == null ? "null" : "'" + b64 + "'";
        js("window.__ttsAudio&&window.__ttsAudio(" + JSONObject.quote(id) + "," + arg + ")");
    }

    private void js(final String code) {
        if (web == null) return;
        web.post(() -> web.evaluateJavascript(code, null));
    }

    private class Bridge {
        @JavascriptInterface
        public boolean ttsReady() {
            return ttsReady;
        }

        @JavascriptInterface
        public String voices() {
            JSONArray a = new JSONArray();
            if (!ttsReady) return "[]";
            try {
                Set<Voice> vs = tts.getVoices();
                if (vs != null) {
                    for (Voice v : vs) {
                        JSONObject o = new JSONObject();
                        o.put("name", v.getName());
                        o.put("lang", v.getLocale().toLanguageTag());
                        o.put("net", v.isNetworkConnectionRequired());
                        a.put(o);
                    }
                }
            } catch (Exception ignored) {
            }
            return a.toString();
        }

        @JavascriptInterface
        public boolean hasLang(String tag) {
            if (!ttsReady) return false;
            try {
                return tts.isLanguageAvailable(Locale.forLanguageTag(tag)) >= TextToSpeech.LANG_AVAILABLE;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean synth(String id, String text, String lang, float pitch, float rate, String voice) {
            if (!ttsReady || text == null || text.trim().isEmpty()) return false;
            try {
                synchronized (ttsLock) {
                    prepare(lang, pitch, rate, voice);
                    File f = new File(getCacheDir(), "tts_" + id.replaceAll("[^A-Za-z0-9_]", "") + ".wav");
                    synchronized (synthFiles) {
                        synthFiles.put(id, f);
                    }
                    int r = tts.synthesizeToFile(text, new Bundle(), f, id);
                    if (r != TextToSpeech.SUCCESS) {
                        synchronized (synthFiles) {
                            synthFiles.remove(id);
                        }
                        return false;
                    }
                }
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public void stop() {
            if (ttsReady) tts.stop();
        }

        @JavascriptInterface
        public String appInfo() {
            JSONObject o = new JSONObject();
            try {
                o.put("code", versionCode());
                o.put("name", versionName());
                o.put("hasToken", !prefs.getString("gh_token", "").isEmpty());
                o.put("repo", REPO);
                o.put("updater", BuildConfig.UPDATER);
                o.put("store", BuildConfig.FLAVOR);
            } catch (Exception ignored) {
            }
            return o.toString();
        }

        @JavascriptInterface
        public void setToken(String t) {
            String v = t == null ? "" : t.trim();
            if (v.isEmpty()) prefs.edit().remove("gh_token").apply();
            else prefs.edit().putString("gh_token", v).apply();
        }

        @JavascriptInterface
        public void checkUpdate() {
            if (!BuildConfig.UPDATER) return;
            new Thread(MainActivity.this::doCheck).start();
        }

        @JavascriptInterface
        public void downloadUpdate(final String assetUrl) {
            if (!BuildConfig.UPDATER) return;
            new Thread(() -> doDownload(assetUrl)).start();
        }

        @JavascriptInterface
        public void installUpdate() {
            runOnUiThread(MainActivity.this::install);
        }

        @JavascriptInterface
        public boolean fileBegin(String name, String mime) {
            try {
                closeOut();
                outName = name;
                outMime = mime;
                outFile = new File(getCacheDir(), "out_" + name.replaceAll("[\\\\/:*?\"<>|]", "_"));
                outStream = new BufferedOutputStream(new FileOutputStream(outFile));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public boolean fileChunk(String b64) {
            try {
                outStream.write(Base64.decode(b64, Base64.DEFAULT));
                return true;
            } catch (Exception e) {
                return false;
            }
        }

        @JavascriptInterface
        public String fileEnd(String action) {
            try {
                outStream.close();
                outStream = null;
            } catch (Exception e) {
                return "error";
            }
            final File f = outFile;
            final String mime = outMime;
            if ("share".equals(action)) {
                runOnUiThread(() -> share(f, mime));
                return "shared";
            }
            return saveToStorage(f, outName, mime, "");
        }

        @JavascriptInterface
        public String fileEndIn(String folder) {
            try {
                outStream.close();
                outStream = null;
            } catch (Exception e) {
                return "error";
            }
            String sub = folder == null ? "" : folder.replaceAll("[^A-Za-z0-9 _-]", "");
            return saveToStorage(outFile, outName, outMime, sub);
        }

        @JavascriptInterface
        public void pruneBackups(int keep) {
            if (Build.VERSION.SDK_INT < 29) return;
            try {
                Uri coll = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                String rel = Environment.DIRECTORY_DOWNLOADS + "/KathaToon/Backups/";
                try (android.database.Cursor c = getContentResolver().query(coll,
                        new String[]{MediaStore.MediaColumns._ID},
                        MediaStore.MediaColumns.RELATIVE_PATH + "=? AND " + MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?",
                        new String[]{rel, "KathaToon-backup-%"},
                        MediaStore.MediaColumns.DATE_ADDED + " DESC")) {
                    int i = 0;
                    if (c != null) {
                        while (c.moveToNext()) {
                            if (i++ >= keep) {
                                getContentResolver().delete(android.content.ContentUris.withAppendedId(coll, c.getLong(0)), null, null);
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    /* ---------- app updates from GitHub releases ---------- */
    private long versionCode() {
        try {
            PackageInfo pi = getPackageManager().getPackageInfo(getPackageName(), 0);
            return Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    private HttpURLConnection openUrl(String url, String accept, boolean auth) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(30000);
        c.setRequestProperty("Accept", accept);
        c.setRequestProperty("User-Agent", "KathaToon-App");
        c.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
        String tok = prefs.getString("gh_token", "");
        if (auth && !tok.isEmpty()) c.setRequestProperty("Authorization", "Bearer " + tok);
        return c;
    }

    private void doCheck() {
        JSONObject r = new JSONObject();
        try {
            r.put("current", versionCode());
            HttpURLConnection c = openUrl("https://api.github.com/repos/" + REPO + "/releases/latest",
                    "application/vnd.github+json", true);
            int code = c.getResponseCode();
            r.put("status", code);
            if (code == 200) {
                JSONObject j = new JSONObject(new String(readStream(c.getInputStream()), "UTF-8"));
                String tag = j.optString("tag_name");
                r.put("tag", tag);
                r.put("notes", j.optString("body"));
                Matcher m = Pattern.compile("(\\d+)$").matcher(tag);
                r.put("latest", m.find() ? Long.parseLong(m.group(1)) : 0);
                JSONArray as = j.optJSONArray("assets");
                if (as != null) {
                    for (int i = 0; i < as.length(); i++) {
                        JSONObject a = as.getJSONObject(i);
                        if (a.optString("name").endsWith(".apk")) {
                            r.put("asset", a.optString("url"));
                            r.put("size", a.optLong("size"));
                            break;
                        }
                    }
                }
                r.put("ok", true);
            } else {
                r.put("ok", false);
            }
            c.disconnect();
        } catch (Exception e) {
            try {
                r.put("ok", false);
                r.put("error", String.valueOf(e.getMessage()));
            } catch (Exception ignored) {
            }
        }
        js("window.__updateInfo&&window.__updateInfo(" + r + ")");
    }

    private void doDownload(String apiUrl) {
        try {
            HttpURLConnection c = openUrl(apiUrl, "application/octet-stream", true);
            c.setInstanceFollowRedirects(false);
            int code = c.getResponseCode();
            int hops = 0;
            while ((code == 301 || code == 302 || code == 303 || code == 307 || code == 308) && hops++ < 6) {
                String loc = c.getHeaderField("Location");
                c.disconnect();
                c = openUrl(loc, "application/octet-stream", false);
                c.setInstanceFollowRedirects(false);
                code = c.getResponseCode();
            }
            if (code != 200) {
                js("window.__updateFail&&window.__updateFail('GitHub answered " + code + "')");
                return;
            }
            long total = c.getContentLengthLong();
            File dir = new File(getCacheDir(), "updates");
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File f = new File(dir, "KathaToon-update.apk");
            try (InputStream in = c.getInputStream(); OutputStream os = new FileOutputStream(f)) {
                byte[] buf = new byte[65536];
                long done = 0;
                int n, last = -1;
                while ((n = in.read(buf)) > 0) {
                    os.write(buf, 0, n);
                    done += n;
                    if (total > 0) {
                        int pct = (int) (done * 100 / total);
                        if (pct != last) {
                            last = pct;
                            js("window.__updateProgress&&window.__updateProgress(" + pct + ")");
                        }
                    }
                }
            }
            c.disconnect();
            updateFile = f;
            js("window.__updateProgress&&window.__updateProgress(100)");
            runOnUiThread(this::install);
        } catch (Exception e) {
            js("window.__updateFail&&window.__updateFail(" + JSONObject.quote(String.valueOf(e.getMessage())) + ")");
        }
    }

    private void install() {
        if (!BuildConfig.UPDATER) return;
        File f = updateFile;
        if (f == null || !f.exists()) return;
        if (!getPackageManager().canRequestPackageInstalls()) {
            pendingInstall = true;
            js("window.__updateNeedsPermission&&window.__updateNeedsPermission()");
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {
            }
            return;
        }
        pendingInstall = false;
        try {
            Uri u = FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(u, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            js("window.__updateFail&&window.__updateFail('the installer could not open')");
        }
    }

    private static byte[] readStream(InputStream in) throws IOException {
        try (InputStream i = in; ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            copy(i, bo);
            return bo.toByteArray();
        }
    }

    private void prepare(String lang, float pitch, float rate, String voice) {
        Locale loc = Locale.forLanguageTag(lang == null ? "en-IN" : lang);
        tts.setLanguage(loc);
        if (voice != null && !voice.isEmpty()) {
            Set<Voice> vs = tts.getVoices();
            if (vs != null) {
                for (Voice v : vs) {
                    if (v.getName().equals(voice)) {
                        tts.setVoice(v);
                        break;
                    }
                }
            }
        }
        tts.setPitch(Math.max(0.1f, pitch));
        tts.setSpeechRate(Math.max(0.1f, rate));
    }

    private void closeOut() {
        if (outStream != null) {
            try {
                outStream.close();
            } catch (IOException ignored) {
            }
            outStream = null;
        }
    }

    private String saveToStorage(File f, String name, String mime, String sub) {
        try {
            boolean video = mime != null && mime.startsWith("video");
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                cv.put(MediaStore.MediaColumns.RELATIVE_PATH,
                        (video ? Environment.DIRECTORY_MOVIES : Environment.DIRECTORY_DOWNLOADS) + "/KathaToon"
                                + (sub == null || sub.isEmpty() ? "" : "/" + sub));
                Uri collection = video
                        ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                        : MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
                Uri u = getContentResolver().insert(collection, cv);
                if (u == null) return "error";
                try (OutputStream os = getContentResolver().openOutputStream(u);
                     InputStream in = new FileInputStream(f)) {
                    if (os == null) return "error";
                    copy(in, os);
                }
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                return video ? "Movies/KathaToon (Gallery)" : "Download/KathaToon" + (sub == null || sub.isEmpty() ? "" : "/" + sub);
            } else {
                File dir = new File(getExternalFilesDir(null), "KathaToon" + (sub == null || sub.isEmpty() ? "" : "/" + sub));
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File dst = new File(dir, name);
                try (InputStream in = new FileInputStream(f); OutputStream os = new FileOutputStream(dst)) {
                    copy(in, os);
                }
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                if (sub == null || sub.isEmpty()) runOnUiThread(() -> share(dst, mime));
                return dst.getAbsolutePath();
            }
        } catch (Exception e) {
            return "error";
        }
    }

    private void share(File f, String mime) {
        try {
            Uri u = FileProvider.getUriForFile(this, getPackageName() + ".files", f);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType(mime);
            i.putExtra(Intent.EXTRA_STREAM, u);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(i, "Share"));
        } catch (Exception ignored) {
        }
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f); ByteArrayOutputStream bo = new ByteArrayOutputStream()) {
            copy(in, bo);
            return bo.toByteArray();
        }
    }

    private static String mimeOf(String p) {
        String l = p.toLowerCase(Locale.ROOT);
        if (l.endsWith(".html")) return "text/html";
        if (l.endsWith(".js")) return "application/javascript";
        if (l.endsWith(".css")) return "text/css";
        if (l.endsWith(".json")) return "application/json";
        if (l.endsWith(".png")) return "image/png";
        if (l.endsWith(".svg")) return "image/svg+xml";
        if (l.endsWith(".woff2")) return "font/woff2";
        if (l.endsWith(".txt")) return "text/plain";
        return "application/octet-stream";
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_FILE && fileCallback != null) {
            Uri[] result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
            fileCallback.onReceiveValue(result);
            fileCallback = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        if (requestCode == REQ_MIC && pendingPermission != null) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                pendingPermission.grant(new String[]{PermissionRequest.RESOURCE_AUDIO_CAPTURE});
            } else {
                pendingPermission.deny();
            }
            pendingPermission = null;
        }
    }

    private void handleBack() {
        web.evaluateJavascript("window.__back?String(window.__back()):'false'", v -> {
            if (v == null || !v.contains("true")) finish();
        });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        handleBack();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (web != null) web.onPause();
    }

    // Full screen: hide the status bar and navigation bar. A swipe from the edge shows them for a moment.
    private boolean cutoutSet = false;
    private void goFullScreen() {
        if (!cutoutSet) {
            cutoutSet = true;
            WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        }
        if (Build.VERSION.SDK_INT >= 28 && getWindow().getAttributes().layoutInDisplayCutoutMode == WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode = Build.VERSION.SDK_INT >= 30
                    ? WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    : WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        WindowInsetsControllerCompat c = WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
        c.hide(WindowInsetsCompat.Type.systemBars());
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) goFullScreen();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) web.onResume();
        if (pendingInstall && getPackageManager().canRequestPackageInstalls()) install();
    }

    @Override
    protected void onDestroy() {
        if (tts != null) tts.shutdown();
        if (web != null) web.destroy();
        super.onDestroy();
    }
}
