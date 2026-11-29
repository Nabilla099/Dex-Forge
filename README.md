# DexForge

Aplikasi Android untuk memeriksa dan memodifikasi berkas APK, dengan fokus pada `classes.dex`.
Mendukung Android 6.0 (API 23) ke atas, termasuk perangkat 32-bit.

## Persyaratan
- Android 6.0+
- Untuk membangun dari sumber: JDK 17 dan Gradle 8.2 (sudah disiapkan di workflow)

## Build lewat GitHub Actions
1. Unggah proyek ke repositori GitHub (ubah `_gitignore` menjadi `.gitignore`).
2. Buka tab **Actions**; workflow *Build DexForge APK* berjalan otomatis saat push atau lewat *Run workflow*.
3. Unduh artifact `DexForge-apk` untuk mendapatkan berkas APK.

## Penandatanganan
Workflow membuat kunci penandatangan secara otomatis. Untuk tanda tangan yang konsisten antar build,
simpan berkas kunci yang dihasilkan di `app/src/main/assets/` ke repositori.

## Deteksi pembelian dalam aplikasi, pembayaran, dan iklan
Aplikasi menandai (bukan mengubah) bagian APK dan kode yang disassembly yang menyinggung
pembelian dalam aplikasi/langganan, gateway pembayaran, atau SDK iklan, sebagai informasi untuk pengguna.
Deteksi ini bersifat heuristik dan tidak menjamin kelengkapan pada kode yang diobfuskasi.

## Penggunaan yang bertanggung jawab
Gunakan hanya pada aplikasi milik Anda sendiri atau yang Anda berwenang memodifikasinya
(pengembangan, pengujian, riset keamanan, localization, dan debugging).
Pengguna bertanggung jawab atas kepatuhan terhadap hukum dan ketentuan layanan yang berlaku.

## Lisensi
Tentukan lisensi proyek sesuai kebutuhan Anda.
