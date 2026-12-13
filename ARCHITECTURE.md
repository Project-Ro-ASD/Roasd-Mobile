# Roasd-Mobile Mimari ve Ortak Protokol Sözleşmesi

Fedora (Wayland / PipeWire / firewalld) + Samsung Galaxy S24 FE (Android 14+, Native Kotlin + Jetpack Compose) için sıfır dış maliyetli, masaüstü bağımsız 20 modüllü mobil entegrasyon ekosistemi.

## 1. Dizin Yapısı
- `desktop-daemon/` — Rust Workspace (`roasd` arka plan servisi + 20 modül)
  - `crates/roasd-proto/` — Ortak wire protokolü, Ed25519/TLS kimlik, `RoasdModule` trait'i, 20 modülün `Payload` tipleri
  - `crates/roasd-transport/` — Modül 01 (Wi-Fi/BT/USB-ADB Çoklu Taşıyıcı) & Modül 20 (`firewalld` Teşhis, QR/TLS 1.3 Eşleştirme)
  - `crates/roasd-transfer/` — Modül 02 (Resumable Dosya), 03 (Drop Zone Senkron), 04 (WebDAV/FUSE), 05 (Zengin Pano + Gizlilik)
  - `crates/roasd-media/` — Modül 06 (Ekran/Uygulama Yansıtma), 07 (Sanal Webcam), 08 (Ses Köprüsü), 09 (PipeWire Mikser), 10 (Wayland Touchpad & Jiroskop), 11 (Makro Deck & Sistem Monitörü)
  - `crates/roasd-smart/` — Modül 12 (DND & Bildirim Arşivi), 13 (2FA/OTP Yakalayıcı), 14 (BLE RSSI & Biyometrik Kilit), 15 (Pil/Termal/%80 Koruma), 16 (Localhost Tünelleme), 17 (Handoff & Okuma Kuyruğu), 18 (OCR/QR -> Aktif Pencere), 19 (Olay-Eylem Otomasyon Motoru)
  - `crates/roasd-daemon/` — Ana `roasd` binary, tüm 20 modülü bağlayan orkestratör, yerel REST/WebSocket API sunucusu, gömülü UI sunumu
- `desktop-ui/` — Masaüstü Bağımsız Kontrol Paneli (Vite + TypeScript + Tauri v2 uyumlu + `roasd-daemon` yerleşik Web UI)
- `android-app/` — Samsung Galaxy S24 FE Native Kotlin + Jetpack Compose (Material 3, API 29-34)
- `scripts/` & `docs/` — Fedora VM kurulum scripti, `systemd` servisi, VirtualBox Bridged/USB rehberi

## 2. Sabit Yerel Port ve Protokol Sözleşmesi
| Kanal | Protokol | Port | Açıklama |
|---|---|---|---|
| Keşif (Discovery) | UDP Broadcast / mDNS (`_roasd._tcp.local.`) | `47890` | Cihaz yayını ve keşif |
| Ana Kontrol & Veri | TLS 1.3 over TCP (4-byte BE length + JSON/Binary Frame) | `47891` | Şifreli kontrol, dosya, pano, bildirim |
| Masaüstü UI & Yerel API | HTTP + WebSocket (`127.0.0.1`) | `47892` | Desktop UI ve CLI kontrol kanalı |
| Canlı Dosya Sistemi | Yerel WebDAV over HTTP/TLS | `47893` | Modül 04 SAF/WebDAV köprüsü |
| Medya Akışı (Ekran) | TCP/UDP H.264/H.265 | `47894` | Modül 06 Ekran & Uygulama Yansıtma |
| Sanal Webcam | UDP/TCP MJPEG/H.264 | `47895` | Modül 07 S24 FE Camera2 -> v4l2loopback |
| Gerçek Zamanlı Ses | UDP Opus (20ms frame) | `47896` | Modül 08 Çift Yönlü PipeWire Ses Köprüsü |
| USB Fallback | ADB Reverse (`adb reverse tcp:47891 tcp:47891`) | `47891` | Modül 01 Kablolu otomatik yedek |

## 3. 20 Modül Kimlik Haritası (`ModuleId`)
- `M01`: `MultiTransport` — Wi-Fi ↔ Bluetooth RFCOMM ↔ USB-ADB Fallback
- `M02`: `ResumableTransfer` — Kaldığı Yerden Devam Eden Chunked + SHA-256 Dosya Aktarımı
- `M03`: `DropZoneSync` — Çift Yönlü Anlık Klasör Senkronizasyonu
- `M04`: `LiveFilesystem` — SAF + Yerel WebDAV/FUSE Canlı Dosya Bağlama
- `M05`: `SmartClipboard` — Görsel + Metin + 20 Geçmiş + Şifre Gizlilik Filtresi
- `M06`: `ScreenMirror` — Düşük Gecikmeli Ekran & Tek Uygulama Yansıtma (DeX Benzeri)
- `M07`: `VirtualWebcam` — S24 FE Kamera -> Fedora `v4l2loopback` Sanal Webcam
- `M08`: `AudioBridge` — Çift Yönlü Opus Ses Köprüsü (Mikrofon / Hoparlör)
- `M09`: `PipeWireMixer` — Uygulama Bazlı PipeWire Ses Mikseri
- `M10`: `WaylandInput` — Wayland Multi-Touch Touchpad & Jiroskop Sunum İşaretçisi
- `M11`: `MacroDeckMonitor` — Dokunmatik Makro Deck & Canlı Fedora Sistem Monitörü
- `M12`: `SmartNotifications` — Çift Yönlü DND & Görselli Bildirim Arşivi
- `M13`: `OtpCapture` — Operatörsüz 2FA/OTP Yakalayıcı + 60sn Pano İmha
- `M14`: `BleProximityLock` — BLE RSSI Yakınlık + Biyometrik Onaylı Kilit/Kilit Açma
- `M15`: `BatteryThermal` — Çift Yönlü Pil/Termal/mA İzleme & %80 Şarj Koruma
- `M16`: `LocalhostTunnel` — Tek Tıkla Localhost Port Paylaşımı + QR
- `M17`: `SmartHandoff` — Zaman Damgalı Devam Et & Çevrimdışı Okuma Kuyruğu
- `M18`: `OfflineOcrQr` — On-Device OCR & QR -> Doğrudan Fedora Aktif Pencereye Yazma
- `M19`: `AutomationEngine` — Yerel Olay-Eylem Motoru (Çağrıda Audio Ducking vb.)
- `M20`: `SecurityDiagnostics` — Otomatik `firewalld` Teşhis & QR TLS 1.3/Ed25519 Eşleştirme
