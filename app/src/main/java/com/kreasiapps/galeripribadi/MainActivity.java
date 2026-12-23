package com.kreasiapps.galeripribadi;

import android.annotation.SuppressLint;
import android.annotation.TargetApi;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.net.http.SslError;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.ViewGroup;
import android.webkit.CookieManager;
import android.webkit.GeolocationPermissions;
import android.webkit.PermissionRequest;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.SslErrorHandler;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Wrapper WebView offline untuk Galeri Pribadi.
 *
 * Halaman satu file (assets/index.html, identik dengan versi web) disajikan
 * lewat shouldInterceptRequest pada origin
 * https://appassets.androidplatform.net agar menjadi secure context:
 * WebCrypto (enkripsi AES-GCM) dan IndexedDB berfungsi, tidak seperti
 * file://. Foto tetap hanya tersimpan sebagai ciphertext di penyimpanan
 * WebView aplikasi ini — terpisah dari versi web.
 */
public class MainActivity extends Activity {

    private static final String ASSET_ORIGIN = "https://appassets.androidplatform.net";
    private static final String START_URL = ASSET_ORIGIN + "/assets/index.html";
    private static final int REQ_FILE_CHOOSER = 1001;
    private static final int REQ_CREATE_DOCUMENT = 1002;
    private static final long MAX_SHARE_BYTES = 64L * 1024 * 1024;

    private WebView webView;
    private NativeBridge bridge;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private volatile boolean resumed;
    private volatile boolean pageLoaded;

    private ValueCallback<Uri[]> filePathCallback;
    private File pendingCreateFile;
    private String pendingCreateName;

    private final List<ShareItem> pendingShares =
            Collections.synchronizedList(new ArrayList<>());
    private boolean sharePollScheduled;
    private boolean backCheckInFlight;

    /* ================= siklus hidup ================= */

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawableResource(R.color.bg_dark);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.parseColor("#121110"));
        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#121110"));
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        bridge = new NativeBridge(this);
        setupWebView();
        handleShareIntent(getIntent());
        webView.loadUrl(START_URL);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleShareIntent(intent);
        scheduleSharePoll();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        if (webView != null) {
            webView.onResume();
            if (pageLoaded) {
                // Picu pemeriksaan clipboard halaman (pill tawaran gambar)
                // sesudah pengguna kembali dari aplikasi lain.
                webView.evaluateJavascript(
                        "window.dispatchEvent(new Event('focus'));", null);
            }
        }
        scheduleSharePoll();
    }

    @Override
    protected void onPause() {
        resumed = false;
        handler.removeCallbacks(sharePollRunnable);
        sharePollScheduled = false;
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        clearPendingShares();
        if (pendingCreateFile != null && pendingCreateFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            pendingCreateFile.delete();
        }
        if (webView != null) {
            webView.stopLoading();
            webView.removeJavascriptInterface("GaleriPribadiNative");
            webView.destroy();
            webView = null;
        }
        super.onDestroy();
    }

    boolean isAppForeground() {
        return resumed;
    }

    /** Jembatan native hanya boleh dipakai halaman origin aset aplikasi. */
    boolean isTrustedPage() {
        if (webView == null) return false;
        String url = webView.getUrl();
        return url != null && url.startsWith(ASSET_ORIGIN + "/");
    }

    /* ================= WebView ================= */

    @SuppressLint("SetJavaScriptEnabled")
    private void setupWebView() {
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);
        s.setAllowFileAccessFromFileURLs(false);
        s.setAllowUniversalAccessFromFileURLs(false);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        // Zoom foto ditangani halaman sendiri; zoom bawaan WebView mati.
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setLoadWithOverviewMode(false);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setMediaPlaybackRequiresUserGesture(true);
        s.setGeolocationEnabled(false);
        s.setSaveFormData(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            s.setSafeBrowsingEnabled(true);
        }
        String ua = s.getUserAgentString();
        if (ua != null && !ua.contains("GaleriPribadiAndroid")) {
            s.setUserAgentString(ua + " GaleriPribadiAndroid/1.0");
        }

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(false);
        cookies.setAcceptThirdPartyCookies(webView, false);
        WebView.setWebContentsDebuggingEnabled(false);

        webView.addJavascriptInterface(bridge, "GaleriPribadiNative");
        webView.setWebViewClient(new GalleryWebViewClient());
        webView.setWebChromeClient(new GalleryChromeClient());
        webView.setDownloadListener((url, userAgent, contentDisposition, mimeType, contentLength) -> {
            if (url != null && url.startsWith("blob:")) {
                // Jalur cadangan; klik <a download> blob biasanya sudah
                // dicegat shim JS sebelum sampai sini.
                String name = "unduhan" + extensionForMime(mimeType);
                String js = "window.__gpDownloadBlob && window.__gpDownloadBlob("
                        + jsString(url) + "," + jsString(name) + ");";
                webView.evaluateJavascript(js, null);
            } else if (url != null
                    && (url.startsWith("https://") || url.startsWith("http://"))) {
                openExternal(Uri.parse(url));
            }
        });
    }

    private class GalleryWebViewClient extends WebViewClient {

        @Override
        public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            Uri uri = request.getUrl();
            if (uri != null
                    && "https".equals(uri.getScheme())
                    && "appassets.androidplatform.net".equals(uri.getHost())) {
                if ("/assets/index.html".equals(uri.getPath())) {
                    try {
                        InputStream in = getAssets().open("index.html");
                        Map<String, String> headers = new HashMap<>();
                        headers.put("Cache-Control", "no-store");
                        headers.put("X-Content-Type-Options", "nosniff");
                        return new WebResourceResponse(
                                "text/html", "utf-8", 200, "OK", headers, in);
                    } catch (IOException e) {
                        return notFound();
                    }
                }
                return notFound();
            }
            // Selain origin aset: biarkan jaringan (fetch gambar dari URL).
            return null;
        }

        private WebResourceResponse notFound() {
            return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                    new HashMap<>(),
                    new java.io.ByteArrayInputStream(new byte[0]));
        }

        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return handleNavigation(request.getUrl());
        }

        @SuppressWarnings("deprecation")
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return handleNavigation(url == null ? null : Uri.parse(url));
        }

        private boolean handleNavigation(Uri uri) {
            if (uri == null) return true;
            String url = uri.toString();
            if (url.startsWith(ASSET_ORIGIN + "/")) return false; // tetap di WebView
            if (url.startsWith("blob:") || url.startsWith("data:")) return false;
            if (url.startsWith("https://") || url.startsWith("http://")) {
                // Tautan eksternal biasa dibuka di browser sistem,
                // tidak pernah menavigasi WebView keluar origin aset.
                openExternal(uri);
                return true;
            }
            // Skema lain (tel:, intent:, file:, ...) tidak dijalankan.
            return true;
        }

        @Override
        public void onPageFinished(WebView view, String url) {
            super.onPageFinished(view, url);
            if (url != null && url.startsWith(ASSET_ORIGIN + "/")) {
                pageLoaded = true;
                view.evaluateJavascript(JsShim.SCRIPT, value -> {
                    // Shim baru terpasang: picu pemeriksaan clipboard halaman.
                    view.evaluateJavascript(
                            "window.dispatchEvent(new Event('focus'));", null);
                    scheduleSharePoll();
                });
            }
        }

        @Override
        public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
            handler.cancel();
        }

        @TargetApi(Build.VERSION_CODES.O)
        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            pageLoaded = false;
            view.loadUrl(START_URL);
            return true;
        }
    }

    private class GalleryChromeClient extends WebChromeClient {

        @Override
        public boolean onShowFileChooser(WebView view,
                                         ValueCallback<Uri[]> callback,
                                         FileChooserParams params) {
            if (filePathCallback != null) {
                filePathCallback.onReceiveValue(null);
            }
            filePathCallback = callback;

            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("*/*");
            String[] mimeTypes = normalizeAcceptTypes(params.getAcceptTypes());
            if (mimeTypes.length > 0) {
                intent.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
            }
            if (params.getMode() == FileChooserParams.MODE_OPEN_MULTIPLE) {
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                startActivityForResult(intent, REQ_FILE_CHOOSER);
            } catch (ActivityNotFoundException e) {
                filePathCallback = null;
                callback.onReceiveValue(null);
                toast("Tidak ada aplikasi pemilih file di perangkat ini.");
                return false;
            }
            return true;
        }

        @Override
        public void onPermissionRequest(PermissionRequest request) {
            // Tidak ada kamera/mikrofon: semua permintaan izin web ditolak.
            request.deny();
        }

        @Override
        public void onGeolocationPermissionsShowPrompt(
                String origin, GeolocationPermissions.Callback callback) {
            callback.invoke(origin, false, false);
        }
    }

    /** Ubah accept halaman (mis. "image/*", "application/json,.json")
     *  menjadi daftar MIME untuk pemilih dokumen sistem. */
    static String[] normalizeAcceptTypes(String[] acceptTypes) {
        List<String> out = new ArrayList<>();
        if (acceptTypes != null) {
            for (String raw : acceptTypes) {
                if (raw == null) continue;
                for (String part : raw.split(",")) {
                    String t = part.trim().toLowerCase(Locale.ROOT);
                    if (t.isEmpty() || t.equals("*/*")) continue;
                    if (t.startsWith(".")) {
                        String mime = mimeForExtension(t);
                        if (mime != null && !out.contains(mime)) out.add(mime);
                    } else if (t.contains("/") && !out.contains(t)) {
                        out.add(t);
                    }
                }
            }
        }
        return out.toArray(new String[0]);
    }

    /* ================= hasil activity ================= */

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER) {
            ValueCallback<Uri[]> callback = filePathCallback;
            filePathCallback = null;
            if (callback == null) return;
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                List<Uri> uris = new ArrayList<>();
                ClipData clip = data.getClipData();
                if (clip != null) {
                    for (int i = 0; i < clip.getItemCount(); i++) {
                        Uri uri = clip.getItemAt(i).getUri();
                        if (uri != null) uris.add(uri);
                    }
                }
                if (uris.isEmpty() && data.getData() != null) {
                    uris.add(data.getData());
                }
                if (!uris.isEmpty()) result = uris.toArray(new Uri[0]);
            }
            // Batal -> null, agar <input type=file> halaman tidak macet.
            callback.onReceiveValue(result);
        } else if (requestCode == REQ_CREATE_DOCUMENT) {
            File file = pendingCreateFile;
            String name = pendingCreateName;
            pendingCreateFile = null;
            pendingCreateName = null;
            if (file == null) return;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                Uri target = data.getData();
                new Thread(() -> {
                    boolean ok = copyFileToUri(file, target);
                    //noinspection ResultOfMethodCallIgnored
                    file.delete();
                    runOnUiThread(() -> toast(ok
                            ? "Tersimpan: " + name
                            : "Gagal menyimpan file. Coba lokasi lain."));
                }).start();
            } else {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                toast("Penyimpanan dibatalkan.");
            }
        }
    }

    /** Dipanggil jembatan native sesudah isi blob terkumpul di file cache. */
    void launchCreateDocument(File file, String name, String mime) {
        if (pendingCreateFile != null && pendingCreateFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            pendingCreateFile.delete();
        }
        pendingCreateFile = file;
        pendingCreateName = sanitizeFileName(name, "unduhan");
        String type = mime == null ? "" : mime.trim().toLowerCase(Locale.ROOT);
        if (type.isEmpty() || type.equals("application/octet-stream")) {
            String byExt = mimeForExtension(extensionOf(pendingCreateName));
            type = byExt != null ? byExt : "*/*";
        }
        Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType(type);
        intent.putExtra(Intent.EXTRA_TITLE, pendingCreateName);
        try {
            startActivityForResult(intent, REQ_CREATE_DOCUMENT);
        } catch (ActivityNotFoundException e) {
            pendingCreateFile = null;
            pendingCreateName = null;
            //noinspection ResultOfMethodCallIgnored
            file.delete();
            toast("Tidak ada aplikasi untuk menyimpan file di perangkat ini.");
        }
    }

    private boolean copyFileToUri(File file, Uri target) {
        try (InputStream in = new java.io.FileInputStream(file);
             OutputStream out = getContentResolver().openOutputStream(target, "w")) {
            if (out == null) return false;
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            out.flush();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /* ================= share intent ================= */

    private void handleShareIntent(Intent intent) {
        if (intent == null) return;
        String action = intent.getAction();
        List<Uri> uris = new ArrayList<>();
        if (Intent.ACTION_SEND.equals(action)) {
            Uri uri = parcelableExtraUri(intent, Intent.EXTRA_STREAM);
            if (uri != null) uris.add(uri);
        } else if (Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            ArrayList<Uri> list = parcelableArrayListExtraUri(intent, Intent.EXTRA_STREAM);
            if (list != null) uris.addAll(list);
        } else {
            return;
        }
        if (uris.isEmpty()) return;

        // Salin ke cache selagi izin Uri dari intent masih berlaku.
        // Gambar ditahan di sini; baru diteruskan ke halaman sesudah
        // pengguna membuka kunci galeri (tidak disimpan diam-diam).
        new Thread(() -> {
            int added = 0;
            for (Uri uri : uris) {
                ShareItem item = copyShareUri(uri);
                if (item != null) {
                    pendingShares.add(item);
                    added++;
                }
            }
            final int count = added;
            runOnUiThread(() -> {
                if (count > 0) {
                    toast(count + " gambar diterima. Buka kunci galeri untuk menyimpannya.");
                    scheduleSharePoll();
                } else {
                    toast("Gambar yang dibagikan tidak bisa dibaca.");
                }
            });
        }).start();
    }

    private ShareItem copyShareUri(Uri uri) {
        try {
            String type = getContentResolver().getType(uri);
            if (type == null || !type.startsWith("image/")) type = "image/jpeg";
            String name = queryDisplayName(uri);
            if (name == null || name.trim().isEmpty()) {
                name = "bagikan-" + System.currentTimeMillis() + extensionForMime(type);
            }
            name = sanitizeFileName(name, "bagikan" + extensionForMime(type));
            File dir = new File(getCacheDir(), "share-pending");
            if (!dir.exists() && !dir.mkdirs()) return null;
            File file = new File(dir,
                    "share-" + System.nanoTime() + extensionForMime(type));
            long total = 0;
            try (InputStream in = getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(file)) {
                if (in == null) return null;
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    total += n;
                    if (total > MAX_SHARE_BYTES) {
                        //noinspection ResultOfMethodCallIgnored
                        file.delete();
                        return null;
                    }
                    out.write(buf, 0, n);
                }
            }
            if (total == 0) {
                //noinspection ResultOfMethodCallIgnored
                file.delete();
                return null;
            }
            return new ShareItem(file, name, type, total);
        } catch (Exception e) {
            return null;
        }
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) return cursor.getString(idx);
            }
        } catch (Exception ignored) {
        }
        String segment = uri.getLastPathSegment();
        return segment == null ? null : Uri.decode(segment);
    }

    List<ShareItem> pendingSharesSnapshot() {
        synchronized (pendingShares) {
            return new ArrayList<>(pendingShares);
        }
    }

    void clearPendingShares() {
        List<ShareItem> items = pendingSharesSnapshot();
        pendingShares.clear();
        for (ShareItem item : items) {
            if (item.file.exists()) {
                //noinspection ResultOfMethodCallIgnored
                item.file.delete();
            }
        }
    }

    private final Runnable sharePollRunnable = new Runnable() {
        @Override
        public void run() {
            sharePollScheduled = false;
            if (!resumed || !pageLoaded || webView == null || pendingShares.isEmpty()) {
                return;
            }
            String unlockedJs = "(function(){"
                    + "var a=document.getElementById('app');"
                    + "var l=document.getElementById('lockScreen');"
                    + "return !!(a&&!a.classList.contains('hidden')"
                    + "&&(!l||l.classList.contains('hidden')));})()";
            webView.evaluateJavascript(unlockedJs, value -> {
                if ("true".equals(value) && webView != null) {
                    webView.evaluateJavascript(
                            "window.__gpDeliverShares && window.__gpDeliverShares();",
                            null);
                }
                if (!pendingShares.isEmpty()) scheduleSharePoll();
            });
        }
    };

    private void scheduleSharePoll() {
        if (sharePollScheduled || !resumed) return;
        sharePollScheduled = true;
        handler.postDelayed(sharePollRunnable, 900);
    }

    /* ================= tombol Back ================= */

    @Override
    public void onBackPressed() {
        if (webView == null || !pageLoaded || backCheckInFlight) {
            if (!backCheckInFlight) super.onBackPressed();
            return;
        }
        backCheckInFlight = true;
        String js = "(function(){"
                + "function vis(id){var e=document.getElementById(id);"
                + "return !!(e&&e.classList.contains('show'));}"
                + "function shown(id){var e=document.getElementById(id);"
                + "return !!(e&&!e.classList.contains('hidden'));}"
                + "function click(id){var e=document.getElementById(id);if(e)e.click();}"
                + "if(vis('confirmOverlay')){click('confirmCancelBtn');return 'handled';}"
                + "if(vis('pinOverlay')){click('pinCancelBtn');return 'handled';}"
                + "if(vis('viewer')){click('viewerCloseBtn');return 'handled';}"
                + "if(vis('addOverlay')||shown('menuPanel')||shown('searchRow')){"
                + "document.dispatchEvent(new KeyboardEvent('keydown',"
                + "{key:'Escape',bubbles:true}));return 'handled';}"
                + "if(vis('selectBar')){click('cancelSelectBtn');return 'handled';}"
                + "return 'exit';})()";
        webView.evaluateJavascript(js, value -> {
            backCheckInFlight = false;
            if (value == null || !value.contains("handled")) {
                finish();
            }
        });
    }

    /* ================= util ================= */

    private void openExternal(Uri uri) {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, uri));
        } catch (ActivityNotFoundException e) {
            toast("Tidak ada browser untuk membuka tautan itu.");
        }
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show();
    }

    private Uri parcelableExtraUri(Intent intent, String key) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableExtra(key, Uri.class);
        }
        @SuppressWarnings("deprecation")
        Uri uri = intent.getParcelableExtra(key);
        return uri;
    }

    private ArrayList<Uri> parcelableArrayListExtraUri(Intent intent, String key) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return intent.getParcelableArrayListExtra(key, Uri.class);
        }
        @SuppressWarnings("deprecation")
        ArrayList<Uri> list = intent.getParcelableArrayListExtra(key);
        return list;
    }

    private static String jsString(String s) {
        String escaped = s.replace("\\", "\\\\")
                .replace("'", "\\'")
                .replace("\n", "\\n")
                .replace("\r", "\\r");
        return "'" + escaped + "'";
    }

    static String sanitizeFileName(String name, String fallback) {
        if (name == null) return fallback;
        String cleaned = name.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").trim();
        while (cleaned.startsWith(".")) cleaned = cleaned.substring(1).trim();
        if (cleaned.isEmpty()) return fallback;
        if (cleaned.length() > 180) {
            String ext = extensionOf(cleaned);
            cleaned = cleaned.substring(0, 180 - ext.length()) + ext;
        }
        return cleaned;
    }

    static String extensionOf(String name) {
        if (name == null) return "";
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) return "";
        String ext = name.substring(dot).toLowerCase(Locale.ROOT);
        return ext.matches("\\.[a-z0-9]{1,8}") ? ext : "";
    }

    static String extensionForMime(String mime) {
        if (mime == null) return "";
        switch (mime.trim().toLowerCase(Locale.ROOT)) {
            case "image/jpeg": return ".jpg";
            case "image/png": return ".png";
            case "image/webp": return ".webp";
            case "image/gif": return ".gif";
            case "image/avif": return ".avif";
            case "image/heic": return ".heic";
            case "image/heif": return ".heif";
            case "application/json": return ".json";
            default: return "";
        }
    }

    static String mimeForExtension(String ext) {
        if (ext == null) return null;
        switch (ext.trim().toLowerCase(Locale.ROOT)) {
            case ".jpg":
            case ".jpeg": return "image/jpeg";
            case ".png": return "image/png";
            case ".webp": return "image/webp";
            case ".gif": return "image/gif";
            case ".avif": return "image/avif";
            case ".heic": return "image/heic";
            case ".heif": return "image/heif";
            case ".json": return "application/json";
            default: return null;
        }
    }

    // Referensi agar StandardCharsets tidak dianggap tak terpakai di
    // konfigurasi lint tertentu; encoding halaman diatur di WebResourceResponse.
    @SuppressWarnings("unused")
    private static final String PAGE_ENCODING = StandardCharsets.UTF_8.name();
}
