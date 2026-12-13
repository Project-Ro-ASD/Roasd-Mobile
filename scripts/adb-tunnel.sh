#!/usr/bin/env bash
# ==============================================================================
# Roasd-Mobile — Samsung Galaxy S24 FE USB-C ADB Reverse Fallback Helper
# ==============================================================================
# Sets up local TCP reverse tunnels over USB-C so S24 FE reaches the Fedora
# daemon without Wi-Fi (or as an automatic M01 Multi-Transport fallback):
#   - tcp:47891 : TLS 1.3 Control & Data Channel (M01-M20)
#   - tcp:47892 : Desktop UI & Local API (optional companion access)
#   - tcp:47894 : Low-Latency Screen & Single-App Mirror (M06)
# ==============================================================================

set -euo pipefail

PORTS=(47891 47892 47894)
ACTION="setup"
DEVICE_SERIAL=""

RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m'

log_info()  { echo -e "${BLUE}[roasd-adb]${NC} $*"; }
log_ok()    { echo -e "${GREEN}[roasd-adb]${NC} $*"; }
log_warn()  { echo -e "${YELLOW}[roasd-adb]${NC} $*"; }
log_err()   { echo -e "${RED}[roasd-adb]${NC} $*" >&2; }

usage() {
    cat <<'EOF'
Kullanım / Usage:
  ./scripts/adb-tunnel.sh [seçenekler]

Seçenekler:
  (varsayılan)        S24 FE için 47891, 47892, 47894 portlarında adb reverse kurar
  --status            Aktif ADB cihazlarını ve reverse tünellerini listeler
  --remove | --stop   Roasd-Mobile ADB reverse kurallarını kaldırır
  --device <SERIAL>   Birden fazla cihaz bağlıysa hedef ADB seri numarasını seçer
  -h, --help          Bu yardım mesajını gösterir
EOF
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --status)
            ACTION="status"
            shift
            ;;
        --remove|--stop)
            ACTION="remove"
            shift
            ;;
        --device)
            if [[ $# -lt 2 ]]; then
                log_err "--device parametresi için bir seri numarası gereklidir."
                exit 1
            fi
            DEVICE_SERIAL="$2"
            shift 2
            ;;
        -h|--help)
            usage
            exit 0
            ;;
        *)
            log_err "Bilinmeyen parametre: $1"
            usage
            exit 1
            ;;
    esac
done

if ! command -v adb >/dev/null 2>&1; then
    log_err "'adb' bulunamadı. Fedora üzerinde kurmak için:"
    echo "  sudo dnf install -y android-tools"
    exit 1
fi

adb start-server >/dev/null 2>&1 || true

adb_cmd() {
    if [[ -n "$DEVICE_SERIAL" ]]; then
        adb -s "$DEVICE_SERIAL" "$@"
    else
        adb "$@"
    fi
}

check_device() {
    local devices_output
    devices_output="$(adb devices | tail -n +2 | sed '/^[[:space:]]*$/d')"

    if [[ -z "$devices_output" ]]; then
        log_err "Bağlı Android cihazı bulunamadı."
        echo "  Kontrol listesi:"
        echo "   1) Samsung Galaxy S24 FE USB-C kablosuyla takılı mı?"
        echo "   2) Telefon: Geliştirici Seçenekleri -> USB Hata Ayıklama açık mı?"
        echo "   3) VirtualBox VM: USB 3.0 (xHCI) + Samsung USB Passthrough etkin mi?"
        exit 1
    fi

    if echo "$devices_output" | grep -q $'\tunauthorized$'; then
        log_err "Cihaz yetkisiz (unauthorized) görünüyor."
        echo "  -> S24 FE ekranındaki 'USB hata ayıklamaya izin verilsin mi?' penceresini onaylayın."
        exit 1
    fi

    if echo "$devices_output" | grep -q $'\toffline$'; then
        log_warn "Cihaz offline durumda. USB kablosunu çıkarıp takın veya 'adb kill-server && adb start-server' deneyin."
        exit 1
    fi

    local ready_count
    ready_count="$(echo "$devices_output" | grep -c $'\tdevice$' || true)"
    if [[ "$ready_count" -eq 0 ]]; then
        log_err "Hazır durumda ADB cihazı bulunamadı:"
        echo "$devices_output"
        exit 1
    fi

    if [[ "$ready_count" -gt 1 && -z "$DEVICE_SERIAL" ]]; then
        log_err "Birden fazla cihaz bağlı ($ready_count adet). Lütfen '--device <SERIAL>' belirtin:"
        echo "$devices_output"
        exit 1
    fi

    local model
    model="$(adb_cmd shell getprop ro.product.model 2>/dev/null | tr -d '\r' || echo 'Android Device')"
    local android_ver
    android_ver="$(adb_cmd shell getprop ro.build.version.release 2>/dev/null | tr -d '\r' || echo '?')"
    log_ok "Hedef cihaz hazır: ${model} (Android ${android_ver})"
}

case "$ACTION" in
    status)
        log_info "Bağlı ADB cihazları:"
        adb devices -l
        echo ""
        if adb_cmd get-state >/dev/null 2>&1; then
            log_info "Aktif adb reverse tünelleri:"
            adb_cmd reverse --list || true
        fi
        ;;
    remove)
        check_device
        for port in "${PORTS[@]}"; do
            if adb_cmd reverse --remove "tcp:${port}" >/dev/null 2>&1; then
                log_ok "Tünel kaldırıldı: tcp:${port}"
            else
                log_warn "Kaldırılacak tünel bulunamadı: tcp:${port}"
            fi
        done
        ;;
    setup)
        check_device
        log_info "Roasd-Mobile USB-C reverse tünelleri kuruluyor..."
        for port in "${PORTS[@]}"; do
            adb_cmd reverse "tcp:${port}" "tcp:${port}"
            log_ok "  tcp:${port} (S24 FE localhost) -> tcp:${port} (Fedora)"
        done
        echo ""
        log_info "Doğrulama (adb reverse --list):"
        adb_cmd reverse --list
        echo ""
        log_ok "USB-C fallback hazır! S24 FE uygulamasında USB-ADB bağlantısı 127.0.0.1:47891 üzerinden otomatik bağlanacaktır."
        ;;
esac
