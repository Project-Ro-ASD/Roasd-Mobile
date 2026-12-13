# Windows VirtualBox + Fedora Linux + Samsung Galaxy S24 FE Kurulum Rehberi

Bu rehber, **Windows** ana bilgisayarı üzerinde **Oracle VirtualBox** ile **Fedora Workstation (GNOME)** veya **Fedora KDE Plasma Spin** sanal makinesini kurmayı, ağı **Bridged Adapter (Köprü Bağdaştırıcısı)** moduna geçirmeyi, **Samsung Galaxy S24 FE** cihazını **USB 3.0 (xHCI) Passthrough** ile Fedora'ya doğrudan aktarmayı ve **Roasd-Mobile** servisini (`47890-47896` portları + `adb` + `v4l2loopback`) doğrulamayı adım adım anlatır.

---

## 1. Ön Koşullar ve İndirmeler (Windows Tarafı)

1. **Oracle VirtualBox 7.0+** (kurulu değilse [virtualbox.org](https://www.virtualbox.org/) üzerinden indirin).
2. **VirtualBox Extension Pack** *(USB 3.0 xHCI desteği için zorunludur)*:
   - VirtualBox sürümünüzle **birebir aynı sürümdeki** Extension Pack dosyasını indirin ve VirtualBox içinde **File → Tools → Extension Pack Manager → Install** yolundan kurun.
3. **Fedora ISO Kalıbı**:
   - **Fedora Workstation (GNOME Wayland)** veya **Fedora KDE Plasma Desktop Spin** (Fedora 40/41/42 x86_64).
4. **Samsung Galaxy S24 FE (One UI / Android 14+)** ve veri aktarımını destekleyen **USB-C kablosu** (sadece şarj kablolarında ADB çalışmaz).

---

## 2. VirtualBox'ta Fedora VM Oluşturma ve Önerilen Ayarlar

VirtualBox'ta **New (Yeni)** diyerek Fedora sanal makinenizi aşağıdaki önerilen değerlerle oluşturun:

| Ayar | Önerilen Değer | Açıklama |
|---|---|---|
| **Type / Version** | Linux / Fedora (64-bit) | ISO seçildiğinde otomatik algılanır |
| **Base Memory (RAM)** | **8192 MB (8 GB)** *(En az 4 GB)* | Rust derleme (`cargo build`) ve medya akışı için rahat alan |
| **Processors (CPU)** | **4 çekirdek** *(En az 2 çekirdek)* | H.264 ekran/webcam ve derleme performansı |
| **Disk Size** | **40 GB+** (Dynamically allocated) | Fedora + Rust toolchain + Node.js + Android araçları |
| **Display → Graphics Controller** | `VMSVGA` + **128 MB Video Memory** | 3D Acceleration etkinleştirilebilir (Wayland sorun çıkarırsa kapatın) |
| **System → Motherboard** | **Enable EFI** (isteğe bağlı) | Secure Boot'u **kapalı** bırakmanız `v4l2loopback` akmod yüklemesini kolaylaştırır |

Fedora kurulumu tamamlanıp sanal makine yeniden başlatıldıktan sonra sistemi güncelleyin:

```bash
sudo dnf upgrade --refresh -y
```

> **İpucu (Guest Additions):** Fedora güncel çekirdeklerde `virtualbox-guest-additions` paketini doğrudan depoda sunar (`sudo dnf install -y virtualbox-guest-additions`). Ekran çözünürlüğü ve paylaşım klasörleri için kurup VM'i yeniden başlatabilirsiniz.

---

## 3. Ağ Ayarları: Bridged Adapter (Köprü Bağdaştırıcısı) Geçişi

VirtualBox varsayılan olarak **NAT** ağıyla gelir. NAT modunda Fedora VM izole bir `10.0.2.15` IP'si alır; bu nedenle S24 FE telefonu `UDP 47890` yayınını (Discovery) göremez ve `47891-47896` portlarına ulaşamaz.

**Çözüm — Bridged Adapter:**

1. Fedora VM'i kapatın (veya **Settings → Network** menüsünü açın).
2. **Adapter 1** sekmesinde:
   - **Enable Network Adapter**: İşaretli
   - **Attached to**: **`Bridged Adapter` (Köprü Bağdaştırıcısı)** seçin.
   - **Name**: Windows'un şu an Wi-Fi/modem ağına bağlı olduğu aktif ağ kartını seçin *(ör. `Intel(R) Wi-Fi 6E AX211` veya `Realtek PCIe GbE Family Controller`)*.
   - **Advanced → Promiscuous Mode**: `Allow VMs` veya `Allow All` (mDNS/UDP broadcast kararlılığı için önerilir).
   - **Cable Connected**: İşaretli.
3. VM'i başlatın ve Fedora içinde IP adresinizi doğrulayın:

```bash
ip -4 addr show
```

- **Beklenen sonuç:** S24 FE telefonunuzun bağlı olduğu Wi-Fi ağıyla **aynı alt ağda** bir IP görmelisiniz *(ör. Telefon `192.168.1.42`, Fedora VM `192.168.1.85`)*.
- Telefonun IP'sine Fedora'dan ping atarak yerel ağ köprüsünü test edin:

```bash
ping -c 3 <S24_FE_IP_ADRESI>
```

> **Windows Kurumsal/Özel Wi-Fi Notu:** Bazı Wi-Fi sürücüleri veya okul/ofis ağları (AP Isolation) Bridged paketlerini engelleyebilir. Bu durumda **Bölüm 4 & 6**'daki **USB-C ADB Fallback** (`./scripts/adb-tunnel.sh`) sıfır ağ yapılandırmasıyla anında devreye girer.

---

## 4. USB 3.0 (xHCI) Passthrough ile Samsung Galaxy S24 FE Bağlama

S24 FE'yi kabloyla doğrudan Fedora VM içine aktararak `adb`, `scrcpy` (Modül 06) ve USB-C Fallback (Modül 01) özelliklerini tam hızda kullanabilirsiniz:

1. **Fedora VM kapalıyken** VirtualBox'ta **Settings → USB** menüsüne girin.
2. **Enable USB Controller** kutusunu işaretleyin ve **`USB 3.0 (xHCI) Controller`** seçeneğini seçin.
   - *(Bu seçenek pasifse Bölüm 1'deki **VirtualBox Extension Pack** kurulu değildir.)*
3. Samsung Galaxy S24 FE'yi USB-C kablosuyla Windows bilgisayarınıza bağlayın ve ekran kilidini açın.
4. Sağdaki **`+` (Add new USB filter from device)** ikonuna tıklayın ve listeden **`SAMSUNG_Android [xxxx]`** (Vendor ID: `04e8`) cihazını seçin.
   - *(Opsiyonel: Filtreye çift tıklayıp sadece `Vendor ID: 04e8` bırakıp `Port` alanını boşaltırsanız, telefonu başka USB portuna taktığınızda da otomatik yakalanır.)*
5. **OK** deyip Fedora VM'i başlatın.
6. VM açıldığında cihaz otomatik bağlanmadıysa VirtualBox üst menüsünden **Devices → USB → SAMSUNG_Android** seçeneğini işaretleyin.

> **Windows Sürücü Kilidi İpucu:** VirtualBox *"USB device is busy with a previous request"* hatası verirse, Windows'ta telefonu güvenli kaldırıp USB kablosunu çıkarın; Fedora masaüstü tamamen açıldıktan sonra kabloyu tekrar takın.

---

## 5. Samsung Galaxy S24 FE (One UI / Android 14+) USB Hata Ayıklama ve İzinler

S24 FE üzerinde aşağıdaki ayarları bir kez yapın:

1. **Geliştirici Seçeneklerini Açma:**
   - **Ayarlar → Telefon hakkında → Yazılım bilgileri** yoluna gidin.
   - **Yapım numarası (Build number)** satırına arka arkaya **7 kez** dokunun ve ekran kilidi PIN'inizi girin.
2. **USB Hata Ayıklamayı Etkinleştirme:**
   - **Ayarlar → Geliştirici seçenekleri (Developer options)** menüsüne girin.
   - **USB hata ayıklama (USB debugging)** anahtarını açın.
   - *(İsteğe bağlı — Wi-Fi üzerinden kablosuz ADB için)* **Kablosuz hata ayıklama** seçeneğini de açabilirsiniz.
3. **USB Modu ve RSA Onayı:**
   - S24 FE'yi Fedora VM'e bağladığınızda bildirim çubuğundan USB modunu **Dosya aktarımı / Android Auto (MTP)** olarak seçin.
   - Ekranda beliren **"USB hata ayıklamaya izin verilsin mi?"** penceresinde **"Bu bilgisayardan her zaman izin ver"** kutusunu işaretleyip **İzin ver**'e dokunun.
4. **One UI Arka Plan & Pil Koruma Önerisi:**
   - **Ayarlar → Uygulamalar → Roasd-Mobile → Pil → Sınırsız (Unrestricted)** seçin (One UI uyku modunun arka plan bağlantısını kesmesini önler).
   - Modül 15 için: **Ayarlar → Pil → Pil koruması** ile %80 sınırı uyumlu çalışır.

---

## 6. Fedora İçinde Kurulum ve Adım Adım Doğrulama

Fedora VM içine repo dizinini kopyaladıktan (veya `git clone` yaptıktan) sonra proje kök dizininde aşağıdaki adımları çalıştırın:

### 6.1 Tek Komutla Kurulum Scripti

```bash
chmod +x scripts/fedora-setup.sh scripts/adb-tunnel.sh
./scripts/fedora-setup.sh
```

Script şunları idempotent biçimde (tekrar çalıştırmaya güvenli) tamamlar:
- `gcc`, `pkg-config`, `openssl-devel`, `android-tools`, `pipewire-utils`, `wireplumber`, `wl-clipboard`, `ydotool`, `wtype`, `scrcpy`, `libnotify`, `bluez`, `nodejs`/`npm` ve Rust toolchain (`rustup`) kurulumu
- RPM Fusion Free üzerinden `v4l2loopback` kurulumu ve `/dev/video10` (`"Roasd S24 FE Webcam"`) kalıcı yapılandırması
- `packaging/roasd-firewalld.xml` dosyasının `/etc/firewalld/services/roasd.xml` olarak kurulumu ve `firewalld` kalıcı etkinleştirmesi
- `desktop-daemon` (`cargo build --release`) ve `desktop-ui` (`npm ci && npm run build`) derlemeleri
- `systemd --user` servisi (`roasd.service`) kurulumu ve başlatılması

### 6.2 `adb devices` ve USB-C Fallback Doğrulama

```bash
# 1) S24 FE'nin USB 3.0 passthrough üzerinden göründüğünü doğrulayın
lsusb | grep -i samsung
adb devices -l
```

Beklenen çıktı:

```text
List of devices attached
R5CX1234567            device usb:2-1 product:r12sxxx model:SM_S721B device:r12s
```

Ardından tek komutla USB-C reverse tünelini açın:

```bash
./scripts/adb-tunnel.sh
```

Beklenen çıktı:

```text
[roasd-adb] Hedef cihaz hazır: SM-S721B (Android 14)
[roasd-adb]   tcp:47891 (S24 FE localhost) -> tcp:47891 (Fedora)
[roasd-adb]   tcp:47892 (S24 FE localhost) -> tcp:47892 (Fedora)
[roasd-adb]   tcp:47894 (S24 FE localhost) -> tcp:47894 (Fedora)
```

### 6.3 `firewalld` Doğrulama (47890-47896)

```bash
sudo firewall-cmd --list-services
sudo firewall-cmd --info-service=roasd
```

Beklenen port çıktısı:

```text
roasd
  ports: 47890/udp 47891/tcp 47893/tcp 47894/tcp 47895/udp 47896/udp
```

> **Güvenlik Notu:** `47892/tcp` (Masaüstü UI & Yerel API) bilerek yalnızca `127.0.0.1` loopback arayüzüne bağlıdır ve `firewalld` üzerinden LAN'a açılmaz.

### 6.4 Sanal Webcam (`v4l2loopback`) ve Servis Doğrulama

```bash
# Sanal webcam kontrolü
v4l2-ctl --list-devices

# Daemon servis durumu ve yerel Web UI kontrolü
systemctl --user status roasd.service
curl -s http://127.0.0.1:47892/api/status
```

Tarayıcınızdan **`http://127.0.0.1:47892`** adresini açtığınızda Roasd-Mobile Masaüstü Kontrol Paneli ve QR Eşleştirme ekranı hazır olacaktır.

---

## 7. Bluetooth Seçenekleri (VirtualBox Ortamında)

VirtualBox, Windows ana makinenin dahili Bluetooth yongasını doğrudan paylaşmaz; Bluetooth yalnızca USB aygıtı olarak geçirildiğinde Fedora'daki `bluez` yığınına görünür. İki pratik seçeneğiniz vardır:

### Seçenek A: Harici USB Bluetooth 5.x Dongle ile Tam Passthrough (Önerilen)
- Uygun maliyetli bir Linux uyumlu USB Bluetooth 5.0/5.3 adaptörünü (ör. Intel/Realtek/CSR tabanlı) takın.
- **VirtualBox → Settings → USB** ekranından bu USB Bluetooth adaptörüne filtre ekleyin.
- Fedora içinde doğrulayın:

```bash
systemctl status bluetooth
bluetoothctl show
```

- **Kazanç:** Modül 01 **Bluetooth RFCOMM** yedek bağlantısı ve Modül 14 **BLE RSSI Yakınlık + Biyometrik Kilit/Kilit Açma** tam donanım desteğiyle çalışır.

### Seçenek B: USB Bluetooth Dongle Olmadan (Wi-Fi Bridged + USB-C ADB Fallback)
- Ek donanım kullanmak veya Windows'un dahili Bluetooth'unu koparmak istemiyorsanız hiçbir ek kurulum gerekmez.
- **Modül 01 (Multi-Transport)** otomatik olarak **Wi-Fi LAN (Bridged)** ↔ **USB-C ADB (`./scripts/adb-tunnel.sh`)** arasında kesintisiz geçiş yapar.
- 20 modülden **19'u tam kapasiteyle** çalışır; Modül 14 (BLE RSSI) ise Bluetooth adaptörü eklenene kadar `Degraded` durumunda güvenle bekler ve kilit/kilit açma işlemleri Wi-Fi/USB biyometrik onay ile tetiklenebilir.

---

## 8. Sık Karşılaşılan Sorunlar ve Çözümler

| Sorun | Olası Neden | Hızlı Çözüm |
|---|---|---|
| `adb devices` boş dönüyor | USB 3.0 passthrough veya Extension Pack eksik | Extension Pack kurun; VM kapalıyken **USB 3.0 (xHCI)** seçin; **Devices → USB** menüsünden Samsung cihazını işaretleyin |
| `adb devices` → `unauthorized` | S24 FE'de RSA parmak izi onaylanmamış | Telefon ekran kilidini açıp *"USB hata ayıklamaya izin ver"* penceresini onaylayın; gerekirse `adb kill-server && adb start-server` çalıştırın |
| Fedora IP'si `10.0.2.15` görünüyor | Ağ adaptörü hâlâ NAT modunda | VirtualBox **Settings → Network → Bridged Adapter** olarak değiştirip aktif Wi-Fi/Ethernet kartınızı seçin |
| S24 FE Fedora'yı Wi-Fi'da bulamıyor | `firewalld` kuralı yok veya farklı alt ağ | `sudo firewall-cmd --list-services` içinde `roasd` olduğunu doğrulayın; Windows ve S24 FE'nin aynı Wi-Fi SSID'de (AP Isolation kapalı) olduğundan emin olun |
| `/dev/video10` oluşmuyor | `akmod-v4l2loopback` derlenmemiş veya Secure Boot aktif | `sudo akmods --force && sudo modprobe v4l2loopback video_nr=10 card_label="Roasd S24 FE Webcam" exclusive_caps=1` çalıştırın; VM EFI Secure Boot kapalı olsun |
| Wayland dokunmatik/klavye (M10/M18) çalışmıyor | Kullanıcı `input` grubunda değil veya `ydotool` servisi kapalı | `sudo usermod -aG input $USER` sonrası oturumu kapatıp açın ve `systemctl --user enable --now ydotool.service` çalıştırın |
| `roasd.service` başlamıyor | Binary veya UI yolu eksik | `journalctl --user -u roasd.service -n 50 --no-pager` ile hatayı okuyun ve `./scripts/fedora-setup.sh` scriptini yeniden çalıştırın |
