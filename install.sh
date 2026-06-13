#!/bin/bash
set -e

echo "======================================"
echo "    Instalador do WebDroid (Linux)    "
echo "======================================"

# Verifica se está rodando com sudo para pacotes de sistema
if [ "$EUID" -ne 0 ]; then
  echo "Por favor, rode o script com sudo para instalar as dependências do sistema."
  echo "Exemplo: sudo ./install.sh"
  exit 1
fi

echo "[1/5] Instalando dependências do sistema (Debian/Ubuntu/Mint)..."
apt-get update
# v4l2loopback-dkms para a câmera virtual
# python3-gi, python3-gi-cairo, gir1.2-appindicator3-0.1 para o tray icon nativo no Linux funcionar perfeitamente
# python3-pil, python3-pystray para a bandeja
apt-get install -y v4l2loopback-dkms python3-gi gir1.2-appindicator3-0.1 python3-pil python3-pystray cargo adb ffmpeg gstreamer1.0-plugins-good gstreamer1.0-plugins-bad gstreamer1.0-plugins-ugly gstreamer1.0-libav libgstreamer1.0-dev libgstreamer-plugins-base1.0-dev

echo "[2/5] Configurando o v4l2loopback para /dev/video3..."
echo "options v4l2loopback video_nr=3 card_label=\"WebDroid Camera\" exclusive_caps=1" > /etc/modprobe.d/webdroid.conf
if ! grep -q "v4l2loopback" /etc/modules-load.d/modules.conf 2>/dev/null; then
    echo "v4l2loopback" >> /etc/modules-load.d/webdroid.conf
fi
# Recarrega o módulo
modprobe -r v4l2loopback || true
modprobe v4l2loopback

echo "[3/5] Compilando o receptor (Rust)..."
# Como estamos como sudo, vamos compilar como o usuário original se possível,
# senão o root será dono da pasta target.
USER_HOME=$(eval echo ~${SUDO_USER})
if [ -z "$SUDO_USER" ]; then
    USER_HOME=$HOME
fi

cd "$(dirname "$0")/desktop-receiver"
# Compila como o usuário original
sudo -u ${SUDO_USER:-$USER} cargo build --release

echo "[4/5] Configurando permissões e atalho do Tray App..."
# Cria um script de wrapper para lançar do .desktop
WRAPPER_SCRIPT="${USER_HOME}/.local/bin/webdroid-tray"
mkdir -p "${USER_HOME}/.local/bin"

cat << 'EOF' > "$WRAPPER_SCRIPT"
#!/bin/bash
# Lança o Tray App Python
cd "$(dirname "$0")"
APP_DIR="$(grep -oP '^Path=\K.*' ~/.local/share/applications/webdroid.desktop)"
cd "$APP_DIR" || exit 1
python3 tray_app.py
EOF

chmod +x "$WRAPPER_SCRIPT"
chown ${SUDO_USER:-$USER}:${SUDO_USER:-$USER} "$WRAPPER_SCRIPT"

echo "[5/5] Criando atalho no menu de aplicativos (Desktop Entry)..."
DESKTOP_FILE="${USER_HOME}/.local/share/applications/webdroid.desktop"
mkdir -p "${USER_HOME}/.local/share/applications"

cat << EOF > "$DESKTOP_FILE"
[Desktop Entry]
Version=1.0
Name=WebDroid
Comment=Câmera do Celular no PC
Exec=$WRAPPER_SCRIPT
Path=$(dirname "$0")/desktop-receiver
Icon=camera-web
Terminal=false
Type=Application
Categories=AudioVideo;Video;
EOF

chown ${SUDO_USER:-$USER}:${SUDO_USER:-$USER} "$DESKTOP_FILE"

echo "======================================"
echo " Instalação Concluída com Sucesso! "
echo "======================================"
echo "O atalho 'WebDroid' foi criado no seu menu de aplicativos do Linux."
echo "Você não precisará mais abrir pelo terminal!"
