# ⚡ NSHUB Mobile (`v1.2.0`)

Bot farming **Ninja Saga** mandiri di Android & Cloud VPS 24 jam — **tanpa PC, tanpa root, tanpa server eksternal**, langsung jalan di atas game lewat Floating HUD & Accessibility Auto-Tap.

## Fitur Utama

- **Tahan Cloud VPS & Semua Resolusi Layar (`480×288` 45ms loop)** — auto-crop blackbar `5:3` anti-kepotong di `16:9` Cloud VPS, deteksi **`Level Up!`** 3-lapis (template 3-skala + lingkaran centang hijau + OCR `Level Up` & `Next level XP`), serta anti-salah-deteksi tooltip putih.
- **Semua Misi + Hunting House + Eudemon Garden + Event Boss + Exam Mini-Game** — mendukung Grade S/A/B/C, **Misi Custom (OCR judul)**, Hunting House, Eudemon Garden (pilih boss + pindah halaman), Event Boss, dan Exam Mini-Game (Red Orb / Target cepat + solver pipa).
- **Auto-Recruit 2 Teman (`0/2 → 2/2`)** — mode **Smart** (`Lv ≤ karakter` tertinggi dulu) & **Manual** (nama teman), auto-tutup popup recruit.
- **Auto-Claim Popup Harian Desa** — deteksi & klik otomatis tombol hijau Claim/OK/Get All, tombol merah SPIN Daily Login, dan tombol `X` merah modal penghalang.
- **Live Level, XP & Target-Level ETA + Self-Learning Brain ROI** — membaca HUD `Lv` & `XP/MaxXP` secara offline memakai ML Kit OCR (kurva XP akurat Lv 1–100 termasuk anchor Lv 80, Lv 84, Lv 85), simpan benchmark ROI XP/jam & Gold/jam lokal di `nshub_brain.json`.
- **Targeting Prioritas Musuh & Script Combat Bahasa Natural (`.md` ala PC)** — fokus Boss Jounin dulu di Combat 3, Finisher Attack biasa, Talent Ring (`T1..T8`), scope Charge per-Combat, Custom C1–2 vs C3+, dan editor aturan bebas Bahasa Indonesia/Inggris (preset `Level 80/70/60 ala Edgar`, `Boss Burst`, `Hemat CP`).
- **Fleet Mode + Auto-Reconnect & Watchdog 3-Level** — rotasi otomatis Slot Karakter `1..6` tiap X misi selesai, auto-reconnect popup disconnect, dan auto-relaunch game saat freeze.
- **Notifikasi & Kontrol Discord Penuh dari HP/VPS** — Webhook embed + lampiran screenshot JPEG, **`!panel`** tombol interaktif via Gateway WebSocket, **`!live`** auto-refresh screenshot 8 detik, plus `!status`, `!ss`, `!roi`, `!brain`, `!on`, `!off`, `!mission`, `!recruit`, `!fleet`, `!dim`, `!target`, `!reconnect`, `!stop`.
- **Auto-Check & 1-Tap In-App GitHub Updater** — otomatis cek versi baru saat aplikasi dibuka + tombol **`🔄 Update`** 1-klik.
