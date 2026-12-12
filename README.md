# WebDroid

WebDroid é uma solução de código aberto que permite transformar seu celular Android em uma webcam de alta qualidade (e sem fio/cabo USB) no seu computador Linux ou Windows. O diferencial do WebDroid é a sua leveza e a sua infraestrutura robusta, combinando o melhor do Android (CameraX, Codecs nativos em Hardware) com recepção nativa no Linux (GStreamer + Rust e v4l2loopback) e no Windows (Python + PyAV + pyvirtualcam).

## Funcionalidades

- **Zero Lag:** Transmissão usando HEVC via TCP para máxima fluidez.
- **Integração no Linux:** Cria um dispositivo de vídeo virtual (v4l2loopback) que é reconhecido nativamente por navegadores (Chrome, Firefox, Meet) e aplicativos de gravação (OBS Studio).
- **Sem configurações complexas no terminal:** Possui um aplicativo de bandeja (Tray Icon) no desktop e atalhos fáceis.
- **Suporte Moderno:** Utiliza Android CameraX para máxima compatibilidade com diversos smartphones (como a linha Xiaomi, Samsung, etc.).

## Instalação Rápida (Linux)

Clonando e instalando o sistema:

```bash
git clone https://github.com/SEU_USUARIO/WebDroid.git
cd WebDroid
sudo ./install.sh
```

O `install.sh` cuida de todas as dependências do sistema operativo, compila o código Rust e cria o atalho nos seus aplicativos.

## Instalação Rápida (Windows)

1. Certifique-se de ter **Python 3.11+** instalado e, para usar como webcam no Chrome/Meet/Zoom/Discord, tenha o **OBS Studio** (que inclui a *OBS Virtual Camera*) ou **UnityCapture** instalado.
2. Abra o PowerShell na pasta do projeto e execute:

```powershell
.\install.ps1
```

3. Inicie pelo atalho **WebDroid** na Área de Trabalho / Menu Iniciar, ou execute `desktop-receiver\run_webdroid.bat`.

## Como Usar

1. Inicie o "WebDroid" a partir do menu de aplicativos do Linux. Ele criará um ícone perto do relógio onde você pode gerenciar o receptor.
2. Certifique-se de que o celular está na mesma rede ou conectado via cabo (com depuração USB e ADB port forwarding, ou conectado no mesmo Wi-Fi).
3. Abra o app no celular e clique no botão de câmera.
4. Escolha a "WebDroid Camera" nas configurações de câmera do Google Meet, Zoom ou OBS.

## Arquitetura

O projeto é dividido em três módulos principais:
1. **`android-app`**: O aplicativo Kotlin que captura o feed da câmera via CameraX, codifica em H.265/HEVC e transmite na porta 54321.
2. **`desktop-receiver`**: Um binário em Rust super leve que lê o TCP da porta 54321 e injeta o frame de vídeo através do pipeline do GStreamer direto no `/dev/video3` criado pelo v4l2loopback.
3. **`tray_app.py`**: Um aplicativo Python GTK/AppIndicator para controle do receptor sem necessidade de abrir terminais.
