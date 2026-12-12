# WebDroid Windows Installer
$ErrorActionPreference = "Stop"

$RootDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$DesktopReceiverDir = Join-Path $RootDir "desktop-receiver"
$VenvDir = Join-Path $DesktopReceiverDir ".venv-win"
$ReqFile = Join-Path $DesktopReceiverDir "requirements-win.txt"

Write-Host "===================================" -ForegroundColor Cyan
Write-Host "  WebDroid - Instalador Windows" -ForegroundColor Cyan
Write-Host "===================================" -ForegroundColor Cyan

# 1. Verificar Python
if (-not (Get-Command python -ErrorAction SilentlyContinue)) {
    Write-Host "Erro: Python não encontrado no PATH." -ForegroundColor Red
    Write-Host "Instale o Python 3.11+ via Microsoft Store ou: winget install Python.Python.3.11" -ForegroundColor Yellow
    exit 1
}

$pyVersion = python --version
Write-Host "Python detectado: $pyVersion" -ForegroundColor Green

# 2. Criar venv e instalar dependências
if (-not (Test-Path $VenvDir)) {
    Write-Host "Criando ambiente virtual em $VenvDir..." -ForegroundColor Yellow
    python -m venv $VenvDir
}

$PipExe = Join-Path $VenvDir "Scripts\pip.exe"
$PythonwExe = Join-Path $VenvDir "Scripts\pythonw.exe"

Write-Host "Instalando dependências Python (PyAV, pyvirtualcam, pystray, customtkinter)..." -ForegroundColor Yellow
& $PipExe install --upgrade pip
& $PipExe install -r $ReqFile

# 3. Verificar Câmera Virtual (OBS Virtual Camera ou UnityCapture)
$obsDll = "C:\Program Files\obs-studio\data\obs-plugins\win-dshow\obs-virtualcam-module64.dll"
$obsClsid = "Registry::HKEY_CLASSES_ROOT\CLSID\{A3FCE0F5-3493-419F-958A-ABA1250EC20B}"
$unityClsid = "Registry::HKEY_CLASSES_ROOT\CLSID\{5C2CD55C-92AD-4999-8666-912BD3E70010}"

$hasVcam = (Test-Path $obsDll) -or (Test-Path $obsClsid) -or (Test-Path $unityClsid)
if ($hasVcam) {
    Write-Host "Driver de Câmera Virtual detectado!" -ForegroundColor Green
} else {
    Write-Host ""
    Write-Host "AVISO: Nenhum driver de Câmera Virtual (OBS Virtual Camera / UnityCapture) foi detectado." -ForegroundColor Yellow
    Write-Host "Sem ele, o Preview funciona normalmente, mas Chrome/Meet/Zoom não verão a 'OBS Virtual Camera'." -ForegroundColor Yellow
    if (Get-Command winget -ErrorAction SilentlyContinue) {
        $resp = Read-Host "Deseja instalar o OBS Studio agora via winget (inclui a OBS Virtual Camera)? (S/N)"
        if ($resp -match "^[SsYy]") {
            winget install -e --id OBSProject.OBSStudio
        }
    } else {
        Write-Host "Instale o OBS Studio (https://obsproject.com/) para habilitar a Câmera Virtual no Windows." -ForegroundColor Cyan
    }
}

# 4. Verificar ADB (opcional para modo USB)
$hasAdb = [bool](Get-Command adb -ErrorAction SilentlyContinue)
if (-not $hasAdb) {
    $sdkAdb = Join-Path $env:LOCALAPPDATA "Android\Sdk\platform-tools\adb.exe"
    $hasAdb = Test-Path $sdkAdb
}

if ($hasAdb) {
    Write-Host "ADB detectado (modo USB pronto)!" -ForegroundColor Green
} else {
    Write-Host ""
    Write-Host "INFO: ADB não encontrado (necessário apenas para conexão via cabo USB; Wi-Fi funciona sem ADB)." -ForegroundColor Gray
    if (Get-Command winget -ErrorAction SilentlyContinue) {
        $respAdb = Read-Host "Deseja instalar o Android Platform Tools (ADB) via winget? (S/N)"
        if ($respAdb -match "^[SsYy]") {
            winget install -e --id Google.PlatformTools
        }
    }
}

# 5. Criar atalho com ícone no Menu Iniciar (Meus Aplicativos)
$TrayScript = Join-Path $DesktopReceiverDir "tray_app_win.py"
$IconPath = Join-Path $DesktopReceiverDir "webdroid.ico"
$WshShell = New-Object -ComObject WScript.Shell

$StartMenuDir = Join-Path ([Environment]::GetFolderPath("Programs")) "WebDroid"
if (-not (Test-Path $StartMenuDir)) {
    New-Item -ItemType Directory -Path $StartMenuDir | Out-Null
}
$StartMenuShortcut = Join-Path $StartMenuDir "WebDroid.lnk"

$shortcut = $WshShell.CreateShortcut($StartMenuShortcut)
$shortcut.TargetPath = $PythonwExe
$shortcut.Arguments = "`"$TrayScript`" --settings"
$shortcut.WorkingDirectory = $DesktopReceiverDir
$shortcut.Description = "WebDroid - Webcam Android para Windows"
if (Test-Path $IconPath) {
    $shortcut.IconLocation = "$IconPath,0"
}
$shortcut.Save()

Write-Host ""
Write-Host "Instalação concluída com sucesso!" -ForegroundColor Green
Write-Host "Você pode iniciar o WebDroid pelo Menu Iniciar (procure por 'WebDroid') ou executando:" -ForegroundColor Cyan
Write-Host "  .\desktop-receiver\run_webdroid.bat" -ForegroundColor White
