# PadControl

Kendali **Redmi Note 7** (layar mati, bootloader UBL, sudah root Magisk) dari
**Redmi Pad** lewat WiFi — konsep seperti scrcpy, tapi antar-Android.

Satu APK, dua peran:
- **HOST** → dipasang di Redmi Note 7 (yang dikendalikan).
- **CONTROLLER** → dipasang di Redmi Pad (pengendali).

## Kenapa butuh root di sisi Host
Layar RN7 mati → `MediaProjection` (izin rekam layar) tak bisa di-tap, dan MIUI
memblokir injeksi input untuk app biasa. Jadi Host menjalankan agent **sebagai
root** (`su` + `app_process`, memakai APK ini sebagai classpath). Sebagai uid 0,
agent meng-inject input lewat `InputManager` langsung — lolos dari blokir MIUI
(trik yang sama dengan scrcpy mode root). Tangkap layar pakai `screencap`.

## Build (otomatis di cloud — laptop tak dipakai)
Repo ini punya **GitHub Actions**. Tiap push ke `main`, Actions mem-build APK.
Ambil hasilnya: tab **Actions** → run terbaru → **Artifacts** → `PadControl-debug-apk`.

## Pakai
1. Install APK di **kedua** perangkat (`adb install app-debug.apk`, atau kirim ke Pad).
2. Di **Redmi Note 7**: buka PadControl → tombol **HOST**. Beri izin root (Magisk)
   kalau diminta. Notifikasi akan menampilkan IP-nya.
3. Cari IP RN7 bila perlu: `adb shell ip addr show wlan0`.
4. Di **Redmi Pad**: buka PadControl → **CONTROLLER** → isi IP RN7 → **Connect**.
   Layar RN7 muncul, bisa tap/geser + tombol Back/Home/Recent/Power.

> Alternatif cepat: dari browser apa pun buka `http://<ip-rn7>:1717/` — Host juga
> melayani halaman kontrol web.

## Roadmap
- v1 (ini): tangkap layar via screenshot (~5–15 fps), inject via InputManager root.
- v2: ganti ke stream **H264** (`screenrecord`) + render `MediaCodec` di Controller
  → mulus seperti scrcpy. Auto-start Host via Magisk `service.d`.

## Agent yang berdiri sendiri
`Agent` bisa juga dijalankan tanpa app:
```
adb push <apk> /data/local/tmp/pc.apk
adb shell su -c "CLASSPATH=/data/local/tmp/pc.apk app_process /system/bin com.pad.control.Agent"
```
