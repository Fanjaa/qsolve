# QSolve

Aplikasi asisten kuis otomatis berbasis overlay untuk Android (Kotlin + Jetpack Compose Material 3). QSolve membaca pertanyaan dan pilihan jawaban di layar secara dinamis, mengirimkannya ke AI dengan latensi rendah, menampilkan huruf jawaban di floating pill, dan mengetuk opsi jawaban yang benar secara otomatis.

Project ini berjalan sepenuhnya di sisi aplikasi Android (standalone, tanpa backend/server tambahan).

## Fitur Utama

- **Pembacaan Layar 2 Lapis (Tanpa Koordinat Paten):**
  - **Lapis 1 (Utama):** `AccessibilityService` membaca teks dan posisi `Rect` tombol secara dinamis dari UI tree.
  - **Lapis 2 (Cadangan):** `MediaProjection` + Google ML Kit Text Recognition v2 untuk soal berbasis gambar, Canvas, atau WebView tertentu.
- **Mode Otomatis & Manual:**
  - **Otomatis:** Mendeteksi soal baru secara otomatis (termasuk auto-watcher untuk transisi di halaman yang sama) dengan filter timer dan anti-duplikat hash SHA-256 + kemiripan teks.
  - **Manual (Tombol Scan):** Hanya membaca layar dan memanggil AI saat tombol Scan di floating pill ditekan.
- **Multi-Provider AI & Auto-Fallback:**
  - Mendukung **Google Gemini**, **Groq**, **OpenRouter**, dan **OpenAI**.
  - Otomatis berpindah ke model cadangan jika terkena limit (`429`), tidak tersedia (`404`), atau padat (`503`).
- **Multi-Key Bernama & Terenkripsi:**
  - Simpan banyak API Key per provider dengan nama khusus (misal `Akun Utama`, `Cadangan`) menggunakan `EncryptedSharedPreferences` (`AES-256-GCM` via Android Keystore).
- **Keamanan & Privasi:**
  - Package whitelist (hanya aktif membaca layar pada aplikasi target yang dipilih).
  - Mengabaikan seluruh input sensitif (`isPassword`).
  - HTTPS ketat (`usesCleartextTraffic="false"`), `allowBackup="false"`, dan R8/ProGuard minification pada build release.

## Cara Pakai (APK)

1. Unduh file APK terbaru dari halaman [Releases](https://github.com/Fanjaa/qsolve/releases/tag/v1.0.0) (`QSolve-release.apk`).
2. Install APK di perangkat Android (minimal Android 8.0 / API 26).
3. Buka **QSolve**, pilih **Provider AI**, lalu tambahkan API Key Anda dan tekan **Test Koneksi**.
4. Aktifkan izin **Accessibility Service** (*QSolve Screen Reader*) dan **Display Over Other Apps** (serta **Screen Capture** jika butuh cadangan OCR).
   - Catatan untuk Android 13+: jika opsi Accessibility terkunci (*Restricted setting*), buka **Settings > Apps > QSolve > ikon titik tiga (pojok kanan atas) > Allow restricted settings**.
5. Pilih **Aplikasi Target**, pilih mode **Otomatis** atau **Manual**, lalu tekan **Mulai Overlay**.

## Build dari Source

1. Buka folder project di **Android Studio** (JDK 17, Android SDK 35).
2. Jalankan Gradle Sync, lalu tekan **Run** untuk build Debug atau gunakan terminal:
   ```bash
   ./gradlew assembleDebug
   ./gradlew assembleRelease
   ```

## Struktur Singkat

```text
app/src/main/java/com/fanja/solvequiz/
├── data/       # Model data, StateBus, dan penyimpanan terenkripsi (SecurePrefs)
├── network/    # Klien HTTP/2 multi-provider AI dengan fallback model (AiClient)
├── ocr/        # Screen capture MediaProjection + ML Kit OCR (ScreenCaptureManager)
├── parser/     # Ekstraksi soal, opsi A-F, filter timer/noise, dan matching jawaban
├── service/    # QuizAccessibilityService dan floating pill OverlayService
└── ui/         # Antarmuka Jetpack Compose Material 3
```
