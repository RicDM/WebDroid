@echo off
setlocal
set "DLL=%~dp0drivers\UnityCaptureFilter64.dll"
net session >nul 2>&1
if %errorlevel% neq 0 (
    powershell -NoProfile -Command "Start-Process regsvr32 -ArgumentList '/s', '\"%DLL%\"' -Verb RunAs -Wait"
) else (
    regsvr32 /s "%DLL%"
)
if %errorlevel% equ 0 (
    echo UnityCapture registrado com sucesso! Pode abrir o WebDroid e selecionar "Unity Video Capture" no Google Meet.
) else (
    echo Falha ao registrar UnityCapture. Tente clicar com o botao direito e "Executar como administrador".
)
pause
