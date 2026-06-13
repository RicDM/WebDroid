#!/bin/bash

# WebDroid Desktop Receiver Script

# Configurações padrão
PORT=8080
VIDEO_DEV="/dev/video10"

echo "==================================="
echo "WebDroid Receiver"
echo "Aguardando conexão no porto $PORT..."
echo "Injetando no dispositivo $VIDEO_DEV"
echo "==================================="

# Certifique-se de que o v4l2loopback está carregado.
if [ ! -e "$VIDEO_DEV" ]; then
    echo "Erro: Dispositivo $VIDEO_DEV não encontrado."
    echo "Por favor, carregue o módulo v4l2loopback primeiro:"
    echo "sudo modprobe v4l2loopback devices=1 video_nr=10 card_label=\"WebDroid Camera\" exclusive_caps=1"
    exit 1
fi

# Usa o ffmpeg para ler o fluxo TCP (MJPEG na PoC) e injetar no v4l2loopback
# O -re (read input at native frame rate) não é usado aqui pois queremos o menor atraso possível do stream da rede.
ffmpeg -hide_banner -loglevel warning \
  -f mjpeg -i tcp://127.0.0.1:$PORT?listen=1 \
  -f v4l2 -vcodec rawvideo -pix_fmt yuv420p "$VIDEO_DEV"
