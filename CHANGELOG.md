# Değişiklik Günlüğü (CHANGELOG)

Roasd-Mobile projesindeki tüm önemli güncellemeler, hata düzeltmeleri ve temizlik işlemleri kronolojik olarak burada kayıt altına alınır.

---

## [2026-12-14] — Proje Pazarı Sürümü, Otomatik Derin Uyku & Depo Temizliği

### Güç Tasarrufu & Samsung S24 FE Yaşam Döngüsü Düzeltmeleri
- **Otomatik Derin Uyku (`0.0% CPU`):** `RoasdCoreService` içine ön/arka plan takibi eklendi; uygulama arka plana alındıktan 15 saniye sonra aktif aktarım yoksa tüm ağ soketleri, keşif döngüleri ve kalıcı bildirim durdurulup servis kapatılır (`stopSelf()`). Uygulama tekrar açıldığında anında uyanıp son bilgisayara yeniden bağlanır.
- **Kesin Kapanma Garantisi:** `START_STICKY` yerine `START_NOT_STICKY` kullanıldı; `AndroidManifest.xml` üzerinde `android:stopWithTask="true"` ve `onTaskRemoved()` eklendi. Üst bardaki kırmızı **Kapat** düğmesi ve bildirimdeki **Kapat** eylemi uygulamayı ve servisi anında sonlandırır.
- **Isınma Kaynakları Kaldırıldı:** Wi-Fi donanım filtresini kapatan `WifiManager.MulticastLock` + sürekli mDNS taraması, 8 sn yeniden bağlanma döngüsü, 15 sn pil yoklama döngüsü ve başlangıçtaki otomatik `FileObserver` izleyicileri kaldırıldı. Bağlantı kurulduğunda UDP keşif soketi kapatılır, heartbeat `25 sn`'ye çıkarıldı, `RoasdNotificationListenerService` uyku modundayken erken çıkış yapar ve Fedora `SystemStats` telefon yayını `10 sn`'ye düşürüldü.

### 3 Eş Zamanlı Vitrin Özelliği (Proje Pazarı Demosu)
- **Touchpad & Hızlı Masaüstü Kumandası:** 25 ms toplu imleç gönderimi, 14 px tıklama ölü bölgesi, yumuşak 2 parmak kaydırma, Türkçe klavye desteği ve hemen altında tek tıkla çalışan **Ekran Görüntüsü, Oynat/Duraklat, Ses -, Ses +, Mikrofon, Dosyalar** kısayolları eklendi.
- **KDE Spectacle Ekran Görüntüsü Düzeltmesi:** `m11_macro_deck.rs` içindeki `spectacle -b -n` (görünmez arka plan) çağrısı `spectacle -f -g` olarak düzeltildi; ekran görüntüsü alındığında Spectacle penceresi yakalanan görselle doğrudan ekranda açılır.
- **Anlık Dosya Gönderimi:** SHA-256 doğrulamalı aktarım tamamlandığında Fedora'da `notify-send` bildirimi ve `dolphin --select` / `xdg-open` ile gelen dosyanın klasörde otomatik gösterilmesi sağlandı; Android'e gelen dosyalar `MediaStore` ile `Downloads/RoasdTransfers` klasörüne kaydedilir.
- **Akıllı Ortak Pano + Gizlilik Kalkanı:** Fedora Wayland `wl-copy` işleminin 2 sn sonra ölerek panoyu silmesi düzeltildi (detached çalışma + canlı masaüstü bildirimi); Android ön plana odaklandığında anlık pano gönderimi ve parola/API anahtarı engelleme sayacı eklendi.
- **Masaüstü Web UI (`@knadh/oat`):** Ana ekrana 3 canlı vitrin özelliği özeti ve **Klasörü Aç** düğmeleri eklendi; 36/36 canlı Fedora API uç noktasında sıfır `HTTP 500` doğrulandı.

### Depo Temizliği & Paketleme Düzeltmeleri
- Eski ve bozuk `scripts/test-all-20-modules.ps1` E2E test betiği kaldırıldı.
- Derlenemeyen eksik `desktop-ui/src-tauri/tauri.conf.json` kalıntısı kaldırıldı.
- `packaging/roasd.service` içindeki hatalı `ROASD_UI_DIST` ortam değişkeni `ROASD_UI_DIR` olarak düzeltildi.
- `packaging/roasd-firewalld.xml` içine yerel tünel port aralığı (`47897-47910/tcp`) eklendi.

---

## [2026-12-13] — 20 Modül Genel Denetimi, Kararlılık & Minimalist Arayüz

- **20 Modül Uçtan Uca Kök Neden Düzeltmeleri:** Desktop UI `store.ts` ile Rust `handle_ui_action` arasındaki tüm `HTTP 500` parametre/ID uyuşmazlıkları (M02, M03, M11, M15, M17, M18, M19) giderildi.
- **Bağlantı Kararlılığı & UDP Fırtınası Düzeltmesi:** Rust `m01_transport.rs` içindeki `tokio::select!` çerçeve bozulması ayrı okuyucu/yazıcı görevleriyle çözüldü; Android UDP `47890` sonsuz yayın döngüsü sınırlandırıldı; tek tıkla Wi-Fi otomatik keşif eklendi.
- **Wayland `/dev/uinput` Sürücüsü & Medya Protokolleri:** Bağımlılıksız Linux `/dev/uinput` sanal fare/klavye sürücüsü, Türkçe Fedora (`tr_TR.UTF-8`) için `LC_ALL=C` PipeWire mikser düzeltmesi, `ffplay` ekran yansıtma (`RSM1`), webcam JPEG yeniden birleştirme (`RWC1`) ve ses köprüsü (`RAU1`) çerçevelemeleri eklendi.
- **Android Çökme Düzeltmeleri & Sade Tasarım:** `ScreenMirrorForegroundService` (`mediaProjection` FGS) ve `MainActivity : FragmentActivity` (`BiometricPrompt`) çökmeleri giderildi; masaüstü arayüzü `@knadh/oat`, mobil arayüzü yalın 3 sekmeli One UI düzenine geçirildi.
