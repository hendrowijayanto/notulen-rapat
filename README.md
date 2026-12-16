# Notulen Rapat

Aplikasi Android untuk membuat notulen rapat otomatis: rekam rapat → suara diubah menjadi teks →
setiap pembicara dipisahkan berdasarkan suaranya dan ditampilkan dengan ikon orang berwarna
(Pembicara 1, Pembicara 2, …), yang namanya bisa diganti.

Semua proses berjalan **offline di HP** (tidak ada audio yang dikirim ke internet). Internet hanya
dibutuhkan sekali untuk mengunduh model suara.

## Unduh APK
Buka tab **Releases** di repo ini, lalu unduh file `NotulenRapat-v1.0.x.apk` terbaru.
Setiap push ke branch `main` otomatis membangun APK baru lewat GitHub Actions.

## Cara pakai
1. Buka aplikasi → **Pengaturan** → pilih model (Base disarankan; Small paling akurat) → **Unduh model** (pakai Wi-Fi).
2. Saat rapat: tekan **Mulai Rekam**, letakkan HP di tengah meja. Bisa dijeda; tetap merekam walau layar mati.
3. Selesai rapat: tekan tombol merah, lalu **Proses jadi teks**. Isi jumlah pembicara bila tahu (lebih akurat).
4. Ketuk nama/ikon pembicara untuk mengganti nama (nama yang sama = digabung). Ketuk teks untuk mengoreksi
   atau memindah ke pembicara lain. Tombol ▶ memutar potongan audio ucapan itu.
5. **Bagikan** untuk mengirim notulen `.txt` (WhatsApp, email, Drive), atau **Salin teks**.

## Teknologi
- Kotlin + Jetpack Compose (minSdk 26 / Android 8.0)
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) v2.0.4:
  - Pengenal ucapan: OpenAI Whisper (tiny/base/small, int8)
  - Pemisah pembicara: pyannote segmentation 3.0 + 3D-Speaker ERes2Net, diproses per blok 20 menit
    lalu disatukan dengan pencocokan sidik suara, sehingga rapat panjang tetap muat di memori.

## Build sendiri
Jalankan langkah di `.github/workflows/build-apk.yml`: unduh `jniLibs` sherpa-onnx ke `app/src/main/jniLibs`,
lalu `./gradlew assembleRelease`.

Kunci penanda tangan APK ada di `keystore/notulen.jks` (sandi default di `app/build.gradle.kts`) agar setiap
versi baru bisa dipasang menimpa versi lama tanpa kehilangan data.
