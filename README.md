# Roasd-Mobile

**Fedora Linux (Wayland / PipeWire / `firewalld`)** ve **Android (Samsung Galaxy S24 FE referanslı, Native Kotlin + Jetpack Compose)** için geliştirilmiş **sıfır dış maliyetli, bulutsuz, masaüstü bağımsız (DE-agnostic)** 20 modüllü yerel mobil entegrasyon ekosistemi.

Roasd-Mobile; KDE Connect ve GSConnect'in Wayland, PipeWire, SELinux/`firewalld` ve modern Android/One UI üzerinde yaşadığı kopma, gizlilik ve özellik eksikliklerini tek bir yüksek performanslı **Rust arka plan servisi (`roasd-daemon`)**, **`@knadh/oat` tabanlı sade Web/Masaüstü kontrol paneli (`desktop-ui`)** ve **native Kotlin Android uygulaması (`android-app`)** ile tek çatı altında çözer.

---

## Uygulama Özeti — Neden Roasd-Mobile?

- **Sıfır Dış Maliyet & Sıfır Bulut:** Ücretli sunucu, SMS/operatör bağımlılığı, abonelik veya üçüncü parti bulut API'si yoktur. Tüm iletişim yerel Wi-Fi LAN, USB-C (ADB) ve Bluetooth donanımı üzerinden cihazlar arasında doğrudan gerçekleşir.
- **Akıllı Güç Tasarrufu & Otomatik Derin Uyku (Mobil):** `MulticastLock` ve arka plan tarama döngüleri olmadan çalışır; bağlantı kurulduğunda keşif soketi kapanır, uygulama arka plana alındığında 15 saniye içinde otomatik derin uykuya geçerek `%0` CPU tüketir, son uygulamalardan kaydırıldığında (`stopWithTask`) veya üst bardaki **Kapat** düğmesiyle anında ve eksiksiz kapanır.
- **Eş Zamanlı 3 Vitrin Özelliği (Proje Pazarı Demosu):** Tek hafif TCP bağlantısı üzerinde aynı anda **Wayland Touchpad & Hızlı Masaüstü Kumandası**, **SHA-256 Doğrulamalı Anlık Dosya Gönderimi** (Fedora'da bildirim + Dolphin ile otomatik açılış) ve **Şifre Korumalı Akıllı Ortak Pano** (`wl-copy`/`wl-paste` ↔ Android) sunar.
- **Masaüstü Bağımsız (KDE Plasma / GNOME / Hyprland / Sway):** Masaüstü eklentilerine bağlı kalmadan doğrudan `roasd-daemon` tarafından sunulan **`http://127.0.0.1:47892`** yerel Web kontrol paneli ile tüm Fedora ortamlarında aynı deneyimi verir.
- **Sade Arayüz & Tek Tıkla Bağlantı:** Masaüstünde `@knadh/oat` minimalist tasarım sistemi, Android tarafında ise 3 sekmeli (*Ana Sayfa*, *Aktarım*, *Araçlar*) yalın arayüz ve yerel ağda otomatik keşif + tek tıkla bağlanma akışı sunar.
- **Önce Gizlilik & Güvenlik:** Ed25519 kimlik doğrulama, TLS 1.3 şifreleme, yalnızca yerel ağ döngüsünde (`127.0.0.1:47892`) çalışan kontrol API'si, şifre yöneticisi pano filtresi ve 60 saniyede otomatik imha edilen 2FA/OTP pano koruması içerir.

---

## 20 Temel Özellik (Modül Özeti)

### Bağlantı, Güvenlik ve Dosya Aktarımı
1. **Çoklu Taşıyıcı & Otomatik Keşif (`M01`):** Wi-Fi LAN (UDP `47890` keşif + TCP `47891`), USB-C ADB (`adb reverse`) ve Bluetooth arasında geçiş; canlı gecikme (RTT) izleme ve tek tıkla yeniden bağlanma.
2. **Kaldığı Yerden Devam Eden Dosya Aktarımı (`M02`):** `.roasd.part` parçalı aktarım ve **SHA-256** bütünlük doğrulaması; Fedora'ya dosya ulaştığında masaüstü bildirimi ve klasörde/Dolphin'de doğrudan gösterim.
3. **Çift Yönlü Anlık Klasör — Drop Zone (`M03`):** Ekran görüntüleri ve seçili çalışma klasörlerinin bilgisayar ile telefon arasında otomatik eşitlenmesi.
4. **Canlı Dosya Sistemi Bağlama — WebDAV (`M04`):** Android SAF tabanlı yerel WebDAV sunucusu (`47893/tcp`) ile telefon dosyalarına Fedora dosya yöneticisinden (Dolphin / Nautilus / `gio mount`) canlı erişim.
5. **Akıllı Ortak Pano & Gizlilik Filtresi (`M05`):** Wayland (`wl-copy`/`wl-paste`) ↔ Android metin ve görsel pano eşitlemesi, 20 öğelik geçmiş ve şifre yöneticisi (`EXTRA_IS_SENSITIVE`, KeePassXC/Bitwarden) gizlilik filtresi.

### Ekran, Kamera, Ses ve Girdi
6. **Ekran & Tek Uygulama Yansıtma (`M06`):** Telefon ekranının `MediaProjection` + H.264/H.265 (`47894/tcp`) üzerinden Fedora'ya düşük gecikmeli aktarımı (`ffplay` / `scrcpy` desteği).
7. **Sanal Web Kamerası (`M07`):** Telefon kamerasının (ön/arka/ultra geniş lens + flaş) UDP (`47895`) üzerinden Fedora'da canlı önizleme ve `v4l2loopback` (`/dev/video10`) sanal kamera olarak kullanımı.
8. **Çift Yönlü Ses Köprüsü (`M08`):** Telefonu Fedora için kablosuz mikrofon veya bilgisayar hoparlörü olarak kullanan PipeWire + UDP (`47896`) ses köprüsü.
9. **PipeWire Uygulama Bazlı Ses Mikseri (`M09`):** Bilgisayarda çalışan her uygulama (tarayıcı, müzik, video vb.) için telefon üzerinden ayrı ses seviyesi, sessize alma ve tek tıkla ses kısma (*ducking*) kontrolü.
10. **Wayland Touchpad & Jiroskop Sunum İşaretçisi (`M10`):** Linux `/dev/uinput` tabanlı sıfır bağımlılıklı sanal fare/klavye sürücüsü, yumuşatılmış dokunmatik yüzey, çift parmak kaydırma, sunum kısayolları ve telefon jiroskopuyla lazer işaretçi.

### Verimlilik, Bildirimler ve Akıllı Araçlar
11. **Makro Deck & Canlı Sistem Monitörü (`M11`):** Telefon ekranında özelleştirilebilir kısayol tuşları (ekran kilidi, ekran görüntüsü, mikrofon susturma, medya kontrolü, terminal) ve canlı Fedora CPU / RAM / sıcaklık göstergeleri.
12. **Akıllı Bildirimler & Çift Yönlü DND (`M12`):** Bilgisayar (KDE/GNOME) ile telefon arasında çift yönlü Rahatsız Etmeyin senkronu, bildirim arşivi, hızlı yanıt ve tek tıkla kapatma.
13. **Operatörsüz 2FA / OTP Yakalayıcı (`M13`):** Gelen doğrulama kodlarını yerel olarak bildirimlerden yakalayıp Fedora panosuna aktarma ve 60 saniye sonra panodan otomatik temizleme.
14. **BLE Yakınlık & Biyometrik Kilit (`M14`):** Masadan uzaklaşınca oturumu otomatik kilitleme (`loginctl`) ve telefon parmak izi + Ed25519 imzası ile güvenli kilit açma.
15. **Pil, Termal & %80 Şarj Koruma (`M15`):** Bilgisayar ve telefon için karşılıklı pil yüzdesi, sıcaklık ve Samsung %80 şarj koruma uyarıları.
16. **Tek Tıkla Localhost Port Tüneli (`M16`):** Bilgisayardaki yerel geliştirme sunucularını (`localhost:3000`, `5173`, `8080` vb.) güvenlik duvarı uyumlu port aralığı (`47897-47910/tcp`) ve QR kod ile anında telefonda önizleme.
17. **Akıllı Sekme Aktarımı & Okuma Kuyruğu — Handoff (`M17`):** Video zaman damgalarını (`?t=...`) koruyarak bağlantıları anında karşı cihazda açma (`xdg-open`) veya daha sonra okumak üzere kuyruğa ekleme.
18. **Çevrimdışı OCR & QR Enjeksiyonu (`M18`):** Telefonda yakalanan metin ve QR içeriklerini doğrudan bilgisayarın panosuna ve aktif penceresine aktarma.
19. **Yerel Olay-Eylem Otomasyon Motoru (`M19`):** Örn. telefona çağrı geldiğinde Fedora sesini otomatik kısma ve medyayı duraklatma; tam ekran modunda telefonda DND açma.
20. **`firewalld` Teşhisi & Güvenli Eşleştirme (`M20`):** Fedora `firewalld` kurallarını otomatik denetleme, tek tıkla onarım komutu üretme ve Ed25519 imzalı QR / yerel ağ eşleştirmesi.

---

## Sistem Mimarisi

```mermaid
flowchart LR
    subgraph ANDROID["Android Uygulaması (Native Kotlin + Jetpack Compose)"]
        APP[":app — RoasdCoreService\n(Keşif, Aktarım, WebDAV, Pano, Güvenlik)"]
        FEAT[":feature-modules\n(Ekran, Kamera, Ses, Touchpad, Makro, Akıllı Araçlar)"]
        APP <--> FEAT
    end

    subgraph LOCAL["Yerel Taşıma Katmanı (Bulutsuz)"]
        LAN["Wi-Fi LAN\nUDP 47890 • TCP 47891/47893/47894\nUDP 47895/47896 • TCP 47897-47910"]
        USB["USB-C Fallback\nADB Reverse (47891/47892/47894)"]
    end

    subgraph FEDORA["Fedora Linux (KDE Plasma / GNOME • Wayland • PipeWire)"]
        DAEMON["roasd-daemon (Rust Workspace)\nroasd-proto • roasd-transport • roasd-transfer\nroasd-media • roasd-smart"]
        SYS["Sistem Katmanı\n/dev/uinput • PipeWire • wl-clipboard\nffplay • dolphin/xdg-open • firewalld • loginctl"]
        UI["desktop-ui (@knadh/oat + Vite + TS)\nhttp://127.0.0.1:47892 (REST + WS)"]
        DAEMON <--> SYS
        DAEMON <-->|"127.0.0.1:47892"| UI
    end

    ANDROID <--> LAN <--> DAEMON
    ANDROID <--> USB <--> DAEMON
```

---

## Proje Dizin Yapısı

```text
Roasd-Mobile/
├── ARCHITECTURE.md                       # Protokol, port ve 20 modül teknik mimari sözleşmesi
├── README.md                             # Türkçe proje özeti ve kurulum rehberi
├── desktop-daemon/                       # Rust çalışma alanı (roasd-daemon + 6 crate)
│   └── crates/
│       ├── roasd-proto/                  # Çerçeve protokolü, Ed25519 kimlik, ortak tipler
│       ├── roasd-transport/              # Çoklu taşıyıcı keşif, güvenlik ve firewalld tanısı
│       ├── roasd-transfer/               # Dosya aktarımı, Drop Zone, WebDAV, Ortak Pano
│       ├── roasd-media/                  # Ekran yansıtma, Webcam, Ses, PipeWire, Wayland Touchpad
│       ├── roasd-smart/                  # Makro Deck, Bildirim/DND, OTP, BLE Kilit, Pil, Tünel, Handoff, OCR, Otomasyon
│       └── roasd-daemon/                 # Ana ikili, HTTP/WS API sunucusu (127.0.0.1:47892)
├── desktop-ui/                           # @knadh/oat tabanlı sade Web kontrol paneli (Vite + TS)
├── android-app/                          # Native Kotlin + Jetpack Compose uygulaması (API 29–34)
│   ├── app/                              # Ana uygulama, arka plan servisi ve temel modüller
│   └── feature-modules/                  # Medya, giriş ve akıllı araç modülleri
├── packaging/                            # systemd --user servisi, firewalld XML ve Polkit kuralı
├── scripts/                              # Fedora kurulum ve USB ADB tünel yardımcıları
└── docs/                                 # VirtualBox + Fedora + Samsung S24 FE kurulum rehberi
```

---

## Kullanılan Yerel Portlar

| Kanal | Protokol | Port | Kapsam |
|---|---|---|---|
| Yerel Ağ Keşfi | UDP Broadcast | `47890` | LAN |
| Ana Kontrol & Veri | TLS 1.3 / TCP | `47891` | LAN & USB ADB |
| Masaüstü Kontrol Paneli | HTTP + WebSocket | `47892` | Loopback (`127.0.0.1`) |
| Canlı Dosya Sistemi (WebDAV) | HTTP / WebDAV | `47893` | LAN |
| Ekran Yansıtma Akışı | TCP H.264/H.265 | `47894` | LAN & USB ADB |
| Sanal Webcam Akışı | UDP MJPEG (`RWC1`) | `47895` | LAN |
| Çift Yönlü Ses Köprüsü | UDP PCM (`RAU1`) | `47896` | LAN |
| Localhost Geliştirici Tünelleri | TCP | `47897-47910` | LAN |

---

## Hızlı Kurulum

### 1. Fedora Linux Kurulumu

```bash
chmod +x scripts/fedora-setup.sh scripts/adb-tunnel.sh
./scripts/fedora-setup.sh
```

Servis ve güvenlik duvarı kontrolü:

```bash
systemctl --user status roasd.service
firewall-cmd --info-service=roasd
```

Kurulum tamamlandıktan sonra tarayıcıda kontrol panelini açın: **`http://127.0.0.1:47892`**

*(VirtualBox üzerinde Fedora ve Samsung Galaxy S24 FE ile test için [docs/VIRTUALBOX_FEDORA_S24FE_GUIDE.md](docs/VIRTUALBOX_FEDORA_S24FE_GUIDE.md) rehberine bakabilirsiniz.)*

### 2. Android Uygulamasını Derleme ve Yükleme

```bash
cd android-app
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

*(Windows PowerShell üzerinde `.\gradlew.bat :app:assembleDebug` kullanın.)*

### 3. Bağlantı

1. Bilgisayar ve telefon aynı yerel ağdayken Android uygulamasını açın; **Ana Sayfa** sekmesinde Fedora bilgisayarınız otomatik olarak listelenir.
2. **Tek tıkla bağlan** butonuna dokunun (veya USB-C kablo ile `./scripts/adb-tunnel.sh` çalıştırın).

---

## Güncelleme Geçmişi

Tüm değişiklik detayları için [CHANGELOG.md](CHANGELOG.md) dosyasına bakın.

- **2026-12-14:** Proje Pazarı sürümü tamamlandı — Android otomatik derin uyku (`15 sn` boşta → `%0` CPU), `stopWithTask` + tek tıkla tam kapanma, `MulticastLock`/arka plan ısınma kaynaklarının kaldırılması, 3 eş zamanlı vitrin özelliği (*Touchpad & Hızlı Kumanda*, *Dolphin otomatik açılışlı Anlık Dosya Gönderimi*, *Gizlilik Kalkanlı Ortak Pano*), KDE `spectacle -f -g` ekran görüntüsü düzeltmesi, 36/36 canlı Fedora API `0x500` doğrulaması ve eski/bozuk dosyaların temizlenmesi.
- **2026-12-13:** 20 modüllü çekirdek ekosistem (Rust `roasd-daemon`, `@knadh/oat` Web UI, Native Kotlin + Compose Android uygulaması), `/dev/uinput` Wayland sürücüsü, `tokio` çerçeve kararlılığı, UDP yayın sınırlandırması ve tüm `HTTP 500` parametre eşitlemeleri tamamlandı.

---

## Lisans

Bu proje **Ro-ASD** ekosistemi kapsamında açık kaynak olarak geliştirilmektedir.
