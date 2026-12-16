# NORA — Notulen Rapat Otomatis

Aplikasi Android untuk membuat notulen rapat otomatis: rekam rapat → suara diubah menjadi teks
**langsung saat rapat berlangsung** → setiap pembicara dipisahkan berdasarkan suaranya dan ditampilkan
dengan ikon orang berwarna (Pembicara 1, Pembicara 2, …), yang namanya bisa diganti.

Semua proses berjalan **offline di HP**: rekaman tidak dikirim ke internet. Internet hanya dibutuhkan
sekali untuk mengunduh model suara.

**Dibuat oleh Hendro Wijayanto** — Instagram [@hendro_wijayanto](https://www.instagram.com/hendro_wijayanto/)

## ⬇️ Unduh APK
**[Unduh NORA.apk (versi terbaru)](https://github.com/hendrowijayanto/notulen-rapat/releases/latest/download/NORA.apk)**

Buka link di atas dari HP Android, lalu pasang (izinkan "Instal dari sumber tidak dikenal").
Riwayat versi ada di tab [Releases](https://github.com/hendrowijayanto/notulen-rapat/releases).
Setiap perubahan di branch `main` otomatis membangun APK baru lewat GitHub Actions.

## Cara pakai
1. Buka NORA → **Pengaturan** → pilih model (Base disarankan; Small paling akurat tetapi lebih berat) →
   **Unduh model** (pakai Wi-Fi, sekali saja).
2. Saat rapat: tekan **Mulai Rekam** dan letakkan HP di tengah meja. Teks muncul beberapa detik setelah
   tiap orang selesai bicara. Rekaman bisa dijeda dan tetap berjalan walau layar mati.
3. Setelah rapat: tekan tombol merah. Hasil langsung tersimpan. Untuk pemisahan pembicara yang lebih rapi,
   pilih **Proses ulang** dan isi jumlah pembicara bila tahu.
4. Ketuk ikon atau nama pembicara untuk mengganti nama (nama yang sama = digabung). Ketuk teks untuk
   mengoreksi atau memindahkannya ke pembicara lain. Tombol ▶ memutar potongan suara ucapan itu.
5. **Bagikan** notulen sebagai `.txt` (WhatsApp, email, Drive), atau **Salin teks**.

## Teknologi
- Kotlin + Jetpack Compose (Android 8.0 ke atas)
- [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) v2.0.4
  - Transkripsi langsung: Silero VAD + Whisper + pencocokan sidik suara (3D-Speaker ERes2Net)
  - Proses penuh: pyannote segmentation 3.0 + 3D-Speaker, per blok 20 menit yang disatukan
    dengan pencocokan sidik suara, lalu Whisper (tiny/base/small, int8)

## Build sendiri
Ikuti `.github/workflows/build-apk.yml`: unduh `jniLibs` sherpa-onnx ke `app/src/main/jniLibs`,
lalu jalankan `./gradlew assembleRelease`.
