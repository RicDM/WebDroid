import base64
import json
import os
import shutil
import socket
import subprocess
import sys
import threading
import time
import tkinter as tk
from tkinter import filedialog, messagebox

import customtkinter as ctk
from PIL import Image, ImageDraw, ImageTk
import pystray

from win_receiver import WinReceiver

ctk.set_appearance_mode("dark")
ctk.set_default_color_theme("blue")

SETTINGS_FILE = os.path.expanduser("~/.webdroid_pc_settings.json")
PRESETS_FILE = os.path.expanduser("~/.webdroid_presets.json")
ICON_FILE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "webdroid.ico")

CREATE_NO_WINDOW = getattr(subprocess, "CREATE_NO_WINDOW", 0)


def find_adb() -> str:
    import glob
    adb_in_path = shutil.which("adb")
    if adb_in_path:
        return adb_in_path
    candidates = [
        os.path.expandvars(r"%LOCALAPPDATA%\Microsoft\WinGet\Links\adb.exe"),
        os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"),
        os.path.expandvars(r"%USERPROFILE%\AppData\Local\Android\Sdk\platform-tools\adb.exe"),
        r"C:\platform-tools\adb.exe",
    ]
    candidates.extend(
        glob.glob(os.path.expandvars(r"%LOCALAPPDATA%\Microsoft\WinGet\Packages\Google.PlatformTools_*\platform-tools\adb.exe"))
    )
    for path in candidates:
        if os.path.isfile(path):
            return path
    return "adb"


def run_adb(args, timeout=1.5):
    adb_bin = find_adb()
    return subprocess.run(
        [adb_bin] + args,
        capture_output=True,
        timeout=timeout,
        creationflags=CREATE_NO_WINDOW,
    )


def create_tray_icon_image() -> Image.Image:
    size = 64
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)
    # Rounded dark background
    draw.rounded_rectangle((4, 10, 60, 54), radius=10, fill=(24, 118, 210, 255))
    # Lens outer ring
    draw.ellipse((18, 18, 46, 46), fill=(15, 23, 42, 255), outline=(255, 255, 255, 255), width=3)
    # Lens inner reflection
    draw.ellipse((26, 26, 38, 38), fill=(56, 189, 248, 255))
    # Recording dot
    draw.ellipse((47, 15, 54, 22), fill=(34, 197, 94, 255))
    return img


def discover_devices_udp(timeout=2.0):
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    s.settimeout(0.3)
    devices = []
    seen = set()
    try:
        try:
            s.sendto(b"WEBDROID_DISCOVER\n", ("255.255.255.255", 54325))
        except Exception:
            pass

        try:
            temp_s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            temp_s.connect(("8.8.8.8", 80))
            local_ip = temp_s.getsockname()[0]
            temp_s.close()
            parts = local_ip.split(".")
            if len(parts) == 4:
                subnet_broadcast = f"{parts[0]}.{parts[1]}.{parts[2]}.255"
                s.sendto(b"WEBDROID_DISCOVER\n", (subnet_broadcast, 54325))
        except Exception:
            pass

        start_time = time.time()
        while time.time() - start_time < timeout:
            try:
                data, addr = s.recvfrom(1024)
                msg = data.decode("utf-8", errors="ignore").strip()
                if msg.startswith("WEBDROID_DEVICE:") or msg.startswith("WEBDROID_BEACON:"):
                    parts = msg.split(":")
                    ip = parts[1] if len(parts) > 1 and parts[1] else addr[0]
                    model = parts[2].replace("_", " ") if len(parts) > 2 else "Android"
                    if ip not in seen:
                        seen.add(ip)
                        devices.append((ip, model))
            except socket.timeout:
                continue
    except Exception as e:
        print(f"Erro na descoberta UDP: {e}")
    finally:
        s.close()
    return devices


def launch_phone_app(ip=None):
    def worker():
        try:
            if ip and ip != "127.0.0.1":
                try:
                    run_adb(["connect", f"{ip}:5555"], timeout=1.0)
                except Exception:
                    pass

            run_adb(["shell", "input", "keyevent", "KEYCODE_WAKEUP"], timeout=1.5)
            run_adb(["shell", "wm", "dismiss-keyguard"], timeout=1.5)
            run_adb(["forward", "tcp:54321", "tcp:54321"], timeout=1.0)
            run_adb(["forward", "tcp:54322", "tcp:54322"], timeout=1.0)
            run_adb(["shell", "am", "start", "-n", "com.webdroid.app/.MainActivity"], timeout=2.0)
        except Exception:
            pass

        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.sendto(b"WEBDROID_WAKEUP\n", ("255.255.255.255", 54325))
            if ip and ip != "127.0.0.1":
                sock.sendto(b"WEBDROID_WAKEUP\n", (ip, 54325))
            sock.close()
        except Exception:
            pass

    threading.Thread(target=worker, daemon=True).start()


class PreviewWindow(ctk.CTkToplevel):
    def __init__(self, master, on_close_callback):
        super().__init__(master)
        self.title("WebDroid - Preview")
        if os.path.isfile(ICON_FILE):
            try:
                self.after(200, lambda: self.iconbitmap(ICON_FILE))
            except Exception:
                pass
        self.geometry("640x360")
        self.on_close_callback = on_close_callback
        self.protocol("WM_DELETE_WINDOW", self._handle_close)

        self.label = tk.Label(self, bg="black", text="Aguardando vídeo...", fg="#94a3b8", font=("Segoe UI", 12))
        self.label.pack(fill="both", expand=True)

        self._photo = None
        self._last_frame_id = -1
        self._running = True
        self._schedule_update()

    def _handle_close(self):
        self._running = False
        self.withdraw()
        if self.on_close_callback:
            self.on_close_callback()

    def reopen(self):
        self._running = True
        self.deiconify()
        self.lift()
        self._schedule_update()

    def _schedule_update(self):
        if not self._running:
            return
        app = self.master
        frame_id, rgb = app.get_latest_frame()
        if rgb is not None and frame_id != self._last_frame_id:
            self._last_frame_id = frame_id
            w = max(self.label.winfo_width(), 320)
            h = max(self.label.winfo_height(), 180)
            pil_img = Image.fromarray(rgb)
            if pil_img.width != w or pil_img.height != h:
                pil_img.thumbnail((w, h), Image.Resampling.NEAREST)
            self._photo = ImageTk.PhotoImage(pil_img)
            self.label.configure(image=self._photo, text="")
        self.after(33, self._schedule_update)


class SettingsWindow(ctk.CTkToplevel):
    def __init__(self, app):
        super().__init__(app)
        self.app = app
        self.title("WebDroid Studio - Configurações")
        if os.path.isfile(ICON_FILE):
            try:
                self.after(200, lambda: self.iconbitmap(ICON_FILE))
            except Exception:
                pass
        self.geometry("460x760")
        self.minsize(420, 600)
        self.protocol("WM_DELETE_WINDOW", self.withdraw)

        self.sliders = {}
        self.slider_widgets = {}
        self.updating_cameras = False
        self.updating_luts = False
        self.updating_custom_presets = False
        self.updating_mix_sliders = False

        self.scroll = ctk.CTkScrollableFrame(self)
        self.scroll.pack(fill="both", expand=True, padx=10, pady=10)

        self._build_ui()

    def _add_section_header(self, title: str):
        lbl = ctk.CTkLabel(
            self.scroll,
            text=title,
            font=ctk.CTkFont(size=14, weight="bold"),
            anchor="w",
        )
        lbl.pack(fill="x", padx=4, pady=(12, 2))
        sep = ctk.CTkFrame(self.scroll, height=2, fg_color="#334155")
        sep.pack(fill="x", padx=4, pady=(0, 6))

    def _create_slider(self, parent, name, min_val, max_val, default_val, step, digits, cmd_prefix):
        row = ctk.CTkFrame(parent, fg_color="transparent")
        row.pack(fill="x", padx=4, pady=3)

        lbl = ctk.CTkLabel(row, text=name, width=95, anchor="w")
        lbl.pack(side="left")

        try:
            start_val = float(self.app.saved_settings.get(cmd_prefix, default_val))
        except (ValueError, TypeError):
            start_val = float(default_val)

        val_var = tk.DoubleVar(value=start_val)
        fmt = f"{{:.{digits}f}}"
        val_lbl = ctk.CTkLabel(row, text=fmt.format(start_val), width=48, anchor="e")
        val_lbl.pack(side="right")

        steps = max(1, int(round((max_val - min_val) / step)))

        def on_changed(v):
            v = round(float(v), digits)
            val_lbl.configure(text=fmt.format(v))
            self.app.send_slider_cmd(cmd_prefix, v)

        slider = ctk.CTkSlider(
            row,
            from_=min_val,
            to=max_val,
            number_of_steps=steps,
            variable=val_var,
            command=on_changed,
        )
        slider.pack(side="left", fill="x", expand=True, padx=6)

        self.sliders[cmd_prefix] = (val_var, slider, val_lbl, fmt, default_val)
        self.slider_widgets[cmd_prefix] = (row, slider)
        return row

    def _build_ui(self):
        # --- 0. CONEXÃO ---
        self._add_section_header("📡 Conexão (USB / Wi-Fi)")

        mode = self.app.saved_settings.get("CONNECTION_MODE", "wifi")
        saved_ip = self.app.saved_settings.get("WIFI_IP", "")

        self.mode_var = tk.StringVar(value=mode)
        mode_frame = ctk.CTkFrame(self.scroll, fg_color="transparent")
        mode_frame.pack(fill="x", padx=4, pady=4)

        self.rb_usb = ctk.CTkRadioButton(
            mode_frame,
            text="🔌 USB (Cabo / ADB)",
            variable=self.mode_var,
            value="usb",
            command=self._on_mode_changed,
        )
        self.rb_usb.pack(side="left", expand=True)

        self.rb_wifi = ctk.CTkRadioButton(
            mode_frame,
            text="📶 Wi-Fi (Sem Fio)",
            variable=self.mode_var,
            value="wifi",
            command=self._on_mode_changed,
        )
        self.rb_wifi.pack(side="left", expand=True)

        self.wifi_ctrl_frame = ctk.CTkFrame(self.scroll, fg_color="transparent")
        self.wifi_ctrl_frame.pack(fill="x", padx=4, pady=2)

        ip_row = ctk.CTkFrame(self.wifi_ctrl_frame, fg_color="transparent")
        ip_row.pack(fill="x", pady=2)
        ctk.CTkLabel(ip_row, text="IP Celular:", width=85, anchor="w").pack(side="left")
        self.entry_wifi_ip = ctk.CTkEntry(ip_row, placeholder_text="Ex: 192.168.1.50")
        if saved_ip:
            self.entry_wifi_ip.insert(0, saved_ip)
        self.entry_wifi_ip.pack(side="left", fill="x", expand=True, padx=4)

        self.btn_discover = ctk.CTkButton(
            ip_row, text="🔍 Buscar", width=80, command=self.on_discover_clicked
        )
        self.btn_discover.pack(side="right")

        self.btn_connect_wifi = ctk.CTkButton(
            self.wifi_ctrl_frame,
            text="⚡ Conectar via Wi-Fi",
            command=self.on_connect_wifi_clicked,
        )
        self.btn_connect_wifi.pack(fill="x", pady=4)

        self.lbl_conn_status = ctk.CTkLabel(
            self.scroll,
            text=f"Status: Conectando a {self.app.current_host or '...'}",
            text_color="#FFAA00",
            anchor="w",
            wraplength=410,
            justify="left",
        )
        self.lbl_conn_status.pack(fill="x", padx=4, pady=(2, 2))

        self.lbl_vcam_status = ctk.CTkLabel(
            self.scroll,
            text="Câmera Virtual: Aguardando stream...",
            text_color="#94a3b8",
            anchor="w",
            wraplength=410,
            justify="left",
            font=ctk.CTkFont(size=11),
        )
        self.lbl_vcam_status.pack(fill="x", padx=4, pady=(0, 4))

        self._update_wifi_ctrl_visibility()

        # --- 1. LENTE & CÂMERA ---
        self._add_section_header("📷 Lente & Dispositivo")
        cam_row = ctk.CTkFrame(self.scroll, fg_color="transparent")
        cam_row.pack(fill="x", padx=4, pady=4)
        ctk.CTkLabel(cam_row, text="Câmera:", width=85, anchor="w").pack(side="left")
        self.camera_combo = ctk.CTkOptionMenu(
            cam_row, values=["Aguardando..."], command=self._on_camera_selected
        )
        self.camera_combo.pack(side="left", fill="x", expand=True)
        self._camera_list = []

        # --- 2. FORMATO DE VÍDEO ---
        self._add_section_header("📺 Formato de Vídeo")
        res_row = ctk.CTkFrame(self.scroll, fg_color="transparent")
        res_row.pack(fill="x", padx=4, pady=3)
        ctk.CTkLabel(res_row, text="Resolução:", width=85, anchor="w").pack(side="left")
        for label, cmd in [
            ("480p", "CMD:SET_RES:640:480"),
            ("720p", "CMD:SET_RES:1280:720"),
            ("1080p", "CMD:SET_RES:1920:1080"),
            ("4K", "CMD:SET_RES:3840:2160"),
        ]:
            ctk.CTkButton(
                res_row, text=label, width=60, command=lambda c=cmd: self.app.send_cmd(c)
            ).pack(side="left", expand=True, padx=2)

        fps_row = ctk.CTkFrame(self.scroll, fg_color="transparent")
        fps_row.pack(fill="x", padx=4, pady=3)
        ctk.CTkLabel(fps_row, text="Taxa/Fluxo:", width=85, anchor="w").pack(side="left")
        for label, cmd in [
            ("30 FPS", "CMD:SET_FPS:30"),
            ("60 FPS", "CMD:SET_FPS:60"),
            ("Bit. Min", "CMD:SET_BITRATE:0"),
            ("Bit. Med", "CMD:SET_BITRATE:1"),
            ("Bit. High", "CMD:SET_BITRATE:2"),
        ]:
            ctk.CTkButton(
                fps_row, text=label, width=54, command=lambda c=cmd: self.app.send_cmd(c)
            ).pack(side="left", expand=True, padx=2)

        orient_row = ctk.CTkFrame(self.scroll, fg_color="transparent")
        orient_row.pack(fill="x", padx=4, pady=3)
        ctk.CTkButton(
            orient_row,
            text="🔄 Rotacionar 90°",
            command=lambda: self.app.send_cmd("CMD:ROTATE_VIDEO"),
        ).pack(side="left", expand=True, fill="x", padx=2)
        ctk.CTkButton(
            orient_row,
            text="🪞 Espelhar (Flip)",
            command=lambda: self.app.send_cmd("CMD:FLIP_VIDEO"),
        ).pack(side="left", expand=True, fill="x", padx=2)

        ctk.CTkButton(
            self.scroll,
            text="🎭 Alternar Efeito Bokeh (Desfoque de Fundo)",
            command=lambda: self.app.send_cmd("CMD:TOGGLE_BOKEH"),
        ).pack(fill="x", padx=4, pady=4)

        # --- 3. PRESETS ---
        self._add_section_header("🎨 Presets Rápidos")
        p1 = ctk.CTkFrame(self.scroll, fg_color="transparent")
        p1.pack(fill="x", padx=4, pady=2)
        for label, key in [("Padrão", "natural"), ("Estúdio Pro", "professional"), ("Cinemático", "cinematic")]:
            ctk.CTkButton(p1, text=label, command=lambda k=key: self.apply_preset(k)).pack(
                side="left", expand=True, fill="x", padx=2
            )

        p2 = ctk.CTkFrame(self.scroll, fg_color="transparent")
        p2.pack(fill="x", padx=4, pady=2)
        for label, fn in [
            ("Streamer Clean", lambda: self.apply_preset("streamer")),
            ("P&B Art", lambda: self.apply_preset("bw_art")),
            ("🔄 Resetar", self.reset_adjustments),
        ]:
            ctk.CTkButton(p2, text=label, command=fn).pack(
                side="left", expand=True, fill="x", padx=2
            )

        p_custom = ctk.CTkFrame(self.scroll, fg_color="transparent")
        p_custom.pack(fill="x", padx=4, pady=4)
        self.custom_preset_combo = ctk.CTkOptionMenu(
            p_custom, values=["Nenhum preset salvo"], command=self._on_custom_preset_selected
        )
        self.custom_preset_combo.pack(side="left", fill="x", expand=True, padx=(0, 4))
        self.btn_apply_custom = ctk.CTkButton(
            p_custom, text="▶ Aplicar", width=75, command=self.on_apply_custom_clicked
        )
        self.btn_apply_custom.pack(side="left", padx=2)
        self.btn_delete_custom = ctk.CTkButton(
            p_custom, text="🗑 Excluir", width=75, fg_color="#991b1b", hover_color="#7f1d1d", command=self.on_delete_preset_clicked
        )
        self.btn_delete_custom.pack(side="left", padx=2)

        self.btn_save_custom = ctk.CTkButton(
            self.scroll,
            text="💾 Salvar Ajustes Atuais como Novo Preset",
            command=self.on_save_preset_clicked,
        )
        self.btn_save_custom.pack(fill="x", padx=4, pady=2)
        self.preset_frames = [p1, p2, p_custom]

        # --- 4. EXPOSIÇÃO & DINÂMICA ---
        self._add_section_header("💡 Exposição & Dinâmica")
        self._create_slider(self.scroll, "Exposição", -2.0, 2.0, 0.0, 0.1, 1, "CMD:SET_EXPOSURE")
        self._create_slider(self.scroll, "Brilho", -100, 100, 0, 1, 0, "CMD:SET_BRIGHTNESS")
        self._create_slider(self.scroll, "Contraste", -100, 100, 0, 1, 0, "CMD:SET_CONTRAST")
        self._create_slider(self.scroll, "Realces", -100, 100, 0, 1, 0, "CMD:SET_HIGHLIGHTS")
        self._create_slider(self.scroll, "Sombras", -100, 100, 0, 1, 0, "CMD:SET_SHADOWS")
        self._create_slider(self.scroll, "Gamma", 0.5, 2.5, 1.0, 0.05, 2, "CMD:SET_GAMMA")
        self._create_slider(self.scroll, "Nív. Preto", -50, 50, 0, 1, 0, "CMD:SET_BLACKLEVEL")

        # --- 5. COR & TEMPERATURA ---
        self._add_section_header("🌈 Cor & Temperatura")
        self._create_slider(self.scroll, "Temp (K)", 2500, 8500, 5000, 50, 0, "CMD:SET_TEMP")
        self._create_slider(self.scroll, "Tint (V/M)", -100, 100, 0, 1, 0, "CMD:SET_TINT")
        self._create_slider(self.scroll, "Vibração", -100, 100, 0, 1, 0, "CMD:SET_VIBRANCE")
        self._create_slider(self.scroll, "Saturação", -100, 100, 0, 1, 0, "CMD:SET_SATURATION")
        self._create_slider(self.scroll, "Matiz (Hue)", -180, 180, 0, 1, 0, "CMD:SET_HUE")

        # --- 6. MISTURA DE CORES (HSL) ---
        self._add_section_header("🎨 Mistura de Cores (Color Mixer / HSL)")
        color_bands = [
            (0, "Vermelho", "🔴"),
            (1, "Laranja", "🟠"),
            (2, "Amarelo", "🟡"),
            (3, "Verde", "🟢"),
            (4, "Ciano", "🌐"),
            (5, "Azul", "🔵"),
            (6, "Roxo", "🟣"),
            (7, "Magenta", "🌸"),
        ]
        self.color_mix = {}
        for idx, _, _ in color_bands:
            try:
                h = float(self.app.saved_settings.get(f"CMD:SET_MIX_HUE_{idx}", 0.0))
            except (ValueError, TypeError):
                h = 0.0
            try:
                s = float(self.app.saved_settings.get(f"CMD:SET_MIX_SAT_{idx}", 0.0))
            except (ValueError, TypeError):
                s = 0.0
            try:
                l = float(self.app.saved_settings.get(f"CMD:SET_MIX_LUM_{idx}", 0.0))
            except (ValueError, TypeError):
                l = 0.0
            self.color_mix[idx] = [h, s, l]

        self.current_mix_band = 1
        c1 = ctk.CTkFrame(self.scroll, fg_color="transparent")
        c1.pack(fill="x", padx=4, pady=2)
        c2 = ctk.CTkFrame(self.scroll, fg_color="transparent")
        c2.pack(fill="x", padx=4, pady=2)
        self.color_band_buttons = []
        for i, (idx, name, icon) in enumerate(color_bands):
            parent = c1 if i < 4 else c2
            btn = ctk.CTkButton(
                parent,
                text=f"{icon} {name}",
                width=85,
                command=lambda b=idx: self.select_color_mix_band(b),
            )
            btn.pack(side="left", expand=True, fill="x", padx=2)
            self.color_band_buttons.append(btn)

        self.lbl_active_color = ctk.CTkLabel(
            self.scroll, text="Cor selecionada: 🟠 Laranja", anchor="w", font=ctk.CTkFont(weight="bold")
        )
        self.lbl_active_color.pack(fill="x", padx=4, pady=2)

        def create_mix_slider(label_text, param_idx, cmd_type):
            row = ctk.CTkFrame(self.scroll, fg_color="transparent")
            row.pack(fill="x", padx=4, pady=2)
            ctk.CTkLabel(row, text=label_text, width=95, anchor="w").pack(side="left")
            var = tk.DoubleVar(value=0.0)
            val_lbl = ctk.CTkLabel(row, text="0", width=48, anchor="e")
            val_lbl.pack(side="right")

            def on_val(v):
                v = round(float(v), 0)
                val_lbl.configure(text=f"{v:.0f}")
                if not self.updating_mix_sliders:
                    self.color_mix[self.current_mix_band][param_idx] = v
                    self.app.send_slider_cmd(f"CMD:SET_MIX_{cmd_type}_{self.current_mix_band}", v)

            slider = ctk.CTkSlider(
                row, from_=-100, to=100, number_of_steps=200, variable=var, command=on_val
            )
            slider.pack(side="left", fill="x", expand=True, padx=6)
            return var, slider, val_lbl

        self.var_mix_hue, self.sl_mix_hue, self.lbl_mix_hue = create_mix_slider("Matiz", 0, "HUE")
        self.var_mix_sat, self.sl_mix_sat, self.lbl_mix_sat = create_mix_slider("Saturação", 1, "SAT")
        self.var_mix_lum, self.sl_mix_lum, self.lbl_mix_lum = create_mix_slider("Luminância", 2, "LUM")

        mix_act = ctk.CTkFrame(self.scroll, fg_color="transparent")
        mix_act.pack(fill="x", padx=4, pady=4)
        self.btn_reset_curr_color = ctk.CTkButton(
            mix_act, text="↺ Resetar Cor", command=self.reset_current_color_mix
        )
        self.btn_reset_curr_color.pack(side="left", expand=True, fill="x", padx=2)
        self.btn_reset_all_colors = ctk.CTkButton(
            mix_act, text="🔄 Resetar Todas as Cores", command=self.reset_all_color_mix
        )
        self.btn_reset_all_colors.pack(side="left", expand=True, fill="x", padx=2)

        self.color_mix_controls = self.color_band_buttons + [
            self.sl_mix_hue,
            self.sl_mix_sat,
            self.sl_mix_lum,
            self.btn_reset_curr_color,
            self.btn_reset_all_colors,
        ]
        self.color_slider_cmds = [
            "CMD:SET_BRIGHTNESS",
            "CMD:SET_CONTRAST",
            "CMD:SET_HIGHLIGHTS",
            "CMD:SET_SHADOWS",
            "CMD:SET_GAMMA",
            "CMD:SET_BLACKLEVEL",
            "CMD:SET_VIBRANCE",
            "CMD:SET_SATURATION",
            "CMD:SET_HUE",
            "CMD:SET_CLARITY",
            "CMD:SET_SMOOTHING",
            "CMD:SET_VIGNETTE",
        ]

        # --- 7. NITIDEZ ---
        self._add_section_header("✨ Nitidez & Tratamento de Pele")
        self._create_slider(self.scroll, "Nitidez", -100, 100, 0, 1, 0, "CMD:SET_SHARPNESS")
        self._create_slider(self.scroll, "Claridade", -100, 100, 0, 1, 0, "CMD:SET_CLARITY")
        self._create_slider(self.scroll, "Suav. Pele", 0, 100, 0, 1, 0, "CMD:SET_SMOOTHING")
        self._create_slider(self.scroll, "Red. Ruído", 0, 100, 0, 1, 0, "CMD:SET_DENOISE")

        # --- 8. ÓPTICA ---
        self._add_section_header("🔍 Óptica & Estilo")
        self._create_slider(self.scroll, "Zoom", 1.0, 5.0, 1.0, 0.1, 1, "CMD:SET_ZOOM")
        self._create_slider(self.scroll, "Vinheta", 0, 100, 0, 1, 0, "CMD:SET_VIGNETTE")

        # --- 8.5 CURVA LOG ---
        self._add_section_header("🎬 Curva de Cor (Perfil LOG)")
        log_row = ctk.CTkFrame(self.scroll, fg_color="transparent")
        log_row.pack(fill="x", padx=4, pady=3)
        for label, p_idx in [
            ("Rec.709", 0),
            ("Samsung", 1),
            ("Apple", 2),
            ("Xiaomi", 3),
            ("S-Log3", 4),
        ]:
            ctk.CTkButton(
                log_row,
                text=label,
                width=70,
                command=lambda p=p_idx: self.on_log_profile_clicked(p),
            ).pack(side="left", expand=True, padx=2)

        self.log_intensity_row = self._create_slider(
            self.scroll, "Intens. LOG", 0, 100, 100, 5, 0, "CMD:SET_LOG_INTENSITY"
        )
        self.lbl_log_notice = ctk.CTkLabel(
            self.scroll,
            text="🎬 Modo LOG Ativo: Controles de cor manuais bloqueados para manter a curva pura de cinema. Ajuste via LUT e Exposição/WB.",
            text_color="#00e5ff",
            wraplength=410,
            justify="left",
            font=ctk.CTkFont(size=11),
        )

        # --- 9. FILTROS LUT ---
        self._add_section_header("🎞️ Filtro de Cor (LUT 3D)")
        self.lut_combo = ctk.CTkOptionMenu(
            self.scroll, values=["Nenhum"], command=self._on_lut_selected
        )
        self.lut_combo.pack(fill="x", padx=4, pady=4)
        self._create_slider(self.scroll, "Intens. LUT", 0, 100, 100, 5, 0, "CMD:SET_LUT_INTENSITY")

        ctk.CTkButton(
            self.scroll,
            text="📁 Importar arquivo .cube do PC",
            command=self.on_import_cube,
        ).pack(fill="x", padx=4, pady=6)

        self.select_color_mix_band(1)
        self.refresh_custom_presets_combo()
        cur_log = int(self.app.saved_settings.get("LOG_PROFILE", 0))
        self.update_log_controls_state(cur_log > 0)

    def _update_wifi_ctrl_visibility(self):
        if self.mode_var.get() == "wifi":
            self.wifi_ctrl_frame.pack(fill="x", padx=4, pady=2, after=self.rb_wifi.master)
        else:
            self.wifi_ctrl_frame.pack_forget()

    def _on_mode_changed(self):
        self._update_wifi_ctrl_visibility()
        mode = self.mode_var.get()
        if mode == "usb":
            self.app.save_config_value("CONNECTION_MODE", "usb")
            self.lbl_conn_status.configure(text="Status: Conectando via USB (ADB)...", text_color="#FFAA00")
            self.app.switch_connection("127.0.0.1", mode="usb")
        else:
            self.app.save_config_value("CONNECTION_MODE", "wifi")
            ip = self.entry_wifi_ip.get().strip()
            if ip:
                self.lbl_conn_status.configure(text=f"Status: Conectando via Wi-Fi ({ip})...", text_color="#FFAA00")
                self.app.switch_connection(ip, mode="wifi")
            else:
                self.lbl_conn_status.configure(text="Status: Buscando celular na rede Wi-Fi...", text_color="#00E5FF")
                self.on_discover_clicked()

    def on_connect_wifi_clicked(self):
        ip = self.entry_wifi_ip.get().strip()
        if not ip:
            self.lbl_conn_status.configure(text="Status: Informe o IP do celular.", text_color="#FF5555")
            return
        self.app.save_config_value("CONNECTION_MODE", "wifi")
        self.app.save_config_value("WIFI_IP", ip)
        self.lbl_conn_status.configure(text=f"Status: Testando e conectando a {ip}...", text_color="#00E5FF")

        def test_and_connect():
            sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            sock.settimeout(1.2)
            res = sock.connect_ex((ip, 54321))
            sock.close()

            def done():
                if res != 0:
                    self.lbl_conn_status.configure(
                        text=f"Tentando conexão: Porta 54321 em {ip} não respondeu. Abra o app WebDroid no celular na mesma rede Wi-Fi.",
                        text_color="#FFAA00",
                    )
                else:
                    self.lbl_conn_status.configure(
                        text="Status: Celular detectado! Estabelecendo fluxo...",
                        text_color="#00FF66",
                    )
                self.app.switch_connection(ip, mode="wifi")

            self.app.after(0, done)

        threading.Thread(target=test_and_connect, daemon=True).start()

    def on_discover_clicked(self):
        self.btn_discover.configure(state="disabled")
        self.lbl_conn_status.configure(text="Status: Buscando celular na rede Wi-Fi...", text_color="#00E5FF")

        def worker():
            devs = discover_devices_udp(timeout=1.8)

            def done():
                self.btn_discover.configure(state="normal")
                if devs:
                    ip, model = devs[0]
                    self.entry_wifi_ip.delete(0, "end")
                    self.entry_wifi_ip.insert(0, ip)
                    self.lbl_conn_status.configure(
                        text=f"Status: Encontrado: {model} ({ip})",
                        text_color="#00FF66",
                    )
                    self.app.save_config_value("CONNECTION_MODE", "wifi")
                    self.app.save_config_value("WIFI_IP", ip)
                    self.app.switch_connection(ip, mode="wifi")
                else:
                    self.lbl_conn_status.configure(
                        text="Status: Não detectado via broadcast. Digite o IP exibido na tela do app.",
                        text_color="#FF5555",
                    )

            self.app.after(0, done)

        threading.Thread(target=worker, daemon=True).start()

    def update_connection_status(self, status, host):
        if status == "connected":
            mode_str = "USB (127.0.0.1)" if host == "127.0.0.1" else f"Wi-Fi ({host})"
            self.lbl_conn_status.configure(text=f"✔ Conectado via {mode_str}", text_color="#00FF66")
            self.app.send_cmd("CMD:GET_CAMERAS")
            self.app.send_cmd("CMD:GET_LUTS")
        else:
            self.lbl_conn_status.configure(text=f"✘ Desconectado ({host})", text_color="#FF5555")

    def update_vcam_status(self, active: bool, info: str):
        if active:
            self.lbl_vcam_status.configure(
                text=f"🎥 Câmera Virtual ativa: {info}", text_color="#00FF66"
            )
        else:
            self.lbl_vcam_status.configure(
                text=f"⚠ Câmera Virtual indisponível (use o Preview ou instale OBS Virtual Camera / UnityCapture): {info}",
                text_color="#FFAA00",
            )

    def update_cameras(self, cameras):
        clean = [c.strip() for c in cameras if c.strip()]
        if not clean:
            return
        self.updating_cameras = True
        self._camera_list = clean
        self.camera_combo.configure(values=clean)
        self.camera_combo.set(clean[0])
        self.updating_cameras = False

    def _on_camera_selected(self, choice):
        if not self.updating_cameras and choice in self._camera_list:
            idx = self._camera_list.index(choice)
            self.app.send_cmd(f"CMD:SET_CAMERA:{idx}")

    def update_luts(self, luts):
        clean = [l.strip() for l in luts if l.strip()]
        if not clean:
            return
        self.updating_luts = True
        curr = self.lut_combo.get()
        self.lut_combo.configure(values=clean)
        if curr in clean:
            self.lut_combo.set(curr)
        else:
            self.lut_combo.set(clean[0])
        self.updating_luts = False

    def select_lut(self, lut_name):
        self.updating_luts = True
        vals = self.lut_combo.cget("values")
        if lut_name in vals:
            self.lut_combo.set(lut_name)
        self.updating_luts = False

    def _on_lut_selected(self, lut_name):
        if not self.updating_luts and lut_name:
            self.app.send_cmd(f"CMD:SET_LUT:{lut_name}")

    def on_import_cube(self):
        filename = filedialog.askopenfilename(
            parent=self,
            title="Selecione um arquivo .cube",
            filetypes=[("LUTs (*.cube)", "*.cube *.CUBE"), ("Todos os arquivos", "*.*")],
        )
        if not filename:
            return

        def worker():
            try:
                with open(filename, "rb") as f:
                    content = f.read()
                b64 = base64.b64encode(content).decode("ascii")
                raw_name = os.path.basename(filename)
                name = raw_name.replace(".cube", "").replace(".CUBE", "").replace(" ", "_")
                self.app.send_cmd(f"CMD:IMPORT_CUBE:{name}:{b64}")
            except Exception as e:
                print(f"Erro ao ler arquivo .cube: {e}")

        threading.Thread(target=worker, daemon=True).start()

    def on_log_profile_clicked(self, p_idx):
        self.app.send_cmd(f"CMD:SET_LOG_PROFILE:{p_idx}")
        self.app.save_config_value("LOG_PROFILE", p_idx)
        self.update_log_controls_state(p_idx > 0)

    def update_log_controls_state(self, is_log: bool):
        if is_log:
            self.log_intensity_row.pack(fill="x", padx=4, pady=3, after=self.lbl_log_notice.master.winfo_children()[0])
            self.lbl_log_notice.pack(fill="x", padx=4, pady=4, after=self.log_intensity_row)
        else:
            self.log_intensity_row.pack_forget()
            self.lbl_log_notice.pack_forget()

        state = "disabled" if is_log else "normal"
        for cmd in self.color_slider_cmds:
            if cmd in self.slider_widgets:
                _, slider = self.slider_widgets[cmd]
                slider.configure(state=state)
        for w in self.color_mix_controls:
            w.configure(state=state)
        for f in self.preset_frames:
            for child in f.winfo_children():
                try:
                    child.configure(state=state)
                except Exception:
                    pass
        self.btn_save_custom.configure(state=state)

    def set_slider_value(self, cmd_prefix, value):
        if cmd_prefix in self.sliders:
            var, _, lbl, fmt, _ = self.sliders[cmd_prefix]
            f_val = float(value)
            var.set(f_val)
            lbl.configure(text=fmt.format(f_val))
            self.app.send_cmd(f"{cmd_prefix}:{f_val}")

    def select_color_mix_band(self, band_idx):
        color_names = {
            0: "🔴 Vermelho",
            1: "🟠 Laranja",
            2: "🟡 Amarelo",
            3: "🟢 Verde",
            4: "🌐 Ciano",
            5: "🔵 Azul",
            6: "🟣 Roxo",
            7: "🌸 Magenta",
        }
        self.current_mix_band = band_idx
        self.lbl_active_color.configure(text=f"Cor selecionada: {color_names.get(band_idx, band_idx)}")
        self.updating_mix_sliders = True
        vals = self.color_mix.get(band_idx, [0.0, 0.0, 0.0])
        self.var_mix_hue.set(float(vals[0]))
        self.var_mix_sat.set(float(vals[1]))
        self.var_mix_lum.set(float(vals[2]))
        self.lbl_mix_hue.configure(text=f"{float(vals[0]):.0f}")
        self.lbl_mix_sat.configure(text=f"{float(vals[1]):.0f}")
        self.lbl_mix_lum.configure(text=f"{float(vals[2]):.0f}")
        self.updating_mix_sliders = False

    def reset_current_color_mix(self):
        b = self.current_mix_band
        self.color_mix[b] = [0.0, 0.0, 0.0]
        self.select_color_mix_band(b)
        self.app.send_cmd(f"CMD:SET_MIX_HUE_{b}:0")
        self.app.send_cmd(f"CMD:SET_MIX_SAT_{b}:0")
        self.app.send_cmd(f"CMD:SET_MIX_LUM_{b}:0")

    def reset_all_color_mix(self):
        for b in range(8):
            self.color_mix[b] = [0.0, 0.0, 0.0]
            self.app.send_cmd(f"CMD:SET_MIX_HUE_{b}:0")
            self.app.send_cmd(f"CMD:SET_MIX_SAT_{b}:0")
            self.app.send_cmd(f"CMD:SET_MIX_LUM_{b}:0")
        self.app.send_cmd("CMD:RESET_COLOR_MIX")
        self.select_color_mix_band(self.current_mix_band)

    def reset_adjustments(self):
        for cmd_prefix, (_, _, _, _, default_val) in self.sliders.items():
            self.set_slider_value(cmd_prefix, default_val)
        self.reset_all_color_mix()

    def apply_preset(self, preset):
        presets_map = {
            "professional": {
                "CMD:SET_TEMP": 5000, "CMD:SET_TINT": 0, "CMD:SET_EXPOSURE": -0.1,
                "CMD:SET_BRIGHTNESS": 0, "CMD:SET_CONTRAST": 12, "CMD:SET_HIGHLIGHTS": -20,
                "CMD:SET_SHADOWS": 10, "CMD:SET_SHARPNESS": 35, "CMD:SET_CLARITY": 15,
                "CMD:SET_SMOOTHING": 20, "CMD:SET_VIBRANCE": 5, "CMD:SET_SATURATION": 3,
                "CMD:SET_HUE": 0, "CMD:SET_GAMMA": 1.0, "CMD:SET_BLACKLEVEL": 0,
                "CMD:SET_VIGNETTE": 0, "CMD:SET_DENOISE": 50,
            },
            "cinematic": {
                "CMD:SET_TEMP": 5300, "CMD:SET_TINT": 4, "CMD:SET_EXPOSURE": -0.3,
                "CMD:SET_BRIGHTNESS": -5, "CMD:SET_CONTRAST": 20, "CMD:SET_HIGHLIGHTS": -25,
                "CMD:SET_SHADOWS": 15, "CMD:SET_SHARPNESS": 25, "CMD:SET_CLARITY": 20,
                "CMD:SET_SMOOTHING": 10, "CMD:SET_VIBRANCE": -5, "CMD:SET_SATURATION": -5,
                "CMD:SET_HUE": 0, "CMD:SET_GAMMA": 1.05, "CMD:SET_BLACKLEVEL": 5,
                "CMD:SET_VIGNETTE": 30, "CMD:SET_DENOISE": 50,
            },
            "streamer": {
                "CMD:SET_TEMP": 4900, "CMD:SET_TINT": -2, "CMD:SET_EXPOSURE": 0.1,
                "CMD:SET_BRIGHTNESS": 5, "CMD:SET_CONTRAST": 12, "CMD:SET_HIGHLIGHTS": -15,
                "CMD:SET_SHADOWS": 15, "CMD:SET_SHARPNESS": 40, "CMD:SET_CLARITY": 10,
                "CMD:SET_SMOOTHING": 35, "CMD:SET_VIBRANCE": 20, "CMD:SET_SATURATION": 10,
                "CMD:SET_HUE": 0, "CMD:SET_GAMMA": 1.0, "CMD:SET_BLACKLEVEL": -2,
                "CMD:SET_VIGNETTE": 10, "CMD:SET_DENOISE": 60,
            },
            "bw_art": {
                "CMD:SET_VIBRANCE": -100, "CMD:SET_SATURATION": -100, "CMD:SET_CONTRAST": 30,
                "CMD:SET_HIGHLIGHTS": -20, "CMD:SET_SHADOWS": -10, "CMD:SET_SHARPNESS": 45,
                "CMD:SET_CLARITY": 25, "CMD:SET_SMOOTHING": 0, "CMD:SET_EXPOSURE": 0.0,
                "CMD:SET_BRIGHTNESS": 0, "CMD:SET_GAMMA": 1.0, "CMD:SET_BLACKLEVEL": 5,
                "CMD:SET_VIGNETTE": 25, "CMD:SET_DENOISE": 50,
            },
        }
        if preset == "natural":
            self.reset_adjustments()
        elif preset in presets_map:
            for cmd_prefix, val in presets_map[preset].items():
                self.set_slider_value(cmd_prefix, val)

    def refresh_custom_presets_combo(self, selected_name=None):
        self.updating_custom_presets = True
        names = sorted(self.app.custom_presets.keys())
        if not names:
            self.custom_preset_combo.configure(values=["Nenhum preset salvo"])
            self.custom_preset_combo.set("Nenhum preset salvo")
            self.btn_apply_custom.configure(state="disabled")
            self.btn_delete_custom.configure(state="disabled")
        else:
            self.custom_preset_combo.configure(values=names)
            self.btn_apply_custom.configure(state="normal")
            self.btn_delete_custom.configure(state="normal")
            if selected_name and selected_name in names:
                self.custom_preset_combo.set(selected_name)
            else:
                self.custom_preset_combo.set(names[0])
        self.updating_custom_presets = False

    def _on_custom_preset_selected(self, name):
        if not self.updating_custom_presets and name in self.app.custom_presets:
            self.apply_custom_preset(name)

    def on_apply_custom_clicked(self):
        name = self.custom_preset_combo.get()
        if name in self.app.custom_presets:
            self.apply_custom_preset(name)

    def apply_custom_preset(self, name):
        preset = self.app.custom_presets.get(name)
        if not preset:
            return
        for cmd_prefix, val in preset.items():
            if cmd_prefix == "LUT":
                self.select_lut(val)
                self.app.send_cmd(f"CMD:SET_LUT:{val}")
            elif cmd_prefix == "COLOR_MIX":
                for b_str, vals in val.items():
                    b = int(b_str)
                    if b in self.color_mix:
                        self.color_mix[b] = list(vals)
                        self.app.send_cmd(f"CMD:SET_MIX_HUE_{b}:{vals[0]}")
                        self.app.send_cmd(f"CMD:SET_MIX_SAT_{b}:{vals[1]}")
                        self.app.send_cmd(f"CMD:SET_MIX_LUM_{b}:{vals[2]}")
                self.select_color_mix_band(self.current_mix_band)
            else:
                self.set_slider_value(cmd_prefix, val)

    def on_save_preset_clicked(self):
        dialog = ctk.CTkInputDialog(
            text="Nome do novo preset:", title="Salvar Novo Preset"
        )
        preset_name = dialog.get_input()
        if preset_name and preset_name.strip():
            preset_name = preset_name.strip()
            data = {}
            for prefix, (var, _, _, _, _) in self.sliders.items():
                data[prefix] = round(var.get(), 2)
            lut_name = self.lut_combo.get()
            if lut_name:
                data["LUT"] = lut_name
            data["COLOR_MIX"] = {
                b: [round(v, 1) for v in vals] for b, vals in self.color_mix.items()
            }
            self.app.custom_presets[preset_name] = data
            self.app.save_custom_presets()
            self.refresh_custom_presets_combo(selected_name=preset_name)

    def on_delete_preset_clicked(self):
        preset_name = self.custom_preset_combo.get()
        if not preset_name or preset_name not in self.app.custom_presets:
            return
        if messagebox.askyesno(
            "Excluir Preset",
            f"Deseja realmente excluir o preset '{preset_name}'?",
            parent=self,
        ):
            del self.app.custom_presets[preset_name]
            self.app.save_custom_presets()
            self.refresh_custom_presets_combo()


class WebDroidWinApp(ctk.CTk):
    def __init__(self, open_settings_on_start=False):
        super().__init__()
        self.withdraw()

        self.saved_settings = {}
        self.custom_presets = {}
        self.current_host = "127.0.0.1"
        self.current_mode = "wifi"
        self.receiver = None
        self.has_applied_settings = False
        self.preview_enabled = False
        self.preview_win = None
        self.settings_win = None

        self._frame_lock = threading.Lock()
        self._latest_frame = None
        self._latest_frame_id = 0

        self._save_timer = None
        self._save_lock = threading.Lock()
        self._slider_timers = {}
        self._slider_last_sent = {}

        self.status_text = "WebDroid: Iniciando..."
        self.vcam_text = "Câmera Virtual: Aguardando..."
        self._is_disconnected = True

        self.load_settings()
        self.load_custom_presets()

        self.tray_icon = self._create_tray_icon()
        threading.Thread(target=self.tray_icon.run, daemon=True).start()

        self.start_receiver()
        self.after(4000, self._usb_watchdog_tick)

        if open_settings_on_start:
            self.after(200, self.show_settings)

    def _usb_watchdog_tick(self):
        if self.current_mode == "usb" and self._is_disconnected:
            def check_and_launch():
                try:
                    res = run_adb(["get-state"], timeout=1.0)
                    if res.returncode == 0 and b"device" in res.stdout:
                        launch_phone_app("127.0.0.1")
                except Exception:
                    pass
            threading.Thread(target=check_and_launch, daemon=True).start()
        self.after(4000, self._usb_watchdog_tick)

    def load_settings(self):
        if os.path.exists(SETTINGS_FILE):
            try:
                with open(SETTINGS_FILE, "r", encoding="utf-8") as f:
                    self.saved_settings = json.load(f)
            except Exception:
                self.saved_settings = {}
        if "CONNECTION_MODE" not in self.saved_settings:
            self.saved_settings["CONNECTION_MODE"] = "usb"
            self.save_config_value("CONNECTION_MODE", "usb")
        if not self.saved_settings.get("INITIAL_WIFI_DEFAULT_APPLIED"):
            self.saved_settings["INITIAL_WIFI_DEFAULT_APPLIED"] = True
            self.save_config_value("INITIAL_WIFI_DEFAULT_APPLIED", True)

    def save_config_value(self, key, val):
        with self._save_lock:
            self.saved_settings[key] = val
        if self._save_timer is not None:
            try:
                self.after_cancel(self._save_timer)
            except Exception:
                pass
        self._save_timer = self.after(500, self._flush_settings_async)

    def _flush_settings_async(self):
        self._save_timer = None
        threading.Thread(target=self._flush_settings_sync, daemon=True).start()

    def _flush_settings_sync(self):
        with self._save_lock:
            snapshot = dict(self.saved_settings)
        tmp_file = SETTINGS_FILE + ".tmp"
        try:
            with open(tmp_file, "w", encoding="utf-8") as f:
                json.dump(snapshot, f, indent=2)
            os.replace(tmp_file, SETTINGS_FILE)
        except Exception:
            pass

    def load_custom_presets(self):
        if os.path.exists(PRESETS_FILE):
            try:
                with open(PRESETS_FILE, "r", encoding="utf-8") as f:
                    self.custom_presets = json.load(f)
            except Exception:
                self.custom_presets = {}

    def save_custom_presets(self):
        try:
            with open(PRESETS_FILE, "w", encoding="utf-8") as f:
                json.dump(self.custom_presets, f, indent=2, ensure_ascii=False)
        except Exception:
            pass

    def save_setting(self, cmd: str):
        parts = cmd.split(":")
        if len(parts) >= 3 and parts[0] == "CMD" and parts[1].startswith("SET_"):
            key = parts[0] + ":" + parts[1]
            val = ":".join(parts[2:])
            self.save_config_value(key, val)

    def apply_saved_settings(self):
        with self._save_lock:
            items = list(self.saved_settings.items())

        def worker():
            for key, val in items:
                if (
                    key == "CMD:SET_CAMERA"
                    or key.startswith("CONNECTION_")
                    or key.startswith("WIFI_")
                    or not key.startswith("CMD:")
                ):
                    continue
                if self.receiver is not None:
                    self.receiver.send_cmd(f"{key}:{val}")

        threading.Thread(target=worker, daemon=True).start()

    def send_cmd(self, cmd: str):
        self.save_setting(cmd)
        if self.receiver is not None:
            self.receiver.send_cmd(cmd)

    def send_slider_cmd(self, cmd_prefix: str, val):
        cmd = f"{cmd_prefix}:{val}"
        self.save_setting(cmd)
        now = time.monotonic()
        last = self._slider_last_sent.get(cmd_prefix, 0.0)
        pending = self._slider_timers.pop(cmd_prefix, None)
        if pending is not None:
            try:
                self.after_cancel(pending)
            except Exception:
                pass
        if (now - last) >= 0.035:
            self._slider_last_sent[cmd_prefix] = now
            if self.receiver is not None:
                self.receiver.send_cmd(cmd)
        else:
            def deferred():
                self._slider_timers.pop(cmd_prefix, None)
                self._slider_last_sent[cmd_prefix] = time.monotonic()
                if self.receiver is not None:
                    self.receiver.send_cmd(cmd)
            self._slider_timers[cmd_prefix] = self.after(35, deferred)

    def on_frame(self, rgb):
        with self._frame_lock:
            self._latest_frame = rgb
            self._latest_frame_id += 1

    def get_latest_frame(self):
        with self._frame_lock:
            return self._latest_frame_id, self._latest_frame

    def start_receiver(self, host=None, mode=None):
        if mode is not None:
            self.current_mode = mode
        else:
            self.current_mode = self.saved_settings.get("CONNECTION_MODE", "wifi")

        if host is not None:
            self.current_host = host
        else:
            if self.current_mode == "wifi":
                self.current_host = self.saved_settings.get("WIFI_IP", "").strip()
            else:
                self.current_host = "127.0.0.1"

        if self.current_mode == "usb":
            launch_phone_app("127.0.0.1")
        elif self.current_mode == "wifi":
            if self.current_host:
                launch_phone_app(self.current_host)

            def auto_wifi_discovery():
                devs = discover_devices_udp(timeout=3.0)
                if devs:
                    found_ip, _ = devs[0]
                    self.save_config_value("CONNECTION_MODE", "wifi")
                    self.save_config_value("WIFI_IP", found_ip)
                    if self.settings_win is not None:
                        def update_ip():
                            self.settings_win.entry_wifi_ip.delete(0, "end")
                            self.settings_win.entry_wifi_ip.insert(0, found_ip)
                        self.after(0, update_ip)
                    if found_ip != self.current_host or self.receiver is None:
                        launch_phone_app(found_ip)
                        self.after(0, lambda: self.switch_connection(found_ip, mode="wifi"))

            threading.Thread(target=auto_wifi_discovery, daemon=True).start()

        if self.current_mode == "wifi" and not self.current_host:
            self.status_text = "WebDroid: Buscando celular via Wi-Fi..."
            self._refresh_tray_menu()
            return

        self.stop_receiver()
        self.has_applied_settings = False
        self.receiver = WinReceiver(
            host=self.current_host,
            on_status=lambda st, h: self.after(0, lambda: self._on_receiver_status(st, h)),
            on_reply=lambda line: self.after(0, lambda: self._on_receiver_reply(line)),
            on_frame=self.on_frame,
            on_vcam_status=lambda ok, info: self.after(0, lambda: self._on_vcam_status(ok, info)),
        )
        self.receiver.preview_active = self.preview_enabled
        self.receiver.start()

    def stop_receiver(self):
        if self.receiver is not None:
            self.receiver.stop()
            self.receiver = None

    def switch_connection(self, host, mode="usb"):
        self.stop_receiver()
        self.start_receiver(host=host, mode=mode)

    def _on_receiver_status(self, status: str, host: str):
        if status == "connected":
            self._is_disconnected = False
            is_usb = host == "127.0.0.1"
            self.status_text = "WebDroid: Conectado (USB)" if is_usb else f"WebDroid: Conectado (Wi-Fi: {host})"
            if not self.has_applied_settings:
                self.has_applied_settings = True
                self.after(1500, self.apply_saved_settings)
        else:
            self._is_disconnected = True
            self.status_text = "WebDroid: Desconectado"
        self._refresh_tray_menu()
        if self.settings_win is not None:
            self.settings_win.update_connection_status(status, host)

    def _on_receiver_reply(self, line: str):
        if self.settings_win is None:
            return
        if line.startswith("REPLY:CAMERAS:"):
            cams = line.split(":", 2)[2].split(";")
            self.settings_win.update_cameras(cams)
        elif line.startswith("REPLY:LUTS:"):
            luts = line.split(":", 2)[2].split(";")
            self.settings_win.update_luts(luts)
        elif line.startswith("REPLY:CURRENT_LUT:"):
            curr = line.split(":", 2)[2]
            self.settings_win.select_lut(curr)

    def _on_vcam_status(self, active: bool, info: str):
        self.vcam_text = f"Câmera Virtual: {info}" if active else "Câmera Virtual: Indisponível"
        self._refresh_tray_menu()
        if self.settings_win is not None:
            self.settings_win.update_vcam_status(active, info)

    def show_settings(self):
        if self.settings_win is None:
            self.settings_win = SettingsWindow(self)
        self.settings_win.deiconify()
        self.settings_win.lift()
        self.settings_win.focus_force()
        self.send_cmd("CMD:GET_CAMERAS")
        self.send_cmd("CMD:GET_LUTS")

    def toggle_preview(self):
        self.preview_enabled = not self.preview_enabled
        if self.receiver is not None:
            self.receiver.preview_active = self.preview_enabled
        if self.preview_enabled:
            if self.preview_win is None:
                self.preview_win = PreviewWindow(self, on_close_callback=self._on_preview_closed)
            else:
                self.preview_win.reopen()
        else:
            if self.preview_win is not None:
                self.preview_win._running = False
                self.preview_win.withdraw()
        self._refresh_tray_menu()

    def _on_preview_closed(self):
        self.preview_enabled = False
        if self.receiver is not None:
            self.receiver.preview_active = False
        self._refresh_tray_menu()

    def _build_tray_menu(self):
        preview_label = "Desligar Preview" if self.preview_enabled else "Ligar Preview"
        return pystray.Menu(
            pystray.MenuItem(self.status_text, None, enabled=False),
            pystray.MenuItem(self.vcam_text, None, enabled=False),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Abrir Configurações", lambda icon, item: self.after(0, self.show_settings), default=True),
            pystray.MenuItem(preview_label, lambda icon, item: self.after(0, self.toggle_preview)),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("Sair", lambda icon, item: self.after(0, self.quit_app)),
        )

    def _create_tray_icon(self):
        return pystray.Icon(
            "webdroid_tray",
            create_tray_icon_image(),
            "WebDroid",
            menu=self._build_tray_menu(),
        )

    def _refresh_tray_menu(self):
        if hasattr(self, "tray_icon") and self.tray_icon is not None:
            self.tray_icon.menu = self._build_tray_menu()
            try:
                self.tray_icon.update_menu()
            except Exception:
                pass

    def quit_app(self):
        try:
            self.send_cmd("CMD:QUIT_APP")
            time.sleep(0.15)
        except Exception:
            pass
        try:
            run_adb(["shell", "am", "force-stop", "com.webdroid.app"], timeout=1.5)
            run_adb(["forward", "--remove-all"], timeout=1.0)
        except Exception:
            pass
        self.stop_receiver()
        self._flush_settings_sync()
        if hasattr(self, "tray_icon") and self.tray_icon is not None:
            try:
                self.tray_icon.stop()
            except Exception:
                pass
        self.quit()


def main():
    open_settings = "--settings" in sys.argv or "-s" in sys.argv
    app = WebDroidWinApp(open_settings_on_start=open_settings)
    app.mainloop()


if __name__ == "__main__":
    main()
