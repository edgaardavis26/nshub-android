# ⚡ NSHUB Mobile (`v1.1.0`)

Bot farming **Ninja Saga** mandiri di Android — **tanpa PC, tanpa root, tanpa server eksternal**, langsung jalan di atas game lewat Floating HUD & Accessibility Auto-Tap.

## Fitur Utama

- **Ultra-Fast Vision 480×288 (45ms loop)** — auto-crop blackbar `5:3` (mode Mobile) & dukungan mode Desktop stretch, NCC multi-scale cepat + Village guard anti salah klik Academy.
- **Google ML Kit OCR Offline** — mendukung semua misi bawaan (Lv 25–78) + **Misi Custom** berdasarkan judul OCR, anti-bablas *"This is the last page."*, dan Auto-Select Character 2-tahap (Slot 1–6).
- **Auto-Recruit 2 Teman (`0/2 → 2/2`)** — mode **Smart** (otomatis pilih teman dengan level ≤ karakter tertinggi dulu) & mode **Manual** (berdasarkan nama teman), lengkap dengan auto-tutup popup recruit.
- **Live Level, XP & Target-Level ETA di Floating HUD** — membaca HUD `Lv` & `XP/MaxXP` secara offline memakai ML Kit OCR dengan kurva XP akurat Lv 1–100 (termasuk anchor Lv 80 & Lv 84), plus Auto-Stop saat mencapai Target Level.
- **Targeting Prioritas Musuh & Preset Combat Pintar** — deteksi 1–3 bar HP musuh, **fokus Boss Jounin dulu di Combat 3** (`AUTO_SMART` / `BOSS_FIRST`), **Finisher Basic Attack** saat HP musuh rendah, dukungan **Talent Ring (`T1..T8`)**, scope **Auto-Charge per-Combat**, dan rotasi **Custom C1–2 vs C3+** terpisah.
- **Auto-Reconnect & 3-Level Anti-Stuck Watchdog** — deteksi popup disconnect/session expired/Play Now, auto-tutup modal penghalang, dan auto-relaunch game jika layar freeze total.
- **Notifikasi & Kontrol Discord Langsung dari HP** — kirim laporan berkala tiap X misi, Level Up, dan peringatan Stuck (lengkap dengan screenshot layar HP), serta kontrol jarak jauh via chat Discord (`!status`, `!ss`, `!on`, `!off`, `!mission`, `!recruit`, `!dim`, `!target`, `!reconnect`, `!stop`).
- **1-Tap In-App GitHub Releases Updater** — tekan tombol **`🔄 Update`** di aplikasi untuk cek, unduh, dan pasang APK rilis terbaru langsung dari GitHub Releases.

## Build & Test Lokal

```bash
./gradlew testDebugUnitTest assembleDebug --no-daemon
```

APK hasil build berada di `app/build/outputs/apk/debug/app-debug.apk`.
Setiap tag `v*` yang di-push otomatis dibuild, dites, dan dipublikasikan oleh [release-apk.yml](.github/workflows/release-apk.yml).
