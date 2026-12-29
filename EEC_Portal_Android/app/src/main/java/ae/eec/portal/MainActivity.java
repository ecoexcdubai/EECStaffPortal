package ae.eec.portal;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.print.PrintAttributes;
import android.print.PrintManager;
import android.provider.MediaStore;
import android.util.Base64;
import android.view.View;
import android.view.ViewGroup;
import android.webkit.GeolocationPermissions;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;
import android.view.WindowInsets;
import android.window.OnBackInvokedDispatcher;

import java.io.File;
import java.io.FileInputStream;
import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * EEC Portal – the staff portal (cash register, duty roster, attendance, staff requests, IT checklist)
 * in an Android app. The portal file is inside the app (assets/index.html) and talks to the same
 * Google Apps Script / Google Sheet as the browser version.
 */
public class MainActivity extends Activity {

    /** the portal is served from this secure address inside the app (no internet needed for the page itself) */
    private static final String HOST = "appassets.androidplatform.net";
    private static final String START = "https://" + HOST + "/assets/index.html";
    private static final int PICK_FILES = 41;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private WebView printView;            // kept while Android prints, otherwise it is garbage-collected
    private long lastBack = 0;
    private String pendingOpen = null;    // a tapped notification: the page to open once the portal is loaded
    private boolean pageReady = false;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#151B3D"));
        /* Android 15+ draws apps under the status / navigation bars: keep the portal inside the free area
           (and above the keyboard) by padding the frame around it; the bars show the navy frame colour. */
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(Color.parseColor("#151B3D"));
        frame.addView(web, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        frame.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                l = i.left; t = i.top; r = i.right; b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft(); t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight(); b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, b);
            return insets;
        });
        setContentView(frame, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        /* Android 13+ (and always from Android 16): the Back gesture comes through this callback */
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::handleBack);
        }

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);               // keeps the sign-in and settings (localStorage)
        s.setDatabaseEnabled(true);
        s.setTextZoom(100);                         // the phone's font size setting does not break the layout
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportMultipleWindows(false);
        s.setJavaScriptCanOpenWindowsAutomatically(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        s.setGeolocationEnabled(true);              // outside check-in / check-out can save where the staff is
        s.setUserAgentString(s.getUserAgentString() + " EECPortalApp/" + BuildConfigVersion.name(this));

        web.addJavascriptInterface(new Bridge(), "AndroidApp");
        web.setWebViewClient(new PortalClient());
        web.setWebChromeClient(new PortalChrome());

        Notify.channel(this);
        pendingOpen = getIntent() == null ? null : getIntent().getStringExtra("open");
        if (savedInstanceState != null) web.restoreState(savedInstanceState);
        else web.loadUrl(START);
        if (Notify.prefs(this).getString("token", "").length() > 0) Notify.schedule(this);   // keep the background check planned
    }

    /* a notification tapped while the app is already open */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String o = intent == null ? null : intent.getStringExtra("open");
        if (o != null) { pendingOpen = o; if (pageReady) openPending(); }
    }

    private void openPending() {
        if (pendingOpen == null || web == null) return;
        final String o = pendingOpen.replaceAll("[^a-z]", "");
        pendingOpen = null;
        web.postDelayed(() -> { if (web != null) web.evaluateJavascript("window.eecOpen&&window.eecOpen('" + o + "')", null); }, 600);
    }

    @Override
    protected void onResume() {
        super.onResume();
        Notify.visible = true;
        if (web != null) web.evaluateJavascript("typeof nPoll==='function'&&nPoll()", null);   // fresh count when the app comes back
        liveCheckSoon();                                                             // opening / reopening the app picks up a newly published portal
    }

    @Override
    protected void onPause() {
        Notify.visible = false;
        super.onPause();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    /* ---------------- the page and its links ---------------- */
    private class PortalClient extends WebViewClient {
        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (!HOST.equals(u.getHost())) return null;                 // everything else (Apps Script, fonts…) goes to the internet
            String path = u.getPath() == null ? "" : u.getPath();
            if (!path.startsWith("/assets/")) return null;
            String file = path.substring("/assets/".length());
            try {
                File live = liveFile();
                InputStream in = file.equals("index.html") && live.exists() ? new FileInputStream(live) : getAssets().open(file);   // newest published portal, else the built-in copy
                String ext = MimeTypeMap.getFileExtensionFromUrl(file);
                String mime = ext == null ? null : MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext.toLowerCase());
                if (file.endsWith(".html")) mime = "text/html";
                return new WebResourceResponse(mime == null ? "application/octet-stream" : mime, "utf-8", in);
            } catch (IOException e) {
                return null;
            }
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest req) {
            Uri u = req.getUrl();
            if (HOST.equals(u.getHost())) return false;
            openOutside(u);                                              // mail, phone, web links → the phone's own apps
            return true;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            if (url != null && url.contains(HOST)) { pageReady = true; openPending(); }
        }

        @Override
        public void onReceivedError(WebView view, int errorCode, String description, String failingUrl) {
            if (failingUrl != null && failingUrl.contains(HOST)) toast("The portal could not be opened: " + description);
        }
    }

    private void openOutside(Uri u) {
        try {
            Intent i = new Intent(Intent.ACTION_VIEW, u);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            toast("No app can open this link");
        }
    }

    private static final int GEO_REQ = 11;
    private String geoOrigin;
    private GeolocationPermissions.Callback geoCallback;

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == GEO_REQ && geoCallback != null) {
            boolean ok = false;
            for (int r : results) if (r == PackageManager.PERMISSION_GRANTED) ok = true;
            geoCallback.invoke(geoOrigin, ok, false);   // without permission the check-in is still saved, only without the place
            geoCallback = null; geoOrigin = null;
        }
    }

    /* ---------------- live portal update ----------------
       The IT Manager publishes the newest portal (Settings ▸ Mobile App Update). Each time the app opens, it asks the
       Apps Script for the published version and downloads it when it changed (SHA-256 checked). The page then shows
       "New version ready – Reload". No new APK is needed for portal changes. */
    private File liveFile() { return new File(getFilesDir(), "portal_live.html"); }
    private SharedPreferences livePrefs() { return getSharedPreferences("eec.live", Context.MODE_PRIVATE); }
    private boolean liveBusy = false;

    private void liveCheckSoon() {
        if (liveBusy) return;
        liveBusy = true;
        new Thread(() -> { try { liveCheck(); } catch (Exception ignored) { } finally { liveBusy = false; } }).start();
    }

    private String liveUrl() {
        String url = Notify.prefs(this).getString("url", "");
        if (url != null && url.startsWith("https://")) return url;
        try (InputStream in = getAssets().open("index.html")) {                    // not signed in yet: the link built into the portal
            byte[] buf = new byte[200000]; int n = in.read(buf);
            String head = new String(buf, 0, Math.max(n, 0), StandardCharsets.UTF_8);
            java.util.regex.Matcher m = java.util.regex.Pattern.compile("DEFAULT_URL = '(https://[^']+)'").matcher(head);
            return m.find() ? m.group(1) : "";
        } catch (Exception e) { return ""; }
    }

    private void liveCheck() throws Exception {
        String url = liveUrl(); if (url.isEmpty()) return;
        JSONObject info = new JSONObject(Notify.get(url + (url.contains("?") ? "&" : "?") + "app=ver"));
        String hash = info.optString("hash", ""), v = info.optString("v", "");
        if (hash.isEmpty() || (hash.equals(livePrefs().getString("hash", "")) && liveFile().exists())) return;
        String html = Notify.get(url + (url.contains("?") ? "&" : "?") + "app=portal&h=" + hash.substring(0, 12));
        if (html.length() < 10000 || !html.contains("MODULE_SRC")) return;
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        StringBuilder hex = new StringBuilder();
        for (byte b : md.digest(html.getBytes(StandardCharsets.UTF_8))) hex.append(String.format("%02x", b));
        if (!hex.toString().equalsIgnoreCase(hash)) return;                           // incomplete / changed on the way: keep the old one
        File tmp = new File(getFilesDir(), "portal_live.tmp");
        try (OutputStream o = new FileOutputStream(tmp)) { o.write(html.getBytes(StandardCharsets.UTF_8)); }
        if (!tmp.renameTo(liveFile())) { liveFile().delete(); if (!tmp.renameTo(liveFile())) return; }
        livePrefs().edit().putString("hash", hash).putString("v", v).apply();
        final String js = "window.eecAppUpdated&&window.eecAppUpdated(" + JSONObject.quote(v) + ")";
        runOnUiThread(() -> { if (web != null) web.evaluateJavascript(js, null); });
    }

    /* ---------------- choosing files (attendance files, signature, Excel import) ---------------- */
    private class PortalChrome extends WebChromeClient {
        /* location for the outside check-in: ask Android once, then answer the page */
        @Override
        public void onGeolocationPermissionsShowPrompt(String origin, GeolocationPermissions.Callback callback) {
            if (Build.VERSION.SDK_INT < 23 || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                callback.invoke(origin, true, false);
                return;
            }
            geoOrigin = origin; geoCallback = callback;
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION}, GEO_REQ);
        }
        @Override
        public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
            if (fileCallback != null) fileCallback.onReceiveValue(null);
            fileCallback = callback;
            Intent pick = new Intent(Intent.ACTION_GET_CONTENT);
            pick.addCategory(Intent.CATEGORY_OPENABLE);
            pick.setType("*/*");
            String[] types = params.getAcceptTypes();
            if (types != null && types.length > 0 && types[0] != null && types[0].startsWith("image/")) pick.setType("image/*");
            if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) pick.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            try {
                startActivityForResult(Intent.createChooser(pick, "Choose file"), PICK_FILES);
            } catch (Exception e) {
                fileCallback = null;
                toast("No file manager found on this phone");
                return false;
            }
            return true;
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != PICK_FILES || fileCallback == null) return;
        Uri[] result = null;
        if (resultCode == RESULT_OK && data != null) {
            if (data.getClipData() != null) {
                int n = data.getClipData().getItemCount();
                result = new Uri[n];
                for (int i = 0; i < n; i++) result[i] = data.getClipData().getItemAt(i).getUri();
            } else if (data.getData() != null) {
                result = new Uri[]{data.getData()};
            }
        }
        fileCallback.onReceiveValue(result);
        fileCallback = null;
    }

    /* ---------------- printing, downloads and links called from the portal ---------------- */
    private class Bridge {
        /** print / save as PDF – the portal passes the page to print */
        @JavascriptInterface
        public void printHtml(final String html, final String title) {
            runOnUiThread(() -> printPage(html, title));
        }

        /** save an Excel / CSV / PDF file made by the portal into Downloads / EEC Portal */
        @JavascriptInterface
        public void saveFile(final String name, final String mime, final String base64) {
            final byte[] bytes;
            try { bytes = Base64.decode(base64, Base64.DEFAULT); } catch (Exception e) { toast("Download failed"); return; }
            runOnUiThread(() -> writeDownload(name, mime, bytes));
        }

        @JavascriptInterface
        public void openExternal(final String url) {
            runOnUiThread(() -> openOutside(Uri.parse(url)));
        }

        @JavascriptInterface
        public String version() { return BuildConfigVersion.name(MainActivity.this); }

        /** signed in: keep the sign-in and start the background check for approvals */
        @JavascriptInterface
        public void setSession(String url, String token, String id, String name) {
            if (url == null || token == null || url.isEmpty() || token.isEmpty()) return;
            Notify.saveSession(MainActivity.this, url, token, id == null ? "" : id, name == null ? "" : name);
            runOnUiThread(MainActivity.this::askNotifications);
        }

        /** signed out (or the session ended): stop the background check */
        @JavascriptInterface
        public void clearSession() { Notify.clearSession(MainActivity.this); }

        /** items already shown on the screen – the phone does not notify them again */
        @JavascriptInterface
        public void markSeen(String keys) { if (keys != null) Notify.markSeen(MainActivity.this, keys); }

        @JavascriptInterface
        public boolean notificationsAllowed() {
            return Build.VERSION.SDK_INT < 33 || checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
        }
    }

    /** Android 13+: ask once for permission to show notifications */
    private void askNotifications() {
        if (Build.VERSION.SDK_INT < 33) return;
        if (checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED) return;
        if (Notify.prefs(this).getBoolean("askedNote", false)) return;
        Notify.prefs(this).edit().putBoolean("askedNote", true).apply();
        requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 9);
    }

    private void printPage(String html, String title) {
        final String job = (title == null || title.trim().isEmpty()) ? "EEC Portal" : title.trim();
        final boolean landscape = html != null && html.replace(" ", "").toLowerCase().contains("landscape");
        printView = new WebView(this);
        printView.getSettings().setJavaScriptEnabled(false);
        printView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView v, String url) {
                PrintManager pm = (PrintManager) getSystemService(Context.PRINT_SERVICE);
                PrintAttributes.Builder a = new PrintAttributes.Builder()
                        .setMediaSize(landscape ? PrintAttributes.MediaSize.ISO_A4.asLandscape() : PrintAttributes.MediaSize.ISO_A4)
                        .setColorMode(PrintAttributes.COLOR_MODE_COLOR);
                if (pm != null) pm.print(job, v.createPrintDocumentAdapter(job), a.build());
            }
        });
        printView.loadDataWithBaseURL("https://" + HOST + "/assets/", html, "text/html", "utf-8", null);
    }

    private void writeDownload(String name, String mime, byte[] bytes) {
        String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentResolver cr = getContentResolver();
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, safe);
                v.put(MediaStore.Downloads.MIME_TYPE, mime);
                v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/EEC Portal");
                Uri uri = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri == null) throw new IOException("no space");
                try (OutputStream o = cr.openOutputStream(uri)) { if (o == null) throw new IOException("no space"); o.write(bytes); }
                toast("Saved to Downloads / EEC Portal: " + safe);
                Intent i = new Intent(Intent.ACTION_VIEW);
                i.setDataAndType(uri, mime);
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                try { startActivity(Intent.createChooser(i, "Open " + safe)); } catch (Exception ignored) { }
            } else {
                if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                    requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
                    toast("Allow storage, then press Download again");
                    return;
                }
                File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "EEC Portal");
                if (!dir.exists() && !dir.mkdirs()) throw new IOException("cannot create folder");
                File f = new File(dir, safe);
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(bytes); }
                toast("Saved to Downloads / EEC Portal: " + safe);
            }
        } catch (Exception e) {
            toast("Could not save " + safe + ": " + e.getMessage());
        }
    }

    private void toast(final String msg) {
        runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
    }

    /* ---------------- Back button: close the open box / menu, then go Home, then leave ---------------- */
    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() { handleBack(); }          // Android 12 and older

    private void handleBack() {
        String js = "(function(){try{var v=document.getElementById('veil');if(v&&!v.classList.contains('hidden')){var c=v.querySelector('[data-close],.close,#sgNo,#cancel');if(c)c.click();else v.classList.add('hidden');return 'done';}"
                + "var s=document.getElementById('side');if(s&&s.classList.contains('open')){s.classList.remove('open');return 'done';}"
                + "var fr=[].slice.call(document.querySelectorAll('.stage iframe')).filter(function(f){return !f.classList.contains('hidden');})[0];"
                + "if(fr){try{var m=fr.contentDocument.getElementById('modal')||fr.contentDocument.getElementById('overlay');if(m&&!m.classList.contains('hidden')&&m.offsetParent!==null){var b=m.querySelector('.close,[data-close],#mClose');if(b){b.click();return 'done';}}}catch(e){}}"
                + "if(typeof CUR!=='undefined'&&CUR!=='home'&&typeof go==='function'){go('home');return 'done';}}catch(e){}return 'exit';})()";
        web.evaluateJavascript(js, value -> {
            if (value != null && value.contains("done")) return;
            long now = System.currentTimeMillis();
            if (now - lastBack < 2000) finish();
            else { lastBack = now; toast("Press Back again to close the portal"); }
        });
    }

    @Override
    protected void onDestroy() {
        if (web != null) { web.destroy(); web = null; }
        super.onDestroy();
    }
}
