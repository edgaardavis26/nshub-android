# NSHUB Mobile (Android Standalone Bot)

Bot auto-farming **Ninja Saga Android** yang berjalan 100% mandiri di HP Android tanpa PC dan tanpa root.

## Fitur Utama
- **Auto-Crop Blackbar 5:3 (Mode Mobile)** — mendeteksi area kanvas Ninja Saga secara otomatis (tahan terhadap punch-hole camera, blackbar kiri/kanan, dan tombol drawer pinggir).
- **Offline ML Kit OCR** — membaca judul misi font Roboto Android langsung di HP (mendukung semua misi bawaan Lv 25–78 + **Misi Custom** berdasarkan judul di Grade S/A/B/C, serta deteksi `"This is the last page."` / `7/7`).
- **Battle Cepat & Anti-Macet** — mendukung preset **Level 80 / 70 / 60 ala Edgar**, **Default Cepat**, dan **Custom Urutan Slot**; mendeteksi slot nonaktif/kurang CP, auto-skip slot macet, penjaga anti salah masuk Sage Mode, dan auto-tutup tooltip deskripsi jutsu putih.
- **Floating HUD Overlay** — panel kecil yang bisa digeser ke area blackbar, minimize ke tombol `⚡ NS`, *Keep Screen On*, dan mode **🌙 redupkan layar** untuk hemat baterai.
- **1-Tap Auto-Update di Aplikasi** — tekan **`🔄 Update`** di pojok kanan atas aplikasi untuk mengunduh & memasang APK terbaru langsung dari **GitHub Releases**.

## Rilis Versi Baru (Otomatis via GitHub Actions)
Setiap kali tag versi baru di-push (contoh: `git tag v1.0.2 && git push origin v1.0.2`), GitHub Actions otomatis menjalankan unit test, mem-build APK bertanda tangan konsisten, dan menerbitkannya di **GitHub Releases** agar tombol **`🔄 Update`** di HP langsung mendeteksinya.
