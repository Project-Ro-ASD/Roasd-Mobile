#!/usr/bin/env bash
# ==============================================================================
# Roasd-Mobile — Idempotent Fedora Linux Setup Script
# ==============================================================================
# Supports: Fedora Workstation (GNOME Wayland), Fedora KDE Plasma Spin, Hyprland/Sway
# Tasks:
#   1. Installs build tools, Rust toolchain, Node.js, ADB, PipeWire, Wayland input,
#      scrcpy, BlueZ, libnotify, and v4l2loopback (via RPM Fusion Free if needed).
#   2. Installs permanent firewalld service (packaging/roasd-firewalld.xml) for
#      ports 47890-47896 (excluding loopback-only 47892) and reloads cleanly.
#   3. Configures persistent v4l2loopback virtual webcam at /dev/video10
#      with card label "Roasd S24 FE Webcam".
#   4. Builds desktop-daemon (cargo build --release) & desktop-ui (npm ci && npm run build).
#   5. Installs and starts the systemd --user service (packaging/roasd.service).
# ==============================================================================

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

SKIP_BUILD=0
SKIP_V4L2=0
SKIP_FIREWALL=0

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
BOLD='\033[1m'
NC='\033[0m'

log_step() { echo -e "\n${BOLD}${BLUE}==> $*${NC}"; }
log_info() { echo -e "${BLUE}[roasd-setup]${NC} $*"; }
log_ok()   { echo -e "${GREEN}[roasd-setup]${NC} $*"; }
log_warn() { echo -e "${YELLOW}[roasd-setup]${NC} $*"; }
log_err()  { echo -e "${RED}[roasd-setup]${NC} $*" >&2; }

usage() {
    cat <<'EOF'
Roasd-Mobile Fedora Kurulum Scripti (Idempotent)

Kullanım:
  ./scripts/fedora-setup.sh [seçenekler]

Seçenekler:
  --skip-build      desktop-daemon ve desktop-ui derleme adımını atlar
  --skip-v4l2       v4l2loopback sanal kamera kurulumunu atlar
  --skip-firewall   firewalld kural yapılandırmasını atlar
  -h, --help        Bu yardım mesajını gösterir
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --skip-build)    SKIP_BUILD=1; shift ;;
        --skip-v4l2)     SKIP_V4L2=1; shift ;;
        --skip-firewall) SKIP_FIREWALL=1; shift ;;
        -h|--help)       usage; exit 0 ;;
        *)               log_err "Bilinmeyen seçenek: $1"; usage; exit 1 ;;
    esac
done

if [[ "${EUID}" -eq 0 ]]; then
    log_err "Bu scripti doğrudan root olarak çalıştırmayın. Normal kullanıcı ile çalıştırın; gerektiğinde sudo istenecektir."
    exit 1
fi

if [[ ! -f /etc/fedora-release ]]; then
    log_warn "Bu sistem Fedora gibi görünmüyor (/etc/fedora-release yok). Yine de devam ediliyor..."
fi

FEDORA_VER="$(rpm -E %fedora 2>/dev/null || echo '41')"
DESKTOP_ENV="${XDG_CURRENT_DESKTOP:-unknown}"
VIRT_ENV="$(systemd-detect-virt 2>/dev/null || echo 'none')"

log_step "Roasd-Mobile Fedora Kurulumu Başlatılıyor"
log_info "Fedora sürümü   : ${FEDORA_VER}"
log_info "Masaüstü ortamı : ${DESKTOP_ENV}"
log_info "Sanallaştırma   : ${VIRT_ENV}"
log_info "Proje dizini    : ${REPO_ROOT}"

if [[ "${VIRT_ENV}" == "oracle" ]]; then
    log_info "VirtualBox VM algılandı. Ağ adaptörünün Bridged (Köprü) ve USB 3.0 (xHCI) açık olduğundan emin olun."
fi

# Cache sudo credentials upfront
sudo -v

# ------------------------------------------------------------------------------
# 1. Fedora System Packages (GNOME & KDE Spin compatible)
# ------------------------------------------------------------------------------
log_step "1/6 — Sistem Paketleri ve Bağımlılıklar (dnf)"

CORE_PKGS=(
    gcc
    gcc-c++
    make
    pkg-config
    openssl-devel
    android-tools
    pipewire-utils
    wireplumber
    pulseaudio-utils
    wl-clipboard
    ydotool
    wtype
    libnotify
    bluez
    v4l-utils
    curl
    git
    nodejs
    npm
)

log_info "Temel Fedora paketleri kuruluyor (idempotent)..."
sudo dnf install -y "${CORE_PKGS[@]}"

# Optional desktop-specific helpers (non-fatal)
if [[ "${DESKTOP_ENV,,}" == *"kde"* ]]; then
    sudo dnf install -y qt6-qttools || sudo dnf install -y qt5-qttools || true
elif [[ "${DESKTOP_ENV,,}" == *"gnome"* ]]; then
    sudo dnf install -y glib2 || true
fi

# scrcpy installation (default repo or COPR zeno/scrcpy fallback)
if command -v scrcpy >/dev/null 2>&1; then
    log_ok "scrcpy zaten kurulu: $(scrcpy --version | head -n 1)"
else
    log_info "scrcpy kuruluyor..."
    if ! sudo dnf install -y scrcpy 2>/dev/null; then
        log_warn "scrcpy varsayılan depoda bulunamadı; zeno/scrcpy COPR deposu deneniyor..."
        if sudo dnf install -y dnf-plugins-core && sudo dnf copr enable -y zeno/scrcpy && sudo dnf install -y scrcpy; then
            log_ok "scrcpy COPR üzerinden kuruldu."
        else
            log_warn "scrcpy otomatik kurulamadı. Modül 06 yerel TCP 47894 akışıyla çalışmaya devam eder; scrcpy'yi daha sonra elle kurabilirsiniz."
        fi
    else
        log_ok "scrcpy başarıyla kuruldu."
    fi
fi

# ------------------------------------------------------------------------------
# 2. Rust Toolchain (rustup preferred, dnf fallback)
# ------------------------------------------------------------------------------
log_step "2/6 — Rust Toolchain (rustup / cargo)"

if [[ -f "${HOME}/.cargo/env" ]]; then
    # shellcheck disable=SC1091
    source "${HOME}/.cargo/env"
fi

if command -v cargo >/dev/null 2>&1 && command -v rustc >/dev/null 2>&1; then
    log_ok "Rust zaten kurulu: $(rustc --version) / $(cargo --version)"
else
    log_info "Rust toolchain rustup üzerinden kuruluyor..."
    if curl --proto '=https' --tlsv1.2 -sSf https://sh.rustup.rs | sh -s -- -y --default-toolchain stable --profile minimal; then
        # shellcheck disable=SC1091
        source "${HOME}/.cargo/env"
        log_ok "rustup kurulumu tamamlandı: $(rustc --version)"
    else
        log_warn "rustup indirilemedi, Fedora dnf 'rust cargo' paketine geçiliyor..."
        sudo dnf install -y rust cargo
        log_ok "Fedora Rust paketleri kuruldu: $(rustc --version)"
    fi
fi

# ------------------------------------------------------------------------------
# 3. v4l2loopback Virtual Webcam (/dev/video10 — "Roasd S24 FE Webcam")
# ------------------------------------------------------------------------------
if [[ "${SKIP_V4L2}" -eq 0 ]]; then
    log_step "3/6 — v4l2loopback Sanal Webcam Yapılandırması (/dev/video10)"

    # Enable RPM Fusion Free if v4l2loopback is not yet installed
    if ! rpm -q v4l2loopback >/dev/null 2>&1 && ! rpm -q akmod-v4l2loopback >/dev/null 2>&1; then
        if ! rpm -q rpmfusion-free-release >/dev/null 2>&1; then
            log_info "RPM Fusion Free deposu etkinleştiriliyor (Fedora ${FEDORA_VER})..."
            sudo dnf install -y \
                "https://mirrors.rpmfusion.org/free/fedora/rpmfusion-free-release-${FEDORA_VER}.noarch.rpm" \
                || log_warn "RPM Fusion Free eklenemedi; ağ bağlantısını kontrol edin."
        fi
        log_info "v4l2loopback ve akmods bağımlılıkları kuruluyor..."
        sudo dnf install -y "kernel-devel-$(uname -r)" kernel-headers akmods v4l2loopback || \
            sudo dnf install -y kernel-devel kernel-headers akmods v4l2loopback || \
            log_warn "v4l2loopback paketi kurulamadı; çekirdek sürümü ile uyumlu RPM Fusion paketlerini kontrol edin."
    else
        log_ok "v4l2loopback paketleri zaten kurulu."
    fi

    # Persist module autoload & options
    echo "v4l2loopback" | sudo tee /etc/modules-load.d/roasd-v4l2loopback.conf >/dev/null
    cat <<'EOF' | sudo tee /etc/modprobe.d/roasd-v4l2loopback.conf >/dev/null
# Roasd-Mobile Module M07: Samsung Galaxy S24 FE Virtual Webcam
options v4l2loopback video_nr=10 card_label="Roasd S24 FE Webcam" exclusive_caps=1 max_buffers=4
EOF

    # Ensure current user belongs to video & input groups (webcam + ydotool uinput)
    for grp in video input; do
        if getent group "${grp}" >/dev/null 2>&1; then
            if ! id -nG "${USER}" | grep -qw "${grp}"; then
                sudo usermod -aG "${grp}" "${USER}"
                log_info "Kullanıcı '${USER}' -> '${grp}' grubuna eklendi (oturum yenileme gerekebilir)."
            fi
        fi
    done

    # Build akmod if kernel module is not yet present for running kernel
    if ! modinfo v4l2loopback >/dev/null 2>&1; then
        if command -v akmods >/dev/null 2>&1; then
            log_info "akmods ile v4l2loopback çekirdek modülü derleniyor..."
            sudo akmods --force || true
        fi
    fi

    # Load or reload v4l2loopback cleanly to expose /dev/video10
    if modinfo v4l2loopback >/dev/null 2>&1; then
        if [[ ! -e /dev/video10 ]]; then
            if lsmod | grep -q '^v4l2loopback'; then
                sudo modprobe -r v4l2loopback || true
            fi
            if sudo modprobe v4l2loopback video_nr=10 card_label="Roasd S24 FE Webcam" exclusive_caps=1 max_buffers=4; then
                log_ok "Sanal kamera etkin: /dev/video10 (Roasd S24 FE Webcam)"
            else
                log_warn "modprobe v4l2loopback başarısız oldu (Secure Boot açık olabilir; MOK imzalama veya reboot gerekebilir)."
            fi
        else
            log_ok "/dev/video10 zaten mevcut."
        fi
    else
        log_warn "v4l2loopback çekirdek modülü mevcut çekirdek ($(uname -r)) için hazır değil. Sistem yeniden başlatıldığında akmods otomatik derleyecektir."
    fi
else
    log_step "3/6 — v4l2loopback Atlandı (--skip-v4l2)"
fi

# ------------------------------------------------------------------------------
# 4. firewalld Permanent Configuration (ports 47890-47896)
# ------------------------------------------------------------------------------
if [[ "${SKIP_FIREWALL}" -eq 0 ]]; then
    log_step "4/6 — firewalld Kalıcı Port Yapılandırması (47890-47896)"

    FW_XML_SRC="${REPO_ROOT}/packaging/roasd-firewalld.xml"
    FW_XML_DST="/etc/firewalld/services/roasd.xml"

    if [[ ! -f "${FW_XML_SRC}" ]]; then
        log_err "Eksik dosya: ${FW_XML_SRC}"
        exit 1
    fi

    if command -v firewall-cmd >/dev/null 2>&1; then
        sudo systemctl enable --now firewalld >/dev/null 2>&1 || true

        sudo install -m 0644 -o root -g root "${FW_XML_SRC}" "${FW_XML_DST}"
        if command -v restorecon >/dev/null 2>&1; then
            sudo restorecon -F "${FW_XML_DST}" >/dev/null 2>&1 || true
        fi

        sudo firewall-cmd --reload
        if ! sudo firewall-cmd --permanent --query-service=roasd >/dev/null 2>&1; then
            sudo firewall-cmd --permanent --add-service=roasd
        fi
        sudo firewall-cmd --reload

        log_ok "firewalld 'roasd' servisi kalıcı olarak etkinleştirildi:"
        sudo firewall-cmd --info-service=roasd
    else
        log_warn "firewall-cmd bulunamadı; firewalld kurulu değilse 47890-47896 portlarına manuel izin verin."
    fi
else
    log_step "4/6 — firewalld Yapılandırması Atlandı (--skip-firewall)"
fi

# ------------------------------------------------------------------------------
# 5. Build desktop-daemon (Rust) & desktop-ui (Vite/TS)
# ------------------------------------------------------------------------------
mkdir -p "${HOME}/.local/bin" \
         "${HOME}/.local/share/roasd/ui" \
         "${HOME}/.config/systemd/user" \
         "${HOME}/RoasdDrop" \
         "${HOME}/Pictures/RoasdScreenshots"

if [[ "${SKIP_BUILD}" -eq 0 ]]; then
    log_step "5/6 — desktop-daemon ve desktop-ui Derleniyor"

    # Build Rust daemon
    if [[ -f "${REPO_ROOT}/desktop-daemon/Cargo.toml" ]]; then
        log_info "Rust workspace derleniyor (cargo build --release)..."
        (
            cd "${REPO_ROOT}/desktop-daemon"
            cargo build --release
        )

        DAEMON_BIN=""
        if [[ -x "${REPO_ROOT}/desktop-daemon/target/release/roasd-daemon" ]]; then
            DAEMON_BIN="${REPO_ROOT}/desktop-daemon/target/release/roasd-daemon"
        elif [[ -x "${REPO_ROOT}/desktop-daemon/target/release/roasd" ]]; then
            DAEMON_BIN="${REPO_ROOT}/desktop-daemon/target/release/roasd"
        fi

        if [[ -n "${DAEMON_BIN}" ]]; then
            install -m 0755 "${DAEMON_BIN}" "${HOME}/.local/bin/roasd-daemon"
            ln -sfn "${HOME}/.local/bin/roasd-daemon" "${HOME}/.local/bin/roasd"
            log_ok "Daemon kuruldu: ${HOME}/.local/bin/roasd-daemon"
        else
            log_err "Derlenen binary bulunamadı (target/release/roasd-daemon veya target/release/roasd)."
            exit 1
        fi
    else
        log_warn "desktop-daemon/Cargo.toml bulunamadı, Rust derleme atlandı."
    fi

    # Build Desktop UI
    if [[ -f "${REPO_ROOT}/desktop-ui/package.json" ]]; then
        log_info "Desktop UI derleniyor..."
        (
            cd "${REPO_ROOT}/desktop-ui"
            if [[ -f package-lock.json ]]; then
                npm ci
            else
                npm install
            fi
            npm run build
        )

        if [[ -d "${REPO_ROOT}/desktop-ui/dist" ]]; then
            rm -rf "${HOME}/.local/share/roasd/ui"
            mkdir -p "${HOME}/.local/share/roasd/ui"
            cp -a "${REPO_ROOT}/desktop-ui/dist/." "${HOME}/.local/share/roasd/ui/"
            log_ok "Desktop UI kuruldu: ${HOME}/.local/share/roasd/ui"
        else
            log_warn "desktop-ui/dist dizini oluşmadı."
        fi
    else
        log_warn "desktop-ui/package.json bulunamadı, UI derleme atlandı."
    fi
else
    log_step "5/6 — Derleme Adımı Atlandı (--skip-build)"
fi

# ------------------------------------------------------------------------------
# 6. systemd --user Service & Supporting Daemons
# ------------------------------------------------------------------------------
log_step "6/6 — systemd Kullanıcı Servisi (roasd.service)"

SERVICE_SRC="${REPO_ROOT}/packaging/roasd.service"
SERVICE_DST="${HOME}/.config/systemd/user/roasd.service"

if [[ ! -f "${SERVICE_SRC}" ]]; then
    log_err "Eksik dosya: ${SERVICE_SRC}"
    exit 1
fi

install -m 0644 "${SERVICE_SRC}" "${SERVICE_DST}"

# Enable Bluetooth service if present (non-fatal in VM without BT adapter)
sudo systemctl enable --now bluetooth.service >/dev/null 2>&1 || true

# Enable ydotool user service if packaged on this Fedora version
if systemctl --user list-unit-files 2>/dev/null | grep -q '^ydotool\.service'; then
    systemctl --user enable --now ydotool.service >/dev/null 2>&1 || true
fi

if systemctl --user daemon-reload >/dev/null 2>&1; then
    systemctl --user enable roasd.service
    if [[ -x "${HOME}/.local/bin/roasd-daemon" ]]; then
        systemctl --user restart roasd.service
        log_ok "roasd.service başlatıldı ve oturum açılışında otomatik çalışacak şekilde ayarlandı."
    else
        log_warn "roasd.service etkinleştirildi ancak ~/.local/bin/roasd-daemon henüz yok (--skip-build kullanıldı)."
    fi
else
    log_warn "systemd --user oturum veriyoluna erişilemedi (headless SSH olabilir). Masaüstü oturumunda şu komutu çalıştırın:"
    echo "  systemctl --user daemon-reload && systemctl --user enable --now roasd.service"
fi

# Ensure ~/.local/bin is executable on PATH reminder
chmod +x "${REPO_ROOT}/scripts/adb-tunnel.sh" 2>/dev/null || true

log_step "Kurulum Tamamlandı!"
cat <<EOF
  • Kontrol Paneli (Yerel Web UI) : http://127.0.0.1:47892
  • Servis Durumu                 : systemctl --user status roasd.service
  • Canlı Günlükler               : journalctl --user -u roasd.service -f
  • USB-C Fallback (S24 FE)       : ./scripts/adb-tunnel.sh
  • Drop Zone Klasörleri          : ~/RoasdDrop  ve  ~/Pictures/RoasdScreenshots
  • Sanal Webcam Cihazı           : /dev/video10 ("Roasd S24 FE Webcam")

Not: 'video' veya 'input' grubuna yeni eklendiyseniz değişikliklerin etkin olması için oturumu kapatıp açın.
EOF
