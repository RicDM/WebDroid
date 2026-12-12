#!/bin/bash
set -e

# Resolve o caminho absoluto do projeto no exato momento da execução
PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
APP_DIR="${PROJECT_DIR}/desktop-receiver"

# Cores para output
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
CYAN='\033[0;36m'
NC='\033[0m' # No Color
BOLD='\033[1m'

print_header() {
    echo ""
    echo -e "${CYAN}${BOLD}╔══════════════════════════════════════════╗${NC}"
    echo -e "${CYAN}${BOLD}║       Instalador do WebDroid (Linux)      ║${NC}"
    echo -e "${CYAN}${BOLD}╚══════════════════════════════════════════╝${NC}"
    echo ""
}

print_step() {
    echo -e "${BLUE}${BOLD}[$1]${NC} $2"
}

print_ok() {
    echo -e "  ${GREEN}✔${NC} $1"
}

print_warn() {
    echo -e "  ${YELLOW}⚠${NC} $1"
}

print_error() {
    echo -e "  ${RED}✘${NC} $1"
}

print_header

# Verifica se está rodando com sudo
if [ "$EUID" -ne 0 ]; then
    print_error "Por favor, rode o script com sudo para instalar as dependências do sistema."
    echo -e "  Exemplo: ${BOLD}sudo ./install.sh${NC}"
    exit 1
fi

# Detecta o usuário real (quem chamou sudo)
REAL_USER="${SUDO_USER:-$USER}"
USER_HOME=$(eval echo ~${REAL_USER})

# ─────────────────────────────────────────────
# Detecta a distribuição via /etc/os-release
# ─────────────────────────────────────────────
print_step "1/6" "Detectando sistema operacional..."

DISTRO_ID="unknown"
DISTRO_NAME="Distribuição Desconhecida"
DISTRO_FAMILY="unknown"

if [ -f /etc/os-release ]; then
    source /etc/os-release
    DISTRO_ID="${ID,,}"
    DISTRO_NAME="${PRETTY_NAME:-$NAME}"

    # Detecta a família da distro
    case "$DISTRO_ID" in
        ubuntu|debian|linuxmint|pop|elementary|zorin|neon|kali|mx|lmde)
            DISTRO_FAMILY="debian"
            ;;
        fedora|rhel|centos|rocky|alma|nobara)
            DISTRO_FAMILY="fedora"
            ;;
        arch|manjaro|endeavouros|garuda|cachyos|artix|arcolinux)
            DISTRO_FAMILY="arch"
            ;;
        opensuse*|suse*)
            DISTRO_FAMILY="suse"
            ;;
        void)
            DISTRO_FAMILY="void"
            ;;
        *)
            # Tenta detectar pela presença de ID_LIKE
            if [ -n "${ID_LIKE}" ]; then
                case "${ID_LIKE,,}" in
                    *arch*) DISTRO_FAMILY="arch" ;;
                    *debian*|*ubuntu*) DISTRO_FAMILY="debian" ;;
                    *fedora*|*rhel*) DISTRO_FAMILY="fedora" ;;
                    *suse*) DISTRO_FAMILY="suse" ;;
                esac
            fi
            ;;
    esac
fi

# Fallback: detecta pelo gerenciador de pacotes
if [ "$DISTRO_FAMILY" = "unknown" ]; then
    if command -v pacman &>/dev/null; then
        DISTRO_FAMILY="arch"
    elif command -v apt-get &>/dev/null; then
        DISTRO_FAMILY="debian"
    elif command -v dnf &>/dev/null; then
        DISTRO_FAMILY="fedora"
    elif command -v zypper &>/dev/null; then
        DISTRO_FAMILY="suse"
    elif command -v xbps-install &>/dev/null; then
        DISTRO_FAMILY="void"
    fi
fi

if [ "$DISTRO_FAMILY" = "unknown" ]; then
    print_error "Não foi possível detectar a sua distribuição Linux."
    echo "  Distribuições suportadas: Arch, Debian/Ubuntu, Fedora, openSUSE, Void"
    echo "  Por favor, instale as dependências manualmente e rode novamente."
    exit 1
fi

print_ok "Sistema detectado: ${BOLD}${DISTRO_NAME}${NC} (família: ${DISTRO_FAMILY})"

# ─────────────────────────────────────────────
# Instala dependências
# ─────────────────────────────────────────────
print_step "2/6" "Instalando dependências do sistema..."

# Função auxiliar para checar se um comando existe
check_cmd() {
    command -v "$1" &>/dev/null
}

install_packages() {
    case "$DISTRO_FAMILY" in
        debian)
            apt-get update -qq
            apt-get install -y -qq \
                v4l2loopback-dkms \
                python3-gi gir1.2-appindicator3-0.1 python3-pil python3-pystray \
                cargo adb ffmpeg \
                gstreamer1.0-plugins-good gstreamer1.0-plugins-bad gstreamer1.0-plugins-ugly \
                gstreamer1.0-libav libgstreamer1.0-dev libgstreamer-plugins-base1.0-dev \
                2>&1 | tail -5
            ;;
        fedora)
            dnf install -y -q \
                v4l2loopback \
                python3-gobject libappindicator-gtk3 python3-pillow python3-pystray \
                cargo android-tools ffmpeg \
                gstreamer1-plugins-good gstreamer1-plugins-bad-free gstreamer1-plugins-ugly \
                gstreamer1-libav gstreamer1-devel gstreamer1-plugins-base-devel \
                2>&1 | tail -5
            ;;
        arch)
            # No Arch, instalar GStreamer separadamente para evitar conflitos de partial upgrade
            CORE_PKGS="v4l2loopback-dkms python-gobject libappindicator python-pillow python-pystray rust android-tools ffmpeg"
            GST_PKGS="gstreamer gst-plugins-good gst-plugins-bad gst-plugins-ugly gst-libav"

            # Verifica linux-headers para o kernel em uso
            KERNEL_VERSION=$(uname -r)
            if [[ "$KERNEL_VERSION" == *cachyos-lts* ]]; then
                HEADERS_PKG="linux-cachyos-lts-headers"
            elif [[ "$KERNEL_VERSION" == *cachyos* ]]; then
                HEADERS_PKG="linux-cachyos-headers"
            elif [[ "$KERNEL_VERSION" == *zen* ]]; then
                HEADERS_PKG="linux-zen-headers"
            elif [[ "$KERNEL_VERSION" == *lts* ]]; then
                HEADERS_PKG="linux-lts-headers"
            elif [[ "$KERNEL_VERSION" == *hardened* ]]; then
                HEADERS_PKG="linux-hardened-headers"
            else
                HEADERS_PKG="linux-headers"
            fi

            # Verifica se linux-headers está instalado
            if ! pacman -Q "$HEADERS_PKG" &>/dev/null 2>&1; then
                print_warn "O pacote ${BOLD}${HEADERS_PKG}${NC} é necessário para compilar o módulo v4l2loopback."
                CORE_PKGS="$HEADERS_PKG $CORE_PKGS"
            fi

            # Instala pacotes core
            pacman -S --needed --noconfirm $CORE_PKGS 2>&1 | grep -E "^(instalando|atenção|nada)" || true

            # Instala GStreamer separadamente (pode falhar em partial upgrade)
            # Verificar se já estão instalados
            GST_MISSING=""
            for pkg in $GST_PKGS; do
                if ! pacman -Q "$pkg" &>/dev/null 2>&1; then
                    GST_MISSING="$GST_MISSING $pkg"
                fi
            done

            if [ -n "$GST_MISSING" ]; then
                print_warn "Pacotes GStreamer faltando:${GST_MISSING}"
                if ! pacman -S --needed --noconfirm $GST_MISSING 2>&1; then
                    print_warn "Falha ao instalar pacotes do GStreamer. Isso pode acontecer se houver"
                    print_warn "atualizações parciais pendentes. Rode ${BOLD}sudo pacman -Syu${NC} primeiro."
                    print_warn "O instalador continuará, mas o receptor pode não funcionar sem o GStreamer."
                fi
            else
                print_ok "GStreamer já instalado."
            fi
            ;;
        suse)
            zypper install -y \
                v4l2loopback-kmp-default \
                python3-gobject python3-Pillow python3-pystray \
                cargo ffmpeg \
                gstreamer-plugins-good gstreamer-plugins-bad gstreamer-plugins-ugly \
                gstreamer-plugins-libav \
                2>&1 | tail -5
            ;;
        void)
            xbps-install -y \
                v4l2loopback-dkms \
                python3-gobject python3-Pillow python3-pystray \
                rust android-tools ffmpeg \
                gst-plugins-good1 gst-plugins-bad1 gst-plugins-ugly1 \
                gst-libav \
                2>&1 | tail -5
            ;;
    esac
}

install_packages
print_ok "Dependências instaladas."

# ─────────────────────────────────────────────
# Configura o v4l2loopback
# ─────────────────────────────────────────────
print_step "3/6" "Configurando câmera virtual (v4l2loopback)..."

echo 'options v4l2loopback video_nr=3 card_label="WebDroid Camera" exclusive_caps=1' > /etc/modprobe.d/webdroid.conf

# Garante que o módulo carrega no boot
MODULES_FILE="/etc/modules-load.d/webdroid.conf"
if [ ! -f "$MODULES_FILE" ] || ! grep -q "v4l2loopback" "$MODULES_FILE" 2>/dev/null; then
    echo "v4l2loopback" > "$MODULES_FILE"
fi

# Recarrega o módulo (ignora erro se estiver em uso)
if modprobe -r v4l2loopback 2>/dev/null; then
    modprobe v4l2loopback
    print_ok "Módulo v4l2loopback carregado em /dev/video3"
else
    modprobe v4l2loopback 2>/dev/null || true
    print_warn "Módulo v4l2loopback está em uso. As configurações serão aplicadas após reiniciar."
fi

# ─────────────────────────────────────────────
# Compila o receptor Rust
# ─────────────────────────────────────────────
print_step "4/6" "Compilando o receptor (Rust)..."

cd "$APP_DIR"
sudo -u "$REAL_USER" bash -c "export PATH=\"\$HOME/.cargo/bin:\$PATH\"; cargo build --release" 2>&1 | tail -3
print_ok "Receptor compilado com sucesso."

# Copia o backend compilado para o binário do usuário
mkdir -p "${USER_HOME}/.local/bin"
killall webdroid-backend 2>/dev/null || true
pkill -f tray_app.py 2>/dev/null || true
cp target/release/desktop-receiver "${USER_HOME}/.local/bin/webdroid-backend"
chown "$REAL_USER":"$REAL_USER" "${USER_HOME}/.local/bin/webdroid-backend"
chmod +x "${USER_HOME}/.local/bin/webdroid-backend"
print_ok "Backend instalado em ~/.local/bin/webdroid-backend"

# ─────────────────────────────────────────────
# Cria wrapper e atalho .desktop
# ─────────────────────────────────────────────
print_step "5/6" "Criando atalho no menu de aplicativos..."

WRAPPER_SCRIPT="${USER_HOME}/.local/bin/webdroid-tray"
mkdir -p "${USER_HOME}/.local/bin"

cat << EOF > "$WRAPPER_SCRIPT"
#!/bin/bash
# Redireciona as portas TCP via ADB para a comunicação USB
adb forward tcp:54321 tcp:54321 2>/dev/null || true
adb forward tcp:54322 tcp:54322 2>/dev/null || true

cd "$APP_DIR" || exit 1
if [ -d "venv" ]; then
    source venv/bin/activate
fi
exec python3 tray_app.py "\$@"
EOF

chmod +x "$WRAPPER_SCRIPT"
chown "$REAL_USER":"$REAL_USER" "$WRAPPER_SCRIPT"

DESKTOP_FILE="${USER_HOME}/.local/share/applications/webdroid.desktop"
mkdir -p "${USER_HOME}/.local/share/applications"

cat << EOF > "$DESKTOP_FILE"
[Desktop Entry]
Version=1.0
Name=WebDroid
Comment=Use seu celular Android como webcam
Exec=$WRAPPER_SCRIPT
Path=$APP_DIR
Icon=camera-web
Terminal=false
Type=Application
Categories=AudioVideo;Video;
StartupNotify=false
EOF

chown "$REAL_USER":"$REAL_USER" "$DESKTOP_FILE"
print_ok "Atalho criado: ${BOLD}WebDroid${NC} no menu de aplicativos."

# ─────────────────────────────────────────────
# Atualiza cache de aplicativos
# ─────────────────────────────────────────────
print_step "6/6" "Atualizando cache do sistema..."

# Atualiza a base de dados de desktop entries
if check_cmd update-desktop-database; then
    sudo -u "$REAL_USER" update-desktop-database "${USER_HOME}/.local/share/applications/" 2>/dev/null || true
fi

# Atualiza o cache do KDE (se aplicável)
if check_cmd kbuildsycoca6; then
    sudo -u "$REAL_USER" kbuildsycoca6 2>/dev/null || true
elif check_cmd kbuildsycoca5; then
    sudo -u "$REAL_USER" kbuildsycoca5 2>/dev/null || true
fi

print_ok "Cache atualizado."

# ─────────────────────────────────────────────
# Finalização
# ─────────────────────────────────────────────
echo ""
echo -e "${GREEN}${BOLD}╔══════════════════════════════════════════╗${NC}"
echo -e "${GREEN}${BOLD}║     Instalação Concluída com Sucesso!     ║${NC}"
echo -e "${GREEN}${BOLD}╚══════════════════════════════════════════╝${NC}"
echo ""
echo -e "  ${BOLD}Como usar:${NC}"
echo -e "  1. Abra o menu de aplicativos e procure por ${CYAN}${BOLD}WebDroid${NC}"
echo -e "  2. O ícone aparecerá na bandeja do sistema (perto do relógio)"
echo -e "  3. Conecte o celular via USB ou Wi-Fi e abra o app WebDroid"
echo -e "  4. Selecione '${CYAN}WebDroid Camera${NC}' no Google Meet, Zoom ou OBS"
echo ""
