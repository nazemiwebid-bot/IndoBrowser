# IndoBrowser 2.0 (Android Native Browser + Terjemahan Indonesia)

Aplikasi browser Android asli (Kotlin + WebView + Material 3) lengkap dengan menu bergaya Chrome dan fitur **terjemahan halaman web ke Bahasa Indonesia**.

## Fitur Lengkap
- **Navigasi Cepat**: Kembali, Maju, Bookmark instan, Unduh halaman, dan Muat ulang.
- **Multi-Tab & Tab Samaran**: Tab baru, Tab Samaran baru (tanpa menyimpan histori/cookie), serta **Grup Tab**.
- **Histori & Hapus Data Penjelajahan**: Catatan riwayat lengkap serta pembersihan selektif (histori, cookie, cache).
- **Kontrol Situs**: Pengaturan JavaScript, Mode Situs Desktop, Cookie, dan Pemblokir Pop-up.
- **Download, Bookmark & Tab Terbaru**: Pengelola unduhan sistem Android, daftar bookmark, serta pemulihan tab yang baru ditutup.
- **Bagikan & Cari di Halaman**: Bagikan tautan ke aplikasi lain dan bilah pencarian teks di halaman (`1/N`).
- **Terjemahkan ke Indonesia**: Terjemahan *on-device* otomatis menggunakan Google ML Kit + fallback Google Translate Web.
- **Mode Baca & Pintasan**: Tampilan artikel bebas gangguan serta pembuatan pintasan situs ke layar utama Android.

## Cara Membuka di Android Studio
1. Ekstrak `IndoBrowser-Android.zip`.
2. Buka Android Studio lalu pilih **Open** pada folder `IndoBrowser`.
3. Tunggu Gradle sinkronisasi selesai, lalu klik **Run**.

## Cara Merakit APK Rilis di GitHub
1. Unggah isi folder `IndoBrowser` ke repositori GitHub Anda (pastikan folder `.github/workflows/` ikut terunggah).
2. Buka tab **Actions** di GitHub, lalu jalankan workflow **Build Release APK** (otomatis berjalan saat `push` ke `main`/`master` atau klik **Run workflow**).
3. Setelah selesai, unduh file **IndoBrowser-Release-APK** dari bagian **Artifacts**.
