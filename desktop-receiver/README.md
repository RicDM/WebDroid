# WebDroid Desktop Receiver

This directory contains the desktop receiver scripts that will grab the video stream from the Android phone and inject it into a virtual webcam on Linux.

## Requirements

1. **v4l2loopback:** This kernel module is required to create a virtual webcam device.
2. **ffmpeg:** Used to decode the network stream and write it to the virtual webcam.

### Installation (Ubuntu/Debian)

```bash
sudo apt update
sudo apt install v4l2loopback-dkms v4l2loopback-utils ffmpeg adb
```

### Setup Virtual Camera

Load the v4l2loopback module with specific settings for the virtual camera:

```bash
sudo modprobe v4l2loopback devices=1 video_nr=10 card_label="WebDroid Camera" exclusive_caps=1
```
*(This creates `/dev/video10`)*

## Running the Receiver

Once the Android app is running and connected via USB, we use `adb forward` to forward the device's TCP port to the PC, and then read the stream.

### Step 1: Forward Port
```bash
adb forward tcp:8080 tcp:8080
```

### Step 2: Receive and Inject Stream
```bash
./start_receiver.sh
```
