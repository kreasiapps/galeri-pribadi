# Galeri Pribadi Android (APK v1.0.1)

Wrapper WebView offline untuk Galeri Pribadi: galeri foto terenkripsi
AES-GCM ber-PIN (PIN awal `123456`, segera ganti), sama persis dengan
versi web di https://kreasiapps.github.io/rahasia/ — file halamannya
disalin apa adanya ke `app/src/main/assets/index.html` dan disajikan
dari origin `https://appassets.androidplatform.net` agar WebCrypto dan
IndexedDB berfungsi sebagai secure context.

- applicationId: `com.kreasiapps.galeripribadi`
- versionCode 2, versionName `1.0.1`, minSdk 23, targetSdk 34
- Java murni, tanpa AndroidX/Kotlin/dependensi apa pun.
- Satu-satunya izin: `INTERNET` (untuk tambah foto dari URL).
  Tidak ada izin storage/kamera; file dipilih lewat pemilih sistem.

## Fitur native di sekeliling halaman

- Tambah foto dari URL, clipboard, upload banyak file, dan **Bagikan**
  gambar dari aplikasi lain (share intent `image/*`, satu/banyak).
  Gambar bagikan ditahan native dan baru diteruskan ke halaman sesudah
  galeri dibuka kuncinya — tidak pernah disimpan diam-diam saat terkunci.
- Deteksi gambar clipboard (pill "ketuk untuk simpan") dan menu
  Dari Clipboard lewat jembatan native; clipboard hanya dibaca saat
  aplikasi di latar depan.
- Cadangkan (JSON terenkripsi) dan Unduh foto asli disimpan lewat
  pemilih dokumen sistem (`ACTION_CREATE_DOCUMENT`), pengguna yang
  memilih lokasi/namanya.
- Tombol Back menutup viewer/sheet/modal/menu/pencarian/mode Pilih
  di halaman dulu, baru keluar aplikasi.
- `allowBackup=false`: data terenkripsi tidak ikut backup cloud.

## Data terpisah dari versi web

Foto di APK tersimpan di penyimpanan WebView aplikasi ini, **terpisah**
dari galeri web (per origin/per browser). Memindahkan foto antara web
dan APK: pakai **Cadangkan** di tempat lama, lalu **Pulihkan** di
tempat baru (PIN mengikuti PIN saat cadangan dibuat). Lupa PIN =
foto tidak bisa dipulihkan.

## Cara build

Butuh JDK 17 dan Android SDK (platform 34, build-tools 34+):

```bash
export JAVA_HOME=/path/ke/jdk17
export ANDROID_HOME=/path/ke/android-sdk
./gradlew :app:assembleDebug
# hasil: app/build/outputs/apk/debug/app-debug.apk
```

Di mesin Muse, toolchain lokal + Maven offline dipakai:

```bash
export JAVA_HOME=~/workspace/android-toolchain/jdk17
export ANDROID_HOME=~/workspace/android-toolchain/sdk
export GRADLE_USER_HOME=~/workspace/android-toolchain/gradle-home
./gradlew --offline --no-daemon \
  -I ~/workspace/android-toolchain/local-maven.init.gradle \
  :app:assembleDebug
```

## Catatan tanda tangan

APK v1.0.1 ditandatangani **kunci debug** bawaan Android SDK. Itu cukup
untuk dipasang manual (sideload), tetapi:

- Update berikutnya harus ditandatangani kunci yang sama agar bisa
  menimpa instalasi lama tanpa menghapus data. Kunci debug berbeda
  mesin = tanda tangan berbeda = update ditolak; jalan keluarnya
  uninstall dulu (data galeri ikut hilang kecuali sudah Cadangkan).
- Untuk rilis jangka panjang, buat keystore rilis sendiri, simpan
  aman di luar repo, dan pakai kunci itu konsisten untuk semua versi
  berikutnya. Beralih dari debug ke kunci rilis juga memaksa
  uninstall sekali — lakukan sebelum galeri terisi banyak, atau
  Cadangkan dulu lalu Pulihkan sesudah pasang ulang.
