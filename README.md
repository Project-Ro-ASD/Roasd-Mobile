# Roasd-Mobile

**Fedora Linux (Wayland / PipeWire / `firewalld`)** ve **Samsung Galaxy S24 FE (Android 14+, Native Kotlin + Jetpack Compose)** için **sıfır dış maliyetli, bulutsuz, masaüstü bağımsız (DE-agnostic) 20 modüllü** yerel mobil entegrasyon ekosistemi.

Roasd-Mobile; KDE Connect, GSConnect ve ücretli/bulut bağımlı telefon bağlantı araçlarının Wayland, PipeWire, SELinux/`firewalld` ve Samsung One UI üzerinde yarattığı kopma, gizlilik ve işlev eksikliklerini tek bir yüksek performanslı **Rust daemon** (`roasd-daemon`), **masaüstü bağımsız kontrol paneli** (`desktop-ui`) ve **native Kotlin Android uygulaması** (`android-app`) ile çözer.

---

## Öne Çıkan İlkeler

- **Sıfır Dış Maliyet & Sıfır Bulut:** Ücretli sunucu, SMS/operatör ücreti, üçüncü parti bulut API'si veya abonelik yok. Her şey yerel LAN, USB-C (ADB) ve Bluetooth üzerinden çalışır.
- **Masaüstü Bağımsız (GNOME / KDE / Hyprland / Sway):** GNOME eklenti sürüm kırılmalarına veya KDE kütüphane bağımlılıklarına mahkûm olmadan `http://127.0.0.1:47892` yerel Web UI veya Tauri v2 penceresi ile her Fedora ortamında aynı çalışır.
- **Çoklu Taşıyıcı Dayanıklılığı:** Wi-Fi LAN koptuğunda veya kurumsal/VM ağında kısıtlandığında tek komutla USB-C ADB (`47891`) veya Bluetooth RFCOMM yedeğine geçer.
- **Önce Gizlilik & Güvenlik:** Ed25519 kimlik doğrulaması + TLS 1.3 şifreleme, loopback-only (`127.0.0.1:47892`) kontrol API'si, şifre yöneticisi pano filtresi ve 60 saniyede otomatik OTP pano imhası.

---

## 20 Modül Karşılaştırma Matrisi (KDE Connect / GSConnect vs Roasd-Mobile)

| # | Modül (`ModuleId`) | KDE Connect / GSConnect Eksikliği veya Sorunu | Roasd-Mobile Sıfır Maliyetli Çözümü | Port / Katman |
|---|---|---|---|---|
| **M01** | `MultiTransport` — Çoklu Taşıyıcı Fallback | Yalnızca Wi-Fi'a bağımlıdır; kurumsal Wi-Fi veya VM NAT'ta tamamen kopar | Otomatik **Wi-Fi LAN ↔ USB-C ADB (`adb reverse`) ↔ Bluetooth RFCOMM** geçişi + canlı RTT/jitter izleme | `47890/udp`, `47891/tcp`, ADB, BT |
| **M02** | `ResumableTransfer` — Kaldığı Yerden Dosya Aktarımı | Büyük dosya veya klasör aktarımı kesilince sıfırdan başlar, klasör ağacı kaybolur | `.roasd.part` offset kaydıyla kaldığı yerden devam eden parçalı aktarım + **SHA-256** doğrulama + klasör hiyerarşisi | `47891/tcp` |
| **M03** | `DropZoneSync` — Çift Yönlü Drop Zone Senkron | Ekran görüntüsü ve çalışma klasörleri için anlık çift yönlü senkronizasyon yok | `~/RoasdDrop` & `~/Pictures/RoasdScreenshots` ↔ S24 FE `notify`/`FileObserver` anlık senkron + döngü bastırma | `47891/tcp` |
| **M04** | `LiveFilesystem` — Canlı Dosya Sistemi Bağlama | SFTP bağlantısı Android uyku modunda sıkça donar ve kopar | Android **SAF** tabanlı yerel yüksek hızlı **WebDAV/FUSE** sunucusu (`gio mount dav://...`) — GNOME Files & Dolphin uyumlu | `47893/tcp` |
| **M05** | `SmartClipboard` — Zengin Pano & Gizlilik Filtresi | Yalnızca düz metin; şifre yöneticisi parolalarını kontrolsüzce ağa sızdırır | Metin + PNG/JPEG görsel senkronu, 20 öğelik geçmiş, Android `EXTRA_IS_SENSITIVE` ve KeePassXC/Bitwarden **şifre filtresi** | `47891/tcp`, `wl-clipboard` |
| **M06** | `ScreenMirror` — Ekran & Tek Uygulama Yansıtma | Ekran veya uygulama yansıtma desteği yok | Düşük gecikmeli H.264/H.265 tam ekran ve **DeX benzeri tek uygulama** sanal ekran yansıtma (`MediaProjection` + `scrcpy` köprüsü) | `47894/tcp` |
| **M07** | `VirtualWebcam` — S24 FE Sanal Webcam | Telefon kamerasını Linux web kamerası olarak kullanma özelliği yok | S24 FE Camera2/CameraX (Geniş/Ultra Geniş/Ön lens + Flaş) → Fedora **`v4l2loopback`** (`/dev/video10`, *"Roasd S24 FE Webcam"*) | `47895/udp`, `/dev/video10` |
| **M08** | `AudioBridge` — Çift Yönlü Opus Ses Köprüsü | Telefonu kablosuz mikrofon veya PC hoparlörü olarak kullanma yok | 20ms düşük gecikmeli **UDP Opus** çift yönlü ses köprüsü (`phone_to_pc_mic`, `pc_to_phone_speaker`, `duplex`) + PipeWire sanal aygıt | `47896/udp`, PipeWire |
| **M09** | `PipeWireMixer` — Uygulama Bazlı Ses Mikseri | Yalnızca genel sistem sesini açıp kapatır | Canlı uygulama bazlı **PipeWire** ses mikseri (Firefox, Spotify, OBS vb. ayrı kaydırıcılar & sessize alma + ducking) | `47891/tcp`, `pactl`/`wpctl` |
| **M10** | `WaylandInput` — Wayland Touchpad & Jiroskop İşaretçi | Wayland çoklu dokunma hareketleri (3 parmak çalışma alanı, pinch-zoom) ve sunum lazeri sınırlı | Çoklu dokunmatik Compose touchpad + S24 FE **jiroskop sunum lazer işaretçisi** + `ydotool`/`wtype`/Portal Wayland girdisi | `47891/tcp`, Wayland |
| **M11** | `MacroDeckMonitor` — Makro Deck & Sistem Monitörü | Sabit basit komut listesi; canlı sistem telemetrisi yok | Özelleştirilebilir dokunmatik **Makro Deck** ızgarası + canlı Fedora CPU / RAM / Disk / Sıcaklık (`sysinfo`) göstergeleri | `47891/tcp`, `sysinfo` |
| **M12** | `SmartNotifications` — Çift Yönlü DND & Bildirim Arşivi | DND iki yönlü senkronize değil; kaçırılan görselli bildirim arşivi yok | GNOME (`gsettings`) & KDE (`dbus`) ↔ S24 FE çift yönlü **DND senkronu**, 200 öğelik görselli arşiv, satır içi yanıt & susturma | `47891/tcp`, `libnotify` |
| **M13** | `OtpCapture` — Operatörsüz 2FA/OTP Yakalayıcı | SMS/2FA kodlarını yakalamaz veya panoda süresiz bırakarak güvenlik açığı oluşturur | Yerel Türkçe/İngilizce regex ile bildirimden 4-8 haneli OTP yakalama → Fedora panosuna aktarma + **60 sn otomatik pano imhası** | `47891/tcp`, `wl-copy` |
| **M14** | `BleProximityLock` — BLE Yakınlık & Biyometrik Kilit | Masadan kalkınca otomatik kilit ve telefon parmak iziyle güvenli kilit açma yok | Histerezisli **BLE RSSI** yakınlık takibi (`loginctl lock-session`) + S24 FE parmak izi (`BiometricPrompt`) ve Ed25519 onaylı kilit açma | BLE + `47891/tcp`, `loginctl` |
| **M15** | `BatteryThermal` — Pil, Termal & %80 Şarj Koruma | Yalnızca telefon pil yüzdesini gösterir | Çift yönlü Fedora + S24 FE pil, **mA akım, mV voltaj, °C sıcaklık** telemetrisi ve **Samsung %80 Pil Koruma** akıllı uyarısı | `47891/tcp`, `/sys/class/power_supply` |
| **M16** | `LocalhostTunnel` — Tek Tıkla Localhost Tünelleme | Geliştiriciler için `localhost:3000/5173/8080` mobil önizleme aracı yok | Tek tıkla async TCP port tüneli + oturum token'lı **QR kod** ile S24 FE tarayıcısında anında yerel proje önizleme | `47891/tcp` + dinamik LAN port |
| **M17** | `SmartHandoff` — Zaman Damgalı Devam Et & Okuma Kuyruğu | Sekme gönderimi yalnızca ham URL açar, video saniyesini koruyamaz ve pencereyi zorla öne fırlatır | Video zaman damgası (`?t=...`) koruyan **Handoff**, rahatsız etmeyen bildirim onayı (`xdg-open`) ve çevrimdışı **Okuma Kuyruğu** | `47891/tcp` |
| **M18** | `OfflineOcrQr` — Çevrimdışı OCR & QR → Aktif Pencere | Kamera ile metin/QR tarayıp PC imlecine yazma özelliği yok | S24 FE üzerinde tamamen çevrimdışı **on-device OCR & QR/Barkod** tarama → doğrudan Fedora aktif penceresine yazma (`wtype`/`ydotool`) | `47891/tcp`, Wayland |
| **M19** | `AutomationEngine` — Yerel Olay-Eylem Otomasyon Motoru | Olay tetiklemeli yerel otomasyon kural motoru yok | JSON kalıcı yerel kural motoru: **S24 FE gelen çağrıda Fedora sesini %15'e kısma (Audio Ducking)**, tam ekranda telefonda DND açma vb. | `47891/tcp`, PipeWire/MPRIS |
| **M20** | `SecurityDiagnostics` — `firewalld` Teşhis & QR Eşleştirme | Fedora `firewalld` engellerinde sessizce bağlanamaz, kullanıcı nedenini göremez | Canlı `firewall-cmd` teşhisi, tek tık onarım komutu, **Ed25519/TLS 1.3 QR kodlu eşleştirme** ve canlı bağlantı tanı raporu | `47890/udp`, `47891/tcp`, `firewalld` |

---

## Sistem Mimarisi

```mermaid
flowchart LR
    subgraph S24FE["Samsung Galaxy S24 FE (Android 14+ / Native Kotlin + Compose)"]
        AApp[":app Host & RoasdCoreService\n(M01-M05, M20, Ed25519/TLS)"]
        AFeat[":feature-modules\n(M06-M19: Camera2, MediaCodec,\nAudioRecord/Track, BLE, Biometric, OCR)"]
        AApp <--> AFeat
    end

    subgraph TRANSPORT["Çoklu Taşıyıcı Katmanı (Zero-Cost Local)"]
        WIFI["Wi-Fi LAN (Bridged)\nUDP 47890 • TCP 47891/47893/47894\nUDP 47895/47896"]
        USB["USB-C Fallback\nADB Reverse (47891/47892/47894)"]
        BT["Bluetooth (Opsiyonel)\nBlueZ RFCOMM + BLE RSSI"]
    end

    subgraph FEDORA["Fedora Linux Host (GNOME / KDE / Wayland / PipeWire)"]
        subgraph DAEMON["desktop-daemon (Rust Workspace — roasd-daemon)"]
            PROTO["roasd-proto\n(FrameCodec + Ed25519 + 20 ModuleId)"]
            TRANS["roasd-transport (M01, M20)"]
            XFER["roasd-transfer (M02-M05)"]
            MEDIA["roasd-media (M06-M11)"]
            SMART["roasd-smart (M12-M19)"]
            PROTO --- TRANS
            PROTO --- XFER
            PROTO --- MEDIA
            PROTO --- SMART
        end

        SYS["Fedora Sistem Entegrasyonu\nfirewalld • v4l2loopback (/dev/video10)\nPipeWire • wl-clipboard • ydotool/wtype • loginctl"]
        UI["desktop-ui (Vite + TS / Tauri v2)\nhttp://127.0.0.1:47892 (REST + WS)"]

        DAEMON <--> SYS
        DAEMON <-->|"Loopback 127.0.0.1:47892"| UI
    end

    S24FE <--> WIFI <--> DAEMON
    S24FE <--> USB <--> DAEMON
    S24FE <--> BT <--> DAEMON
```

---

## Sabit Yerel Port ve Protokol Tablosu

| Kanal | Protokol | Port | `firewalld` | Açıklama |
|---|---|---|---|---|
| Keşif (Discovery) | UDP Broadcast / mDNS (`_roasd._tcp.local.`) | `47890` | Açık (LAN) | Cihaz yayını ve keşif |
| Ana Kontrol & Veri | TLS 1.3 over TCP (4B BE len + 1B kind) | `47891` | Açık (LAN) | Şifreli kontrol, dosya, pano, bildirim + ADB reverse |
| Masaüstü UI & Yerel API | HTTP + WebSocket (`127.0.0.1`) | `47892` | **Kapalı (Loopback)** | Masaüstü bağımsız Web UI / Tauri v2 kontrol kanalı |
| Canlı Dosya Sistemi | Yerel WebDAV over HTTP/TLS | `47893` | Açık (LAN) | Modül 04 SAF/WebDAV dosya bağlama |
| Medya Akışı (Ekran) | TCP H.264/H.265 | `47894` | Açık (LAN) | Modül 06 Ekran & Tek Uygulama Yansıtma |
| Sanal Webcam | UDP MJPEG/H.264 | `47895` | Açık (LAN) | Modül 07 S24 FE Camera2 → `v4l2loopback` (`/dev/video10`) |
| Gerçek Zamanlı Ses | UDP Opus (20ms frame) | `47896` | Açık (LAN) | Modül 08 Çift Yönlü PipeWire Ses Köprüsü |

---

## Proje Dizin Yapısı

```text
Roasd-Mobile/
├── ARCHITECTURE.md                       # Ortak protokol, port ve 20 modül sözleşmesi
├── README.md                             # Genel bakış, karşılaştırma matrisi ve hızlı başlangıç
├── desktop-daemon/                       # Rust Workspace (roasd-daemon + 20 modül)
│   └── crates/
│       ├── roasd-proto/                  # Wire protokolü, FrameCodec, Ed25519 kimlik, RoasdModule
│       ├── roasd-transport/              # M01 (Multi-Transport), M20 (firewalld & QR Pairing)
│       ├── roasd-transfer/               # M02 (Resumable), M03 (DropZone), M04 (WebDAV), M05 (Clipboard)
│       ├── roasd-media/                  # M06 (Screen), M07 (Webcam), M08 (Audio), M09 (PipeWire), M10 (Wayland), M11 (Macro/SysMon)
│       ├── roasd-smart/                  # M12 (DND/Notif), M13 (OTP), M14 (BLE Lock), M15 (Battery), M16 (Tunnel), M17 (Handoff), M18 (OCR/QR), M19 (Automation)
│       └── roasd-daemon/                 # Ana orkestratör binary, REST/WS sunucu (127.0.0.1:47892)
├── desktop-ui/                           # Vite + TypeScript + Tauri v2 Kontrol Paneli
├── android-app/                          # Samsung Galaxy S24 FE Native Kotlin + Jetpack Compose (API 29-34)
│   ├── app/                              # :app (Core Service, M01-M05, M20, Ana Compose UI)
│   └── feature-modules/                  # :feature-modules (M06-M19 donanım & Compose ekranları)
├── packaging/
│   ├── roasd.service                     # systemd --user servis dosyası
│   └── roasd-firewalld.xml               # Fedora firewalld servis tanımı (47890-47896)
├── scripts/
│   ├── fedora-setup.sh                   # Idempotent Fedora (GNOME & KDE) tek komut kurulum scripti
│   └── adb-tunnel.sh                     # S24 FE USB-C ADB reverse fallback yardımcısı
└── docs/
    └── VIRTUALBOX_FEDORA_S24FE_GUIDE.md  # Windows VirtualBox + Fedora + S24 FE adım adım rehber
```

---

## Hızlı Başlangıç (Quickstart)

### 1. Fedora (Fiziksel Kurulum veya Windows VirtualBox VM)

VirtualBox üzerinde ilk kez Fedora kuruyorsanız önce adım adım **[Windows VirtualBox + Fedora + S24 FE Kurulum Rehberi](docs/VIRTUALBOX_FEDORA_S24FE_GUIDE.md)** belgesini izleyin (Bridged Adapter + USB 3.0 xHCI Passthrough).

Fedora terminalinde tek komutla tüm bağımlılıkları, `firewalld` kurallarını, `v4l2loopback` sanal kamerasını, Rust daemon'u, Desktop UI'ı ve `systemd --user` servisini kurun:

```bash
chmod +x scripts/fedora-setup.sh scripts/adb-tunnel.sh
./scripts/fedora-setup.sh
```

Kurulum sonrası doğrulama:

```bash
systemctl --user status roasd.service
sudo firewall-cmd --info-service=roasd
v4l2-ctl --list-devices
```

Kontrol panelini açın: **`http://127.0.0.1:47892`**

> **Geliştirme Modunda UI / Tauri Çalıştırma:**
> ```bash
> cd desktop-ui
> npm ci && npm run dev
> ```

---

### 2. Samsung Galaxy S24 FE Android Uygulamasını Derleme ve Yükleme

Uygulama **Android 14+ (API 34, minSdk 29)** için native Kotlin + Jetpack Compose (Material 3 Dynamic Color) ile geliştirilmiştir.

#### Seçenek A: Komut Satırı (Gradle + ADB)

```bash
cd android-app
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

*(Windows PowerShell üzerinde `./gradlew` yerine `.\gradlew.bat :app:assembleDebug` kullanın.)*

#### Seçenek B: Android Studio

1. Android Studio'da `android-app/` klasörünü açın (**JDK 17** ve **Android SDK 34** kurulu olmalıdır).
2. Gradle senkronizasyonunun tamamlanmasını bekleyin (`:app` ve `:feature-modules`).
3. USB Hata Ayıklama açık olan **Samsung Galaxy S24 FE** cihazını seçip **Run (`▶`)** butonuna basın.

---

### 3. İlk Eşleştirme ve USB-C Fallback

1. **Wi-Fi (Bridged LAN) ile Eşleştirme:**
   - Fedora üzerinde `http://127.0.0.1:47892` panelini açın ve **Genel Bakış & Bağlantı → QR ile Eşleştir** butonuna tıklayın.
   - S24 FE'de Roasd-Mobile uygulamasından QR kodu okutun; Ed25519 anahtar değişimi ve TLS 1.3 güven kaydı otomatik tamamlanır.
2. **USB-C Kablolu Fallback (Wi-Fi kısıtlıysa veya ultra düşük gecikme için):**
   - S24 FE'yi USB-C ile Fedora'ya bağlayıp çalıştırın:
     ```bash
     ./scripts/adb-tunnel.sh
     ```
   - `47891`, `47892` ve `47894` portları üzerinden USB-ADB tüneli anında aktif olur. Kaldırmak için `./scripts/adb-tunnel.sh --remove` kullanabilirsiniz.

---

## Lisans

Bu proje **MIT Lisansı** altında geliştirilmiştir.
