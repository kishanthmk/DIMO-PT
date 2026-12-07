package lk.dimo.showroom;

import android.annotation.TargetApi;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.Environment;
import android.provider.MediaStore;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * DIMO Showroom – hybrid Android app.
 *  - BUILT-IN MODE (no server address set): the full catalogue, prices, product knowledge (4 languages) and PDF guides
 *    ship inside the APK (assets/www.zip) and are served locally at https://showroom.local – works with no internet.
 *  - SERVER MODE (address entered in Settings → Connect to DIMO server): the app opens the DIMO server, with sign-in,
 *    live synchronisation, approvals and admin. No database keys or admin passwords are stored in the APK.
 */
public class MainActivity extends Activity {
    private static final int REQ_FILE = 1;
    private static final String SETUP = "file:///android_asset/setup.html";
    private static final String LOCAL_HOST = "showroom.local";
    private static final String LOCAL_URL = "https://" + LOCAL_HOST + "/index.html";
    private WebView web;
    private ValueCallback<Uri[]> chooser;
    private SharedPreferences prefs;
    private FrameLayout root;
    private View lockView;
    private ZipFile bundle;
    private volatile String currentUrl = "";
    private boolean locked = false, prompting = false;

    /* ---------------- addresses ---------------- */
    private String server() {
        String s = prefs.getString("server", "");
        if (s.isEmpty() && !prefs.getBoolean("forceLocal", false)) s = BuildConfig.SERVER_URL;
        return s == null ? "" : s;
    }
    private String hostOf(String url) { try { return Uri.parse(url).getHost(); } catch (Exception e) { return null; } }
    private boolean isLocal(String url) { return LOCAL_HOST.equalsIgnoreCase(hostOf(url)); }
    private boolean onServer(String url) { String h = hostOf(server()); return h != null && h.equalsIgnoreCase(hostOf(url)); }
    private boolean onAppPage() { return currentUrl.startsWith("file:///android_asset/") || onServer(currentUrl) || isLocal(currentUrl); }
    private void openExternal(Uri u) { try { startActivity(new Intent(Intent.ACTION_VIEW, u)); } catch (Exception ignored) { } }

    private void loadStart(boolean err) {
        String s = server();
        if (err) web.loadUrl(SETUP + "?u=" + Uri.encode(s) + "&err=1");
        else if (s.isEmpty()) web.loadUrl(bundle != null ? LOCAL_URL : SETUP);
        else web.loadUrl(s);
    }

    /* ---------------- built-in catalogue (assets/www.zip) ---------------- */
    private void openBundle() {
        try {
            File f = new File(getFilesDir(), "www.zip");
            if (!f.exists() || prefs.getInt("bundleVersion", -1) != BuildConfig.VERSION_CODE) {
                try (InputStream in = getAssets().open("www.zip"); OutputStream out = new FileOutputStream(f)) {
                    byte[] b = new byte[65536]; int n; while ((n = in.read(b)) > 0) out.write(b, 0, n);
                }
                prefs.edit().putInt("bundleVersion", BuildConfig.VERSION_CODE).apply();
            }
            bundle = new ZipFile(f);
        } catch (Exception e) { bundle = null; }
    }
    private static final Map<String, String> MIME = new HashMap<>();
    static {
        MIME.put("html", "text/html"); MIME.put("js", "application/javascript"); MIME.put("css", "text/css"); MIME.put("json", "application/json");
        MIME.put("png", "image/png"); MIME.put("jpg", "image/jpeg"); MIME.put("jpeg", "image/jpeg"); MIME.put("webp", "image/webp"); MIME.put("gif", "image/gif");
        MIME.put("svg", "image/svg+xml"); MIME.put("ttf", "font/ttf"); MIME.put("pdf", "application/pdf"); MIME.put("txt", "text/plain"); MIME.put("webmanifest", "application/manifest+json");
    }
    private WebResourceResponse serveLocal(Uri u) {
        String p = u.getPath() == null ? "" : u.getPath();
        while (p.startsWith("/")) p = p.substring(1);
        if (p.isEmpty()) p = "index.html";
        try {
            ZipEntry e = bundle == null ? null : bundle.getEntry(p);
            if (e == null) return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<String, String>(), new java.io.ByteArrayInputStream(new byte[0]));
            String ext = p.contains(".") ? p.substring(p.lastIndexOf('.') + 1).toLowerCase() : "";
            String mime = MIME.containsKey(ext) ? MIME.get(ext) : "application/octet-stream";
            boolean text = mime.startsWith("text/") || mime.contains("javascript") || mime.contains("json") || mime.contains("svg");
            return new WebResourceResponse(mime, text ? "utf-8" : null, bundle.getInputStream(e));
        } catch (Exception x) { return null; }
    }

    /* ---------------- JavaScript bridge (window.DimoNative) ---------------- */
    public class Bridge {
        @JavascriptInterface public String versionName() { return BuildConfig.VERSION_NAME; }
        @JavascriptInterface public int versionCode() { return BuildConfig.VERSION_CODE; }
        @JavascriptInterface public String serverUrl() { return server(); }
        @JavascriptInterface public boolean biometricAvailable() { return canAuth(); }
        @JavascriptInterface public boolean lockEnabled() { return prefs.getBoolean("lock", false); }
        @JavascriptInterface public boolean hasBuiltIn() { return bundle != null; }

        @JavascriptInterface public String setServer(String url) {
            if (!currentUrl.startsWith("file:///android_asset/")) return "Not allowed.";
            String u = url == null ? "" : url.trim();
            if (u.isEmpty()) return "Enter the server address.";
            if (!u.contains("://")) u = "https://" + u;
            u = u.replaceAll("/+$", "");
            if (!u.startsWith("https://") || hostOf(u) == null) return "The address must start with https:// and be a valid web address.";
            final String fin = u;
            prefs.edit().putString("server", fin).putBoolean("forceLocal", false).apply();
            runOnUiThread(() -> web.loadUrl(fin));
            return "";
        }
        @JavascriptInterface public void useLocal() {
            if (!onAppPage()) return;
            prefs.edit().remove("server").putBoolean("forceLocal", true).apply();
            runOnUiThread(() -> { web.clearHistory(); web.loadUrl(bundle != null ? LOCAL_URL : SETUP); });
        }
        @JavascriptInterface public void changeServer() {
            if (!onAppPage()) return;
            runOnUiThread(() -> web.loadUrl(SETUP + "?u=" + Uri.encode(server()) + (bundle != null ? "&local=1" : "")));
        }
        @JavascriptInterface public void retry() { runOnUiThread(() -> loadStart(false)); }

        /** Saves a PDF guide from the built-in catalogue to the phone's Downloads folder. */
        @JavascriptInterface public String savePdf(String path, String name) {
            if (!isLocal(currentUrl) || bundle == null) return "Not available.";
            String safe = name == null ? "DIMO_Product_Guide.pdf" : name.replaceAll("[^A-Za-z0-9._-]", "_");
            try {
                ZipEntry e = bundle.getEntry(path.replaceAll("^/+", ""));
                if (e == null) return "This guide is not included in the app.";
                try (InputStream in = bundle.getInputStream(e)) {
                    if (Build.VERSION.SDK_INT >= 29) return saveQ(in, safe);
                    File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                    File out = new File(dir, safe);
                    try (OutputStream o = new FileOutputStream(out)) { copy(in, o); }
                    return "Saved: " + out.getAbsolutePath();
                }
            } catch (Exception x) { return "Could not save the PDF: " + x.getMessage(); }
        }

        @JavascriptInterface public void setLock(final boolean on) {
            if (!(onServer(currentUrl) || isLocal(currentUrl))) return;
            runOnUiThread(() -> {
                if (!canAuth()) { notifyLock(prefs.getBoolean("lock", false)); return; }
                authenticate(on ? "Turn on app lock" : "Turn off app lock", () -> {
                    prefs.edit().putBoolean("lock", on).apply();
                    notifyLock(on);
                }, () -> notifyLock(prefs.getBoolean("lock", false)));
            });
        }
    }

    private static void copy(InputStream in, OutputStream out) throws java.io.IOException { byte[] b = new byte[65536]; int n; while ((n = in.read(b)) > 0) out.write(b, 0, n); }

    @TargetApi(29)
    private String saveQ(InputStream in, String name) throws java.io.IOException {
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        v.put(MediaStore.MediaColumns.MIME_TYPE, "application/pdf");
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/DIMO Showroom");
        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
        if (uri == null) return "Could not save the PDF.";
        try (OutputStream o = getContentResolver().openOutputStream(uri)) { copy(in, o); }
        return "Saved to Downloads › DIMO Showroom: " + name;
    }

    private void notifyLock(boolean on) { web.evaluateJavascript("window.dimoLockChanged&&window.dimoLockChanged(" + on + ")", null); }

    /* ---------------- biometric / screen-lock ---------------- */
    @TargetApi(29)
    private boolean canAuth() {
        if (Build.VERSION.SDK_INT < 29) return false;
        try {
            BiometricManager bm = (BiometricManager) getSystemService(Context.BIOMETRIC_SERVICE);
            if (bm == null) return false;
            if (Build.VERSION.SDK_INT >= 30)
                return bm.canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL) == BiometricManager.BIOMETRIC_SUCCESS;
            return bm.canAuthenticate() == BiometricManager.BIOMETRIC_SUCCESS;
        } catch (Exception e) { return false; }
    }

    @TargetApi(29)
    @SuppressWarnings("deprecation")
    private void authenticate(String title, final Runnable ok, final Runnable fail) {
        if (prompting) return;
        try {
            BiometricPrompt.Builder b = new BiometricPrompt.Builder(this).setTitle(title).setSubtitle("DIMO Showroom");
            if (Build.VERSION.SDK_INT >= 30)
                b.setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK | BiometricManager.Authenticators.DEVICE_CREDENTIAL);
            else b.setDeviceCredentialAllowed(true);
            prompting = true;
            b.build().authenticate(new CancellationSignal(), getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) { prompting = false; ok.run(); }
                @Override public void onAuthenticationError(int code, CharSequence msg) { prompting = false; fail.run(); }
            });
        } catch (Exception e) { prompting = false; fail.run(); }
    }

    private void buildLockView() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER);
        l.setBackgroundColor(Color.parseColor("#111111"));
        l.setClickable(true);
        TextView t = new TextView(this);
        t.setText("DIMO Showroom is locked");
        t.setTextColor(Color.parseColor("#FFD500"));
        t.setTextSize(22);
        t.setPadding(0, 0, 0, 40);
        Button b = new Button(this);
        b.setText("Unlock");
        b.setOnClickListener(v -> promptUnlock());
        l.addView(t);
        l.addView(b);
        lockView = l;
        root.addView(lockView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
    }
    private void showLock() { lockView.setVisibility(View.VISIBLE); locked = true; promptUnlock(); }
    private void promptUnlock() {
        if (!canAuth()) { unlock(); return; }   // lock was on, but the phone no longer has a screen lock: do not trap the user
        authenticate("Unlock DIMO Showroom", this::unlock, () -> { });
    }
    private void unlock() { locked = false; lockView.setVisibility(View.GONE); }

    /* ---------------- lifecycle ---------------- */
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("dimo", MODE_PRIVATE);
        openBundle();
        root = new FrameLayout(this);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        buildLockView();
        lockView.setVisibility(View.GONE);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage + IndexedDB (favourites, quotation, offline cache)
        s.setDatabaseEnabled(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setUserAgentString(s.getUserAgentString() + " DIMOShowroomApp/" + BuildConfig.VERSION_CODE);
        web.addJavascriptInterface(new Bridge(), "DimoNative");
        web.setDownloadListener((url, ua, cd, mime, len) -> { if (!isLocal(url)) openExternal(Uri.parse(url)); });
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageStarted(WebView v, String url, Bitmap icon) { currentUrl = url == null ? "" : url; }

            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                if (isLocal(r.getUrl().toString())) return serveLocal(r.getUrl());
                return null;
            }

            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (u.toString().startsWith("file:///android_asset/") || isLocal(u.toString())) return false;
                if (onServer(u.toString())) {
                    String p = u.getPath() == null ? "" : u.getPath();
                    if (p.endsWith(".apk")) { openExternal(u); return true; }   // app update download
                    return false;
                }
                openExternal(u); return true;                                   // tel:, mailto:, wa.me, dimolanka.com …
            }

            @Override public void onReceivedError(WebView v, WebResourceRequest r, WebResourceError e) {
                String u = r.getUrl().toString();
                if (r.isForMainFrame() && !u.startsWith("file:") && !isLocal(u)) loadStart(true);
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onShowFileChooser(WebView w, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (chooser != null) chooser.onReceiveValue(null);
                chooser = cb;
                try { startActivityForResult(p.createIntent(), REQ_FILE); } catch (Exception e) { chooser = null; return false; }
                return true;
            }
        });
        if (b != null) web.restoreState(b); else loadStart(false);
        if (prefs.getBoolean("lock", false) && canAuth()) showLock();
    }

    @Override protected void onStop() {
        super.onStop();
        if (prefs.getBoolean("lock", false) && canAuth() && !prompting) { lockView.setVisibility(View.VISIBLE); locked = true; }
    }
    @Override protected void onResume() { super.onResume(); if (locked && !prompting) promptUnlock(); }
    @Override protected void onSaveInstanceState(Bundle o) { super.onSaveInstanceState(o); web.saveState(o); }
    @Override public void onBackPressed() { if (web.canGoBack()) web.goBack(); else super.onBackPressed(); }
    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req == REQ_FILE && chooser != null) { chooser.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(res, data)); chooser = null; }
        else super.onActivityResult(req, res, data);
    }
}
