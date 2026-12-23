package com.kreasiapps.galeripribadi;

/**
 * Shim JavaScript yang di-inject ke halaman galeri (origin aset aplikasi
 * saja) sesudah halaman termuat. HTML aset tidak diubah sama sekali;
 * shim ini hanya menyediakan kemampuan yang tidak dimiliki WebView:
 *
 * 1. navigator.clipboard.read()/readText() + permissions.query
 *    "clipboard-read" lewat jembatan native, agar pill deteksi clipboard
 *    dan menu "Dari Clipboard" di halaman berfungsi.
 * 2. Unduhan blob: (Cadangkan JSON, Unduh foto asli) diteruskan ke native
 *    per potongan base64, lalu native membuka ACTION_CREATE_DOCUMENT.
 * 3. Penerusan gambar share intent ke halaman lewat event paste sintetis
 *    (handler paste halaman yang menyimpan + mengenkripsi), hanya saat
 *    galeri sedang terbuka.
 */
final class JsShim {

    private JsShim() {}

    static final String SCRIPT = """
            (function(){
              if (window.__gpShimInstalled) return;
              var bridge = window.GaleriPribadiNative;
              if (!bridge) return;
              window.__gpShimInstalled = true;
              var CHUNK = 196608; // 192 KiB per potongan base64

              function b64ToBytes(b64){
                var bin = atob(b64 || "");
                var bytes = new Uint8Array(bin.length);
                for (var i = 0; i < bin.length; i++) bytes[i] = bin.charCodeAt(i);
                return bytes;
              }
              function bytesToB64(bytes){
                var s = "";
                var step = 32768;
                for (var i = 0; i < bytes.length; i += step){
                  s += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
                }
                return btoa(s);
              }
              function tick(){ return new Promise(function(r){ setTimeout(r, 0); }); }

              /* ---------- clipboard ---------- */
              async function pullClipboardBlob(meta){
                var parts = [];
                for (var off = 0; off < meta.size; off += CHUNK){
                  var len = Math.min(CHUNK, meta.size - off);
                  parts.push(b64ToBytes(bridge.clipboardChunk(off, len)));
                  await tick();
                }
                return new Blob(parts, {type: meta.type || "application/octet-stream"});
              }
              async function clipboardRead(){
                var meta = JSON.parse(bridge.clipboardMeta());
                if (!meta || meta.kind === "none"){
                  throw new DOMException("Clipboard kosong atau tidak berisi gambar", "NotAllowedError");
                }
                if (meta.kind === "image"){
                  var blob = await pullClipboardBlob(meta);
                  return [{
                    types: [meta.type],
                    getType: async function(t){
                      if (t !== meta.type) throw new DOMException("Tipe tidak tersedia", "NotFoundError");
                      return blob;
                    }
                  }];
                }
                var textBlob = new Blob([meta.text || ""], {type: "text/plain"});
                return [{
                  types: ["text/plain"],
                  getType: async function(t){
                    if (t !== "text/plain") throw new DOMException("Tipe tidak tersedia", "NotFoundError");
                    return textBlob;
                  }
                }];
              }
              async function clipboardReadText(){
                var meta = JSON.parse(bridge.clipboardMeta());
                if (meta && meta.kind === "text") return meta.text || "";
                return "";
              }
              try {
                var clip = {
                  read: clipboardRead,
                  readText: clipboardReadText,
                  writeText: async function(text){ bridge.setClipboardText(String(text || "")); }
                };
                try {
                  Object.defineProperty(navigator, "clipboard", {value: clip, configurable: true});
                } catch (e) {
                  if (navigator.clipboard){
                    navigator.clipboard.read = clipboardRead;
                    navigator.clipboard.readText = clipboardReadText;
                  }
                }
              } catch (e) { /* halaman jatuh ke Ctrl+V seperti di browser */ }

              try {
                if (navigator.permissions && navigator.permissions.query){
                  var origQuery = navigator.permissions.query.bind(navigator.permissions);
                  var patchedQuery = function(desc){
                    if (desc && desc.name === "clipboard-read"){
                      return Promise.resolve({
                        state: "granted", name: "clipboard-read", onchange: null,
                        addEventListener: function(){},
                        removeEventListener: function(){},
                        dispatchEvent: function(){ return false; }
                      });
                    }
                    return origQuery(desc);
                  };
                  try { navigator.permissions.query = patchedQuery; }
                  catch (e) {
                    Object.defineProperty(navigator.permissions, "query",
                      {value: patchedQuery, configurable: true});
                  }
                }
              } catch (e) { /* abaikan: deteksi otomatis senyap tidak jalan */ }

              /* ---------- unduhan blob ---------- */
              async function sendDownload(blob, name){
                if (!bridge.downloadBegin(name || "unduhan", blob.type || "", blob.size)){
                  throw new Error("downloadBegin ditolak native");
                }
                try {
                  var buf = new Uint8Array(await blob.arrayBuffer());
                  for (var off = 0; off < buf.length; off += CHUNK){
                    var part = buf.subarray(off, Math.min(off + CHUNK, buf.length));
                    if (!bridge.downloadChunk(bytesToB64(part))){
                      throw new Error("downloadChunk gagal");
                    }
                    await tick();
                  }
                  bridge.downloadFinish();
                } catch (e) {
                  try { bridge.downloadAbort(); } catch (ignored) {}
                  throw e;
                }
              }
              window.__gpDownloadBlob = function(url, name){
                fetch(url).then(function(r){ return r.blob(); })
                  .then(function(blob){ return sendDownload(blob, name); })
                  .catch(function(){ try { bridge.downloadAbort(); } catch (e) {} });
              };
              document.addEventListener("click", function(e){
                var a = e.target && e.target.closest ? e.target.closest("a[download]") : null;
                if (!a) return;
                var href = a.getAttribute("href") || "";
                if (href.indexOf("blob:") !== 0) return;
                e.preventDefault();
                e.stopPropagation();
                window.__gpDownloadBlob(href, a.getAttribute("download") || "unduhan");
              }, true);

              /* ---------- gambar dari share intent ---------- */
              var deliveringShares = false;
              window.__gpDeliverShares = async function(){
                if (deliveringShares) return;
                var meta;
                try { meta = JSON.parse(bridge.shareMeta()); } catch (e) { return; }
                if (!meta || !meta.length) return;
                var app = document.getElementById("app");
                var lock = document.getElementById("lockScreen");
                if (!app || app.classList.contains("hidden")) return; // masih terkunci
                if (lock && !lock.classList.contains("hidden")) return;
                var status = document.getElementById("addStatus");
                if (status && status.textContent.indexOf("Menyimpan") === 0) return; // halaman sibuk
                deliveringShares = true;
                try {
                  var files = [];
                  for (var i = 0; i < meta.length; i++){
                    var parts = [];
                    for (var off = 0; off < meta[i].size; off += CHUNK){
                      var len = Math.min(CHUNK, meta[i].size - off);
                      parts.push(b64ToBytes(bridge.shareChunk(i, off, len)));
                      await tick();
                    }
                    files.push(new File(parts, meta[i].name,
                      {type: meta[i].type || "image/jpeg"}));
                  }
                  var clipboardData = null;
                  try {
                    var dt = new DataTransfer();
                    files.forEach(function(f){ dt.items.add(f); });
                    clipboardData = dt;
                  } catch (e) {
                    clipboardData = {files: files};
                  }
                  var ev;
                  try {
                    ev = new ClipboardEvent("paste",
                      {bubbles: true, cancelable: true, clipboardData: clipboardData});
                  } catch (e) {
                    ev = new Event("paste", {bubbles: true, cancelable: true});
                    Object.defineProperty(ev, "clipboardData", {value: clipboardData});
                  }
                  document.body.dispatchEvent(ev);
                  bridge.ackShares();
                } catch (e) {
                  /* pending tetap ditahan native; dicoba lagi saat polling berikut */
                } finally {
                  deliveringShares = false;
                }
              };
            })();
            """;
}
