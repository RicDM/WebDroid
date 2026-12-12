import socket
import sys
import threading
import time
from typing import Callable, Optional

import av
import numpy as np

try:
    import pyvirtualcam
    HAS_PYVIRTUALCAM = True
except ImportError:
    pyvirtualcam = None
    HAS_PYVIRTUALCAM = False


VIDEO_PORT = 54321
CMD_PORT = 54322


class WinReceiver:
    """Low-latency Windows TCP H.265/HEVC receiver using PyAV (SLICE threading + I420) and pyvirtualcam."""

    def __init__(
        self,
        host: str = "127.0.0.1",
        on_status: Optional[Callable[[str, str], None]] = None,
        on_reply: Optional[Callable[[str], None]] = None,
        on_frame: Optional[Callable[[np.ndarray], None]] = None,
        on_vcam_status: Optional[Callable[[bool, str], None]] = None,
    ):
        self.host = host
        self.on_status = on_status
        self.on_reply = on_reply
        self.on_frame = on_frame
        self.on_vcam_status = on_vcam_status
        self.preview_active = False

        self._stop_event = threading.Event()
        self._thread: Optional[threading.Thread] = None
        self._cmd_lock = threading.Lock()
        self._cmd_sock: Optional[socket.socket] = None
        self._video_sock: Optional[socket.socket] = None

    def start(self):
        if self._thread is not None and self._thread.is_alive():
            return
        self._stop_event.clear()
        self._thread = threading.Thread(target=self._run_loop, daemon=True)
        self._thread.start()

    def stop(self):
        self._stop_event.set()
        self._close_sockets()
        if self._thread is not None:
            self._thread.join(timeout=3.0)
            self._thread = None

    def _close_sockets(self):
        with self._cmd_lock:
            if self._cmd_sock is not None:
                try:
                    self._cmd_sock.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass
                try:
                    self._cmd_sock.close()
                except OSError:
                    pass
                self._cmd_sock = None
        if self._video_sock is not None:
            try:
                self._video_sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                self._video_sock.close()
            except OSError:
                pass
            self._video_sock = None

    def send_cmd(self, cmd: str) -> bool:
        if not cmd.startswith("CMD:") or cmd.startswith("CMD:PREVIEW:"):
            return False
        payload = (cmd.strip() + "\n").encode("utf-8")
        with self._cmd_lock:
            if self._cmd_sock is None:
                return False
            try:
                self._cmd_sock.sendall(payload)
                return True
            except OSError:
                return False

    def _emit_status(self, status: str):
        if self.on_status:
            try:
                self.on_status(status, self.host)
            except Exception:
                pass

    def _emit_reply(self, line: str):
        if self.on_reply:
            try:
                self.on_reply(line)
            except Exception:
                pass

    def _emit_vcam_status(self, active: bool, info: str):
        if self.on_vcam_status:
            try:
                self.on_vcam_status(active, info)
            except Exception:
                pass

    def _connect_pair(self):
        v_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        c_sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        v_sock.settimeout(1.5)
        c_sock.settimeout(1.5)
        try:
            v_sock.connect((self.host, VIDEO_PORT))
            c_sock.connect((self.host, CMD_PORT))
            v_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            c_sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            v_sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 262144)
            v_sock.settimeout(5.0)
            c_sock.settimeout(None)
            return v_sock, c_sock
        except OSError:
            for s in (v_sock, c_sock):
                try:
                    s.close()
                except OSError:
                    pass
            return None, None

    def _cmd_reader_loop(self, cmd_sock: socket.socket):
        buf = b""
        try:
            while not self._stop_event.is_set():
                data = cmd_sock.recv(4096)
                if not data:
                    break
                buf += data
                while b"\n" in buf:
                    raw_line, buf = buf.split(b"\n", 1)
                    line = raw_line.decode("utf-8", errors="replace").strip()
                    if line:
                        self._emit_reply(line)
        except OSError:
            pass

    def _open_vcam(self, width: int, height: int):
        if not HAS_PYVIRTUALCAM:
            self._emit_vcam_status(False, "pyvirtualcam não instalado")
            return None
        try:
            cam = pyvirtualcam.Camera(
                width=width,
                height=height,
                fps=30,
                fmt=pyvirtualcam.PixelFormat.I420,
            )
            self._emit_vcam_status(True, cam.device)
            return cam
        except Exception as e:
            self._emit_vcam_status(False, str(e))
            return None

    def _run_loop(self):
        while not self._stop_event.is_set():
            v_sock, c_sock = self._connect_pair()
            if v_sock is None or c_sock is None:
                self._stop_event.wait(0.6)
                continue

            self._video_sock = v_sock
            with self._cmd_lock:
                self._cmd_sock = c_sock

            self._emit_status("connected")

            cmd_thread = threading.Thread(
                target=self._cmd_reader_loop, args=(c_sock,), daemon=True
            )
            cmd_thread.start()

            codec = av.CodecContext.create("hevc", "r")
            try:
                # SLICE threading avoids multi-frame buffering latency from FRAME threading
                codec.thread_type = "SLICE"
                codec.flags |= av.codec.context.Flags.low_delay
                codec.flags2 |= av.codec.context.Flags2.fast
            except Exception:
                pass

            cam = None
            cam_size = (0, 0)
            last_vcam_retry = 0.0
            last_preview_ts = 0.0

            try:
                while not self._stop_event.is_set():
                    try:
                        chunk = v_sock.recv(65536)
                    except socket.timeout:
                        continue
                    if not chunk:
                        break

                    try:
                        packets = codec.parse(chunk)
                    except av.AVError:
                        continue

                    for packet in packets:
                        try:
                            frames = codec.decode(packet)
                        except av.AVError:
                            continue

                        for frame in frames:
                            w, h = frame.width, frame.height
                            now = time.monotonic()

                            if (w, h) != cam_size:
                                if cam is not None:
                                    try:
                                        cam.close()
                                    except Exception:
                                        pass
                                    cam = None
                                cam_size = (w, h)
                                cam = self._open_vcam(w, h)
                                last_vcam_retry = now
                            elif cam is None and (now - last_vcam_retry) > 5.0:
                                cam = self._open_vcam(w, h)
                                last_vcam_retry = now

                            if cam is not None:
                                try:
                                    yuv = frame.to_ndarray(format="yuv420p")
                                    cam.send(yuv)
                                except Exception as e:
                                    self._emit_vcam_status(False, str(e))
                                    try:
                                        cam.close()
                                    except Exception:
                                        pass
                                    cam = None

                            if self.preview_active and self.on_frame is not None and (now - last_preview_ts) >= 0.030:
                                last_preview_ts = now
                                try:
                                    rgb = frame.to_ndarray(format="rgb24")
                                    self.on_frame(rgb)
                                except Exception:
                                    pass
            except OSError:
                pass
            finally:
                if cam is not None:
                    try:
                        cam.close()
                    except Exception:
                        pass
                self._close_sockets()
                self._emit_status("disconnected")

            if not self._stop_event.is_set():
                self._stop_event.wait(1.0)


def main():
    host = sys.argv[1] if len(sys.argv) > 1 else "127.0.0.1"
    print(f"WebDroid Windows Receiver started for host: {host}", flush=True)

    receiver = WinReceiver(
        host=host,
        on_status=lambda st, h: print(f"STATUS:{st.upper()}:{h}", flush=True),
        on_reply=lambda line: print(line, flush=True),
        on_vcam_status=lambda ok, info: print(
            f"VCAM:{'OK' if ok else 'ERR'}:{info}", flush=True
        ),
    )
    receiver.start()

    try:
        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            if line == "QUIT":
                break
            receiver.send_cmd(line)
    except KeyboardInterrupt:
        pass
    finally:
        receiver.stop()


if __name__ == "__main__":
    main()
