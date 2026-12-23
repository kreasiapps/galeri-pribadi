package com.kreasiapps.galeripribadi;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Context;
import android.net.Uri;
import android.util.Base64;
import android.webkit.JavascriptInterface;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.util.Arrays;
import java.util.List;

/**
 * Jembatan JS <-> native, hanya untuk halaman origin aset aplikasi
 * (setiap metode memeriksa MainActivity.isTrustedPage()).
 *
 * Isinya hanya yang dibutuhkan halaman:
 * - baca clipboard (gambar/teks) saat aplikasi di latar depan,
 * - terima unduhan blob per potongan lalu serahkan ke pemilih dokumen,
 * - serahkan gambar share intent yang ditahan native per potongan.
 *
 * Data besar tidak pernah dikirim sebagai satu string base64 raksasa:
 * JS menarik/mendorong per potongan <= 192 KiB agar aman dari batas
 * transaksi Binder.
 */
final class NativeBridge {

    private static final long MAX_CLIPBOARD_BYTES = 48L * 1024 * 1024;
    private static final long MAX_DOWNLOAD_BYTES = 512L * 1024 * 1024;

    private final MainActivity activity;

    // Snapshot clipboard terakhir yang diminta JS.
    private byte[] clipboardSnapshot;
    private String clipboardType;

    // Unduhan yang sedang diterima dari halaman.
    private File downloadFile;
    private OutputStream downloadOut;
    private String downloadName;
    private String downloadMime;
    private long downloadExpected;
    private long downloadReceived;

    NativeBridge(MainActivity activity) {
        this.activity = activity;
    }

    /* ================= clipboard ================= */

    @JavascriptInterface
    public synchronized String clipboardMeta() {
        clipboardSnapshot = null;
        clipboardType = null;
        // Jangan pernah membaca clipboard saat aplikasi di latar.
        if (!activity.isTrustedPage() || !activity.isAppForeground()) {
            return "{\"kind\":\"none\"}";
        }
        try {
            ClipboardManager cm = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm == null || !cm.hasPrimaryClip()) return "{\"kind\":\"none\"}";
            ClipData clip = cm.getPrimaryClip();
            if (clip == null || clip.getItemCount() == 0) return "{\"kind\":\"none\"}";
            ClipData.Item item = clip.getItemAt(0);
            ClipDescription desc = clip.getDescription();

            Uri uri = item.getUri();
            if (uri != null) {
                String type = activity.getContentResolver().getType(uri);
                if (type == null && desc != null) {
                    String[] imageTypes = desc.filterMimeTypes("image/*");
                    if (imageTypes != null && imageTypes.length > 0) type = imageTypes[0];
                }
                if (type != null && type.startsWith("image/")) {
                    byte[] bytes = readUriBytes(uri, MAX_CLIPBOARD_BYTES);
                    if (bytes != null && bytes.length > 0) {
                        clipboardSnapshot = bytes;
                        clipboardType = type;
                        JSONObject meta = new JSONObject();
                        meta.put("kind", "image");
                        meta.put("type", type);
                        meta.put("size", bytes.length);
                        return meta.toString();
                    }
                }
            }

            CharSequence text = item.getText();
            if (text == null && desc != null && desc.hasMimeType("text/plain")) {
                text = item.coerceToText(activity);
            }
            if (text != null && text.length() > 0) {
                String s = text.toString();
                if (s.length() > 100_000) s = s.substring(0, 100_000);
                JSONObject meta = new JSONObject();
                meta.put("kind", "text");
                meta.put("text", s);
                return meta.toString();
            }
        } catch (Exception ignored) {
            // Izin clipboard / Uri kedaluwarsa dsb: halaman menelan senyap.
        }
        return "{\"kind\":\"none\"}";
    }

    @JavascriptInterface
    public synchronized String clipboardChunk(int offset, int length) {
        if (!activity.isTrustedPage() || clipboardSnapshot == null) return "";
        return base64Slice(clipboardSnapshot, offset, length);
    }

    @JavascriptInterface
    public void setClipboardText(String text) {
        if (!activity.isTrustedPage() || !activity.isAppForeground()) return;
        try {
            ClipboardManager cm = (ClipboardManager)
                    activity.getSystemService(Context.CLIPBOARD_SERVICE);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Galeri Pribadi",
                        text == null ? "" : text));
            }
        } catch (Exception ignored) {
        }
    }

    /* ================= unduhan blob ================= */

    @JavascriptInterface
    public synchronized boolean downloadBegin(String name, String mime, long size) {
        if (!activity.isTrustedPage()) return false;
        if (size < 0 || size > MAX_DOWNLOAD_BYTES) return false;
        abortDownloadLocked();
        try {
            File dir = new File(activity.getCacheDir(), "downloads");
            if (!dir.exists() && !dir.mkdirs()) return false;
            downloadFile = new File(dir, "unduhan-" + System.currentTimeMillis() + ".part");
            downloadOut = new FileOutputStream(downloadFile);
            downloadName = MainActivity.sanitizeFileName(name, "unduhan");
            downloadMime = mime == null ? "" : mime.trim();
            downloadExpected = size;
            downloadReceived = 0;
            return true;
        } catch (Exception e) {
            abortDownloadLocked();
            return false;
        }
    }

    @JavascriptInterface
    public synchronized boolean downloadChunk(String base64) {
        if (!activity.isTrustedPage() || downloadOut == null || base64 == null) return false;
        try {
            byte[] bytes = Base64.decode(base64, Base64.DEFAULT);
            if (downloadReceived + bytes.length > MAX_DOWNLOAD_BYTES) {
                abortDownloadLocked();
                return false;
            }
            downloadOut.write(bytes);
            downloadReceived += bytes.length;
            return true;
        } catch (Exception e) {
            abortDownloadLocked();
            return false;
        }
    }

    @JavascriptInterface
    public synchronized void downloadFinish() {
        if (!activity.isTrustedPage() || downloadFile == null) return;
        try {
            if (downloadOut != null) downloadOut.close();
        } catch (Exception ignored) {
        }
        downloadOut = null;
        final File file = downloadFile;
        final String name = downloadName;
        final String mime = downloadMime;
        downloadFile = null;
        downloadName = null;
        downloadMime = null;
        // Pengguna memilih lokasi/nama lewat pemilih dokumen sistem.
        activity.runOnUiThread(() -> activity.launchCreateDocument(file, name, mime));
    }

    @JavascriptInterface
    public synchronized void downloadAbort() {
        abortDownloadLocked();
    }

    private void abortDownloadLocked() {
        try {
            if (downloadOut != null) downloadOut.close();
        } catch (Exception ignored) {
        }
        downloadOut = null;
        if (downloadFile != null && downloadFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            downloadFile.delete();
        }
        downloadFile = null;
        downloadName = null;
        downloadMime = null;
        downloadExpected = 0;
        downloadReceived = 0;
    }

    /* ================= share intent ================= */

    @JavascriptInterface
    public String shareMeta() {
        if (!activity.isTrustedPage()) return "[]";
        try {
            JSONArray arr = new JSONArray();
            List<ShareItem> items = activity.pendingSharesSnapshot();
            for (ShareItem item : items) {
                JSONObject o = new JSONObject();
                o.put("name", item.name);
                o.put("type", item.type);
                o.put("size", item.size);
                arr.put(o);
            }
            return arr.toString();
        } catch (Exception e) {
            return "[]";
        }
    }

    @JavascriptInterface
    public String shareChunk(int index, int offset, int length) {
        if (!activity.isTrustedPage()) return "";
        List<ShareItem> items = activity.pendingSharesSnapshot();
        if (index < 0 || index >= items.size()) return "";
        ShareItem item = items.get(index);
        if (offset < 0 || length <= 0 || offset >= item.size) return "";
        int len = (int) Math.min(length, item.size - offset);
        byte[] buf = new byte[len];
        try (RandomAccessFile raf = new RandomAccessFile(item.file, "r")) {
            raf.seek(offset);
            raf.readFully(buf);
        } catch (Exception e) {
            return "";
        }
        return Base64.encodeToString(buf, Base64.NO_WRAP);
    }

    @JavascriptInterface
    public void ackShares() {
        if (!activity.isTrustedPage()) return;
        activity.clearPendingShares();
    }

    /* ================= util ================= */

    private byte[] readUriBytes(Uri uri, long maxBytes) {
        try (InputStream in = activity.getContentResolver().openInputStream(uri)) {
            if (in == null) return null;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) return null;
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        }
    }

    private static String base64Slice(byte[] data, int offset, int length) {
        if (offset < 0 || length <= 0 || offset >= data.length) return "";
        int end = (int) Math.min((long) data.length, (long) offset + length);
        return Base64.encodeToString(Arrays.copyOfRange(data, offset, end), Base64.NO_WRAP);
    }
}
