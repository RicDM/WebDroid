import os
import signal
import subprocess
import sys
import threading
import time
import json

import gi
gi.require_version("Gtk", "3.0")
gi.require_version("AppIndicator3", "0.1")
from gi.repository import Gtk, AppIndicator3, GLib

TARGET_BIN = os.path.join(os.path.dirname(os.path.abspath(__file__)), "target", "release", "desktop-receiver")
RECEIVER_BIN = TARGET_BIN if os.path.exists(TARGET_BIN) else os.path.expanduser("~/.local/bin/webdroid-backend")
current_process = None
preview_process = None
preview_enabled = False
has_applied_settings = False
settings_file = os.path.expanduser("~/.webdroid_pc_settings.json")
saved_settings = {}
presets_file = os.path.expanduser("~/.webdroid_presets.json")
custom_presets = {}
current_host = "127.0.0.1"
current_mode = "wifi"
item_status = None

def load_settings():
    global saved_settings
    if os.path.exists(settings_file):
        try:
            with open(settings_file, "r") as f:
                saved_settings = json.load(f)
        except:
            pass
    
    # Migra/garante que o padrão atual seja Wi-Fi
    if not saved_settings.get("INITIAL_WIFI_DEFAULT_APPLIED"):
        saved_settings["CONNECTION_MODE"] = "wifi"
        saved_settings["INITIAL_WIFI_DEFAULT_APPLIED"] = True
        save_config_value("CONNECTION_MODE", "wifi")
        save_config_value("INITIAL_WIFI_DEFAULT_APPLIED", True)

def save_config_value(key, val):
    global saved_settings
    saved_settings[key] = val
    try:
        with open(settings_file, "w") as f:
            json.dump(saved_settings, f, indent=2)
    except:
        pass

def discover_devices_udp(timeout=2.0):
    import socket
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    s.settimeout(0.3)
    devices = []
    seen = set()
    try:
        # Broadcast discovery request to 255.255.255.255
        try:
            s.sendto(b"WEBDROID_DISCOVER\n", ("255.255.255.255", 54325))
        except Exception:
            pass

        # Also attempt local subnet broadcast (e.g. 192.168.1.255)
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

def load_custom_presets():
    global custom_presets
    if os.path.exists(presets_file):
        try:
            with open(presets_file, "r", encoding="utf-8") as f:
                custom_presets = json.load(f)
        except Exception as e:
            print(f"Erro ao carregar presets personalizados: {e}")
            custom_presets = {}
    return custom_presets

def save_custom_presets():
    global custom_presets
    try:
        with open(presets_file, "w", encoding="utf-8") as f:
            json.dump(custom_presets, f, indent=2, ensure_ascii=False)
    except Exception as e:
        print(f"Erro ao salvar presets personalizados: {e}")

def save_setting(cmd):
    global saved_settings
    # We use the command prefix as key. E.g. "CMD:SET_RES:1920:1080" -> key "CMD:SET_RES"
    parts = cmd.split(":")
    if len(parts) >= 3 and parts[0] == "CMD":
        if parts[1].startswith("SET_"):
            key = parts[0] + ":" + parts[1]
            # value is the rest
            val = ":".join(parts[2:])
            saved_settings[key] = val
            try:
                with open(settings_file, "w") as f:
                    json.dump(saved_settings, f)
            except:
                pass

def apply_saved_settings():
    for key, val in saved_settings.items():
        if key == "CMD:SET_CAMERA" or key.startswith("CONNECTION_") or key.startswith("WIFI_"):
            continue # Let the UI handle camera/connection selection if possible
        send_cmd(f"{key}:{val}")


def launch_phone_app(ip=None):
    def worker():
        try:
            # 1. Se for conexão Wi-Fi com IP conhecido, tenta conectar ADB sem fio (caso ativo no celular)
            if ip and ip != "127.0.0.1":
                try:
                    subprocess.run(["adb", "connect", f"{ip}:5555"], capture_output=True, timeout=1.0)
                except:
                    pass

            # 2. Acorda a tela e remove bloqueio de tela
            subprocess.run(["adb", "shell", "input", "keyevent", "KEYCODE_WAKEUP"], capture_output=True, timeout=1.5)
            subprocess.run(["adb", "shell", "wm", "dismiss-keyguard"], capture_output=True, timeout=1.5)

            # 3. Configura redirecionamento se for USB
            subprocess.run(["adb", "forward", "tcp:54321", "tcp:54321"], capture_output=True, timeout=1.0)
            subprocess.run(["adb", "forward", "tcp:54322", "tcp:54322"], capture_output=True, timeout=1.0)

            # 4. Inicia o app no celular
            subprocess.run(["adb", "shell", "am", "start", "-n", "com.webdroid.app/.MainActivity"], capture_output=True, timeout=2.0)
            print("Tentativa de inicialização remota do app no celular enviada via ADB.")
        except Exception as e:
            print(f"Aviso na inicialização remota via ADB: {e}")

        # 5. Também envia pacote UDP broadcast de WAKEUP (desperta o app via Wi-Fi mesmo sem ADB)
        try:
            import socket
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            sock.sendto(b"WEBDROID_WAKEUP\n", ("255.255.255.255", 54325))
            if ip and ip != "127.0.0.1":
                sock.sendto(b"WEBDROID_WAKEUP\n", (ip, 54325))
            sock.close()
        except Exception as e:
            print(f"Aviso no envio de WEBDROID_WAKEUP: {e}")

    threading.Thread(target=worker, daemon=True).start()

def check_adb_and_launch_app():
    launch_phone_app("127.0.0.1")

def start_receiver(host=None, mode=None):
    global current_host, current_mode, current_process
    
    if mode is not None:
        current_mode = mode
    else:
        current_mode = saved_settings.get("CONNECTION_MODE", "wifi")
        
    if host is not None:
        current_host = host
    else:
        if current_mode == "wifi":
            current_host = saved_settings.get("WIFI_IP", "").strip()
        else:
            current_host = "127.0.0.1"

    if current_mode == "usb":
        launch_phone_app("127.0.0.1")
    elif current_mode == "wifi":
        if current_host:
            launch_phone_app(current_host)
        # Launch automatic background discovery to auto-connect or auto-update IP
        def auto_wifi_discovery():
            devs = discover_devices_udp(timeout=3.0)
            if devs:
                found_ip, found_model = devs[0]
                print(f"Auto-descoberta Wi-Fi localizou: {found_model} ({found_ip})")
                save_config_value("CONNECTION_MODE", "wifi")
                save_config_value("WIFI_IP", found_ip)
                if settings_win is not None:
                    GLib.idle_add(settings_win.entry_wifi_ip.set_text, found_ip)
                if found_ip != current_host or current_process is None:
                    launch_phone_app(found_ip)
                    switch_connection(found_ip, mode="wifi")
        threading.Thread(target=auto_wifi_discovery, daemon=True).start()

    if current_mode == "wifi" and not current_host:
        print("Aguardando descoberta automática do IP Wi-Fi do celular...")
        if item_status is not None:
            GLib.idle_add(item_status.set_label, "WebDroid: Buscando celular via Wi-Fi...")
        return
    
    if current_process is None or current_process.poll() is not None:
        try:
            current_process = subprocess.Popen(
                [RECEIVER_BIN, current_host],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                bufsize=1
            )
            print(f"WebDroid Backend started for host {current_host} (mode: {current_mode}).")
            
            def stdout_reader():
                while current_process and current_process.poll() is None:
                    line = current_process.stdout.readline()
                    if not line: break
                    line = line.strip()
                    if line.startswith("STATUS:CONNECTED:"):
                        target = line.split(":", 2)[2]
                        if settings_win is not None:
                            GLib.idle_add(settings_win.update_connection_status, "connected", target)
                        if item_status is not None:
                            is_usb = (target == "127.0.0.1")
                            txt = "WebDroid: Conectado (USB)" if is_usb else f"WebDroid: Conectado (Wi-Fi: {target})"
                            GLib.idle_add(item_status.set_label, txt)
                    elif line.startswith("STATUS:DISCONNECTED:"):
                        target = line.split(":", 2)[2]
                        if settings_win is not None:
                            GLib.idle_add(settings_win.update_connection_status, "disconnected", target)
                        if item_status is not None:
                            GLib.idle_add(item_status.set_label, "WebDroid: Desconectado")
                    elif line.startswith("REPLY:CAMERAS:"):
                        cams = line.split(":", 2)[2].split(";")
                        if settings_win is not None:
                            GLib.idle_add(settings_win.update_cameras, cams)
                    elif line.startswith("REPLY:LUTS:"):
                        luts = line.split(":", 2)[2].split(";")
                        if settings_win is not None:
                            GLib.idle_add(settings_win.update_luts, luts)
                    elif line.startswith("REPLY:CURRENT_LUT:"):
                        curr = line.split(":", 2)[2]
                        if settings_win is not None:
                            GLib.idle_add(settings_win.select_lut, curr)
                    elif line.startswith("REPLY:ERROR:"):
                        err_msg = line.split(":", 2)[2]
                        print(f"Mensagem do WebDroid: {err_msg}")
            
            threading.Thread(target=stdout_reader, daemon=True).start()
            
        except Exception as e:
            print(f"Failed to start receiver: {e}")

def switch_connection(host, mode="usb"):
    global has_applied_settings
    has_applied_settings = False
    stop_receiver()
    time.sleep(0.15)
    start_receiver(host=host, mode=mode)

def stop_receiver():
    global current_process
    if current_process is not None and current_process.poll() is None:
        try:
            current_process.stdin.write("QUIT\n")
            current_process.stdin.flush()
            current_process.wait(timeout=3)
        except:
            current_process.kill()
        current_process = None
        print("WebDroid Backend stopped.")

def send_cmd(cmd):
    global current_process
    save_setting(cmd)
    if current_process is not None and current_process.poll() is None:
        try:
            current_process.stdin.write(f"{cmd}\n")
            current_process.stdin.flush()
            print(f"Sent: {cmd}")
        except Exception as e:
            print(f"Error sending command: {e}")
# Audio virtual mic functions removed per user request



def toggle_preview(widget):
    global preview_enabled, preview_process
    preview_enabled = not preview_enabled
    if preview_enabled:
        widget.set_label("Desligar Preview")
        
        if preview_process is None or preview_process.poll() is not None:
            cmd = ["gst-launch-1.0", "-v", "tcpclientsrc", "host=127.0.0.1", "port=54323", "!", "gdpdepay", "!", "autovideosink", "sync=false"]
            preview_process = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            print("Preview started")
    else:
        widget.set_label("Ligar Preview")
        if preview_process is not None:
            preview_process.terminate()
            try:
                preview_process.wait(timeout=2)
            except subprocess.TimeoutExpired:
                preview_process.kill()
            preview_process = None
            
        print("Preview stopped")

def check_background_processes():
    global preview_enabled, preview_process, has_applied_settings, current_process
    
    if not has_applied_settings and current_process is not None and current_process.poll() is None:
        # Give it a tiny bit of time to connect, then apply settings
        GLib.timeout_add(2000, apply_saved_settings)
        has_applied_settings = True
    
    # 2. Maintain Video Pipeline ONLY if preview is enabled
    if preview_enabled:
        if preview_process is not None and preview_process.poll() is not None:
            print("Preview process died unexpectedly (stream reset?), restarting...")
            cmd = ["gst-launch-1.0", "-v", "tcpclientsrc", "host=127.0.0.1", "port=54323", "!", "gdpdepay", "!", "autovideosink", "sync=false"]
            preview_process = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            
    return True # return True so GLib keeps calling this timeout

class SettingsWindow(Gtk.Window):
    def __init__(self):
        super().__init__(title="WebDroid Studio - Configurações")
        self.set_default_size(360, 680)
        self.set_position(Gtk.WindowPosition.CENTER)
        
        self.connect("delete-event", self.on_delete_event)
        self.sliders = {}
        self.slider_boxes = {}

        scroll = Gtk.ScrolledWindow()
        scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        self.add(scroll)

        vbox = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        vbox.set_border_width(12)
        scroll.add(vbox)

        def add_section_header(title):
            lbl = Gtk.Label()
            lbl.set_markup(f"<b>{GLib.markup_escape_text(title)}</b>")
            lbl.set_alignment(0.0, 0.5)
            lbl.set_margin_top(8)
            vbox.pack_start(lbl, False, False, 0)
            sep = Gtk.Separator(orientation=Gtk.Orientation.HORIZONTAL)
            vbox.pack_start(sep, False, False, 0)

        # --- 0. CONEXÃO (USB / WI-FI) ---
        add_section_header("📡 Conexão (USB / Wi-Fi)")

        mode = saved_settings.get("CONNECTION_MODE", "wifi")
        saved_ip = saved_settings.get("WIFI_IP", "")

        hbox_mode = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=6)
        self.btn_mode_usb = Gtk.RadioButton.new_with_label(None, "🔌 USB (Cabo / ADB)")
        self.btn_mode_wifi = Gtk.RadioButton.new_with_label_from_widget(self.btn_mode_usb, "📶 Wi-Fi (Sem Fio)")
        
        if mode == "wifi":
            self.btn_mode_wifi.set_active(True)
        else:
            self.btn_mode_usb.set_active(True)

        hbox_mode.pack_start(self.btn_mode_usb, True, True, 0)
        hbox_mode.pack_start(self.btn_mode_wifi, True, True, 0)
        vbox.pack_start(hbox_mode, False, False, 0)

        # Wi-Fi Controls Box
        self.box_wifi_ctrl = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=5)
        
        hbox_wifi_input = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        lbl_ip = Gtk.Label(label="IP Celular:")
        lbl_ip.set_size_request(85, -1)
        lbl_ip.set_alignment(0.0, 0.5)
        hbox_wifi_input.pack_start(lbl_ip, False, False, 0)

        self.entry_wifi_ip = Gtk.Entry()
        self.entry_wifi_ip.set_placeholder_text("Ex: 192.168.1.50")
        if saved_ip:
            self.entry_wifi_ip.set_text(saved_ip)
        hbox_wifi_input.pack_start(self.entry_wifi_ip, True, True, 0)

        btn_discover = Gtk.Button(label="🔍 Buscar")
        btn_discover.connect("clicked", self.on_discover_clicked)
        hbox_wifi_input.pack_start(btn_discover, False, False, 0)
        self.box_wifi_ctrl.pack_start(hbox_wifi_input, False, False, 0)

        hbox_wifi_btn = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        self.btn_connect_wifi = Gtk.Button(label="⚡ Conectar via Wi-Fi")
        self.btn_connect_wifi.connect("clicked", self.on_connect_wifi_clicked)
        hbox_wifi_btn.pack_start(self.btn_connect_wifi, True, True, 0)
        self.box_wifi_ctrl.pack_start(hbox_wifi_btn, False, False, 0)

        vbox.pack_start(self.box_wifi_ctrl, False, False, 0)

        # Status Label
        self.lbl_conn_status = Gtk.Label()
        self.lbl_conn_status.set_alignment(0.0, 0.5)
        initial_status = f"Conectando a {current_host}..."
        self.lbl_conn_status.set_markup(f"<span foreground='#FFAA00'><b>Status:</b> {initial_status}</span>")
        vbox.pack_start(self.lbl_conn_status, False, False, 2)

        self.btn_mode_usb.connect("toggled", self.on_connection_mode_toggled)
        self.update_wifi_ctrl_visibility()

        # --- 1. LENTE & CÂMERA ---
        add_section_header("📷 Lente & Dispositivo")
        
        hbox_cam = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        lbl_cam = Gtk.Label(label="Câmera:")
        lbl_cam.set_size_request(85, -1)
        lbl_cam.set_alignment(0.0, 0.5)
        hbox_cam.pack_start(lbl_cam, False, False, 0)
        self.camera_combo = Gtk.ComboBoxText()
        self.camera_combo.connect("changed", self.on_camera_changed)
        hbox_cam.pack_start(self.camera_combo, True, True, 0)
        vbox.pack_start(hbox_cam, False, False, 0)
        self.updating_cameras = False

        # --- 2. TRANSMISSÃO & FORMATO ---
        add_section_header("📺 Formato de Vídeo")
        
        # Resolução
        hbox_res = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        lbl_res = Gtk.Label(label="Resolução:")
        lbl_res.set_size_request(85, -1)
        lbl_res.set_alignment(0.0, 0.5)
        hbox_res.pack_start(lbl_res, False, False, 0)
        for label, cmd in [("480p", "CMD:SET_RES:640:480"), ("720p", "CMD:SET_RES:1280:720"), ("1080p", "CMD:SET_RES:1920:1080"), ("4K", "CMD:SET_RES:3840:2160")]:
            btn = Gtk.Button(label=label)
            btn.connect("clicked", lambda x, c=cmd: send_cmd(c))
            hbox_res.pack_start(btn, True, True, 0)
        vbox.pack_start(hbox_res, False, False, 0)

        # FPS & Bitrate
        hbox_fps_bit = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        lbl_fps = Gtk.Label(label="Taxa/Fluxo:")
        lbl_fps.set_size_request(85, -1)
        lbl_fps.set_alignment(0.0, 0.5)
        hbox_fps_bit.pack_start(lbl_fps, False, False, 0)
        for label, cmd in [("30 FPS", "CMD:SET_FPS:30"), ("60 FPS", "CMD:SET_FPS:60")]:
            btn = Gtk.Button(label=label)
            btn.connect("clicked", lambda x, c=cmd: send_cmd(c))
            hbox_fps_bit.pack_start(btn, True, True, 0)
        for label, cmd in [("Bit. Med", "CMD:SET_BITRATE:1"), ("Bit. High", "CMD:SET_BITRATE:2")]:
            btn = Gtk.Button(label=label)
            btn.connect("clicked", lambda x, c=cmd: send_cmd(c))
            hbox_fps_bit.pack_start(btn, True, True, 0)
        vbox.pack_start(hbox_fps_bit, False, False, 0)

        btn_bokeh = Gtk.Button(label="🎭 Alternar Efeito Bokeh (Desfoque de Fundo)")
        btn_bokeh.connect("clicked", lambda x: send_cmd("CMD:TOGGLE_BOKEH"))
        vbox.pack_start(btn_bokeh, False, False, 0)

        # --- 3. PRESETS PROFISSIONAIS ---
        add_section_header("🎨 Presets Rápidos")
        
        hbox_presets1 = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        btn_natural = Gtk.Button(label="Padrão")
        btn_natural.connect("clicked", lambda x: self.apply_preset("natural"))
        hbox_presets1.pack_start(btn_natural, True, True, 0)

        btn_prof = Gtk.Button(label="Estúdio Pro")
        btn_prof.connect("clicked", lambda x: self.apply_preset("professional"))
        hbox_presets1.pack_start(btn_prof, True, True, 0)

        btn_cine = Gtk.Button(label="Cinemático")
        btn_cine.connect("clicked", lambda x: self.apply_preset("cinematic"))
        hbox_presets1.pack_start(btn_cine, True, True, 0)
        vbox.pack_start(hbox_presets1, False, False, 0)

        hbox_presets2 = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        btn_streamer = Gtk.Button(label="Streamer Clean")
        btn_streamer.connect("clicked", lambda x: self.apply_preset("streamer"))
        hbox_presets2.pack_start(btn_streamer, True, True, 0)

        btn_bw = Gtk.Button(label="P&B Art")
        btn_bw.connect("clicked", lambda x: self.apply_preset("bw_art"))
        hbox_presets2.pack_start(btn_bw, True, True, 0)

        btn_reset = Gtk.Button(label="🔄 Resetar")
        btn_reset.connect("clicked", lambda x: self.reset_adjustments())
        hbox_presets2.pack_start(btn_reset, True, True, 0)
        vbox.pack_start(hbox_presets2, False, False, 0)

        # Seus Presets Salvos
        hbox_custom_ctrl = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        self.custom_preset_combo = Gtk.ComboBoxText()
        self.custom_preset_combo.connect("changed", self.on_custom_preset_combo_changed)
        hbox_custom_ctrl.pack_start(self.custom_preset_combo, True, True, 0)

        self.btn_apply_custom = Gtk.Button(label="▶ Aplicar")
        self.btn_apply_custom.connect("clicked", lambda x: self.on_apply_custom_clicked())
        hbox_custom_ctrl.pack_start(self.btn_apply_custom, False, False, 0)

        self.btn_delete_custom = Gtk.Button(label="🗑 Excluir")
        self.btn_delete_custom.connect("clicked", self.on_delete_preset_clicked)
        hbox_custom_ctrl.pack_start(self.btn_delete_custom, False, False, 0)
        vbox.pack_start(hbox_custom_ctrl, False, False, 0)

        btn_save_custom = Gtk.Button(label="💾 Salvar Ajustes Atuais como Novo Preset")
        btn_save_custom.connect("clicked", self.on_save_preset_clicked)
        vbox.pack_start(btn_save_custom, False, False, 0)

        self.preset_widgets = [hbox_presets1, hbox_presets2, hbox_custom_ctrl, btn_save_custom]

        # Helper for sliders
        def create_slider(name, min_val, max_val, default_val, step, digits, cmd_prefix):
            hbox = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
            lbl = Gtk.Label(label=name)
            lbl.set_size_request(85, -1)
            lbl.set_alignment(0.0, 0.5)
            hbox.pack_start(lbl, False, False, 0)
            
            try:
                start_val = float(saved_settings.get(cmd_prefix, default_val))
            except (ValueError, TypeError):
                start_val = float(default_val)
            adj = Gtk.Adjustment(value=start_val, lower=min_val, upper=max_val, step_increment=step, page_increment=step*10, page_size=0)
            scale = Gtk.Scale(orientation=Gtk.Orientation.HORIZONTAL, adjustment=adj)
            scale.set_digits(digits)
            scale.set_value_pos(Gtk.PositionType.RIGHT)
            
            def on_changed(w):
                val = w.get_value()
                send_cmd(f"{cmd_prefix}:{val}")
            
            scale.connect("value-changed", on_changed)
            hbox.pack_start(scale, True, True, 0)
            
            self.sliders[cmd_prefix] = (adj, default_val)
            self.slider_boxes[cmd_prefix] = hbox
            return hbox

        # --- 4. EXPOSIÇÃO & DINÂMICA ---
        add_section_header("💡 Exposição & Dinâmica")
        vbox.pack_start(create_slider("Exposição", -2.0, 2.0, 0.0, 0.1, 1, "CMD:SET_EXPOSURE"), False, False, 0)
        vbox.pack_start(create_slider("Brilho", -100, 100, 0, 1, 0, "CMD:SET_BRIGHTNESS"), False, False, 0)
        vbox.pack_start(create_slider("Contraste", -100, 100, 0, 1, 0, "CMD:SET_CONTRAST"), False, False, 0)
        vbox.pack_start(create_slider("Realces", -100, 100, 0, 1, 0, "CMD:SET_HIGHLIGHTS"), False, False, 0)
        vbox.pack_start(create_slider("Sombras", -100, 100, 0, 1, 0, "CMD:SET_SHADOWS"), False, False, 0)
        vbox.pack_start(create_slider("Gamma", 0.5, 2.5, 1.0, 0.05, 2, "CMD:SET_GAMMA"), False, False, 0)
        vbox.pack_start(create_slider("Nív. Preto", -50, 50, 0, 1, 0, "CMD:SET_BLACKLEVEL"), False, False, 0)

        # --- 5. CORES & BALANÇO DE BRANCO ---
        add_section_header("🌈 Cor & Temperatura")
        vbox.pack_start(create_slider("Temp (K)", 2500, 8500, 5000, 50, 0, "CMD:SET_TEMP"), False, False, 0)
        vbox.pack_start(create_slider("Tint (V/M)", -100, 100, 0, 1, 0, "CMD:SET_TINT"), False, False, 0)
        vbox.pack_start(create_slider("Vibração", -100, 100, 0, 1, 0, "CMD:SET_VIBRANCE"), False, False, 0)
        vbox.pack_start(create_slider("Saturação", -100, 100, 0, 1, 0, "CMD:SET_SATURATION"), False, False, 0)
        vbox.pack_start(create_slider("Matiz (Hue)", -180, 180, 0, 1, 0, "CMD:SET_HUE"), False, False, 0)

        # --- 6. MISTURA DE CORES (LIGHTROOM HSL COLOR MIXER) ---
        add_section_header("🎨 Mistura de Cores (Color Mixer / HSL)")

        COLOR_BANDS = [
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
        for idx, _, _ in COLOR_BANDS:
            try:
                h = float(saved_settings.get(f"CMD:SET_MIX_HUE_{idx}", 0.0))
            except (ValueError, TypeError): h = 0.0
            try:
                s = float(saved_settings.get(f"CMD:SET_MIX_SAT_{idx}", 0.0))
            except (ValueError, TypeError): s = 0.0
            try:
                l = float(saved_settings.get(f"CMD:SET_MIX_LUM_{idx}", 0.0))
            except (ValueError, TypeError): l = 0.0
            self.color_mix[idx] = [h, s, l]

        self.current_mix_band = 1 # Inicia no Laranja (pele/tons quentes)
        self.updating_mix_sliders = False

        hbox_c1 = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=4)
        hbox_c2 = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=4)
        self.color_band_buttons = {}

        for i, (idx, name, icon) in enumerate(COLOR_BANDS):
            btn = Gtk.Button(label=f"{icon} {name}")
            btn.connect("clicked", lambda w, b=idx: self.select_color_mix_band(b))
            self.color_band_buttons[idx] = btn
            if i < 4:
                hbox_c1.pack_start(btn, True, True, 0)
            else:
                hbox_c2.pack_start(btn, True, True, 0)

        vbox.pack_start(hbox_c1, False, False, 0)
        vbox.pack_start(hbox_c2, False, False, 0)

        self.lbl_active_color = Gtk.Label()
        self.lbl_active_color.set_markup("<b>Cor selecionada:</b> 🟠 Laranja")
        self.lbl_active_color.set_alignment(0.0, 0.5)
        vbox.pack_start(self.lbl_active_color, False, False, 2)

        def create_mix_slider(label_text, param_idx, cmd_type):
            hbox = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
            lbl = Gtk.Label(label=label_text)
            lbl.set_size_request(85, -1)
            lbl.set_alignment(0.0, 0.5)
            hbox.pack_start(lbl, False, False, 0)

            adj = Gtk.Adjustment(value=0.0, lower=-100.0, upper=100.0, step_increment=1.0, page_increment=10.0, page_size=0)
            scale = Gtk.Scale(orientation=Gtk.Orientation.HORIZONTAL, adjustment=adj)
            scale.set_digits(0)
            scale.set_value_pos(Gtk.PositionType.RIGHT)

            def on_val_changed(w):
                if not self.updating_mix_sliders:
                    val = w.get_value()
                    self.color_mix[self.current_mix_band][param_idx] = val
                    send_cmd(f"CMD:SET_MIX_{cmd_type}_{self.current_mix_band}:{val}")

            scale.connect("value-changed", on_val_changed)
            hbox.pack_start(scale, True, True, 0)
            return adj, hbox

        self.adj_mix_hue, box_hue = create_mix_slider("Matiz", 0, "HUE")
        self.adj_mix_sat, box_sat = create_mix_slider("Saturação", 1, "SAT")
        self.adj_mix_lum, box_lum = create_mix_slider("Luminância", 2, "LUM")

        vbox.pack_start(box_hue, False, False, 0)
        vbox.pack_start(box_sat, False, False, 0)
        vbox.pack_start(box_lum, False, False, 0)

        hbox_mix_actions = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        btn_reset_curr_color = Gtk.Button(label="↺ Resetar Cor")
        btn_reset_curr_color.connect("clicked", lambda x: self.reset_current_color_mix())
        hbox_mix_actions.pack_start(btn_reset_curr_color, True, True, 0)

        btn_reset_all_colors = Gtk.Button(label="🔄 Resetar Todas as Cores")
        btn_reset_all_colors.connect("clicked", lambda x: self.reset_all_color_mix())
        hbox_mix_actions.pack_start(btn_reset_all_colors, True, True, 0)
        vbox.pack_start(hbox_mix_actions, False, False, 0)

        self.color_mix_widgets = [
            hbox_c1, hbox_c2, self.lbl_active_color,
            box_hue, box_sat, box_lum, hbox_mix_actions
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

        # --- 7. NITIDEZ & TRATAMENTO DE IMAGEM ---
        add_section_header("✨ Nitidez & Tratamento de Pele")
        vbox.pack_start(create_slider("Nitidez", -100, 100, 0, 1, 0, "CMD:SET_SHARPNESS"), False, False, 0)
        vbox.pack_start(create_slider("Claridade", -100, 100, 0, 1, 0, "CMD:SET_CLARITY"), False, False, 0)
        vbox.pack_start(create_slider("Suav. Pele", 0, 100, 0, 1, 0, "CMD:SET_SMOOTHING"), False, False, 0)
        vbox.pack_start(create_slider("Red. Ruído", 0, 100, 50, 1, 0, "CMD:SET_DENOISE"), False, False, 0)

        # --- 8. LENTE & ÓPTICA ---
        add_section_header("🔍 Óptica & Estilo")
        vbox.pack_start(create_slider("Zoom", 1.0, 5.0, 1.0, 0.1, 1, "CMD:SET_ZOOM"), False, False, 0)
        vbox.pack_start(create_slider("Vinheta", 0, 100, 0, 1, 0, "CMD:SET_VIGNETTE"), False, False, 0)

        # --- 8.5 CURVA LOG (CINEMA) ---
        add_section_header("🎬 Curva de Cor (Perfil LOG)")
        hbox_log = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        for label, p_idx in [("Rec.709 (Off)", 0), ("Samsung Log", 1), ("Apple Log", 2), ("Xiaomi Log", 3), ("Sony S-Log3", 4)]:
            btn = Gtk.Button(label=label)
            btn.connect("clicked", lambda x, p=p_idx: self.on_log_profile_clicked(p))
            hbox_log.pack_start(btn, True, True, 0)
        vbox.pack_start(hbox_log, False, False, 0)
        vbox.pack_start(create_slider("Intens. LOG", 0, 100, 100, 5, 0, "CMD:SET_LOG_INTENSITY"), False, False, 0)

        self.lbl_log_notice = Gtk.Label()
        self.lbl_log_notice.set_markup("<span foreground='#00e5ff' size='small'><b>🎬 Modo LOG Ativo:</b> Controles de cor manuais bloqueados para manter a curva pura de cinema. Ajuste via LUT e Exposição/WB.</span>")
        self.lbl_log_notice.set_line_wrap(True)
        self.lbl_log_notice.set_alignment(0.0, 0.5)
        self.lbl_log_notice.set_no_show_all(True)
        vbox.pack_start(self.lbl_log_notice, False, False, 4)

        # --- 9. FILTROS LUT (.CUBE) ---
        add_section_header("🎞️ Filtro de Cor (LUT 3D)")
        self.lut_combo = Gtk.ComboBoxText()
        self.lut_combo.append_text("Nenhum")
        self.lut_combo.set_active(0)
        self.lut_combo.connect("changed", self.on_lut_changed)
        vbox.pack_start(self.lut_combo, False, False, 0)
        vbox.pack_start(create_slider("Intens. LUT", 0, 100, 100, 5, 0, "CMD:SET_LUT_INTENSITY"), False, False, 0)
        self.updating_luts = False
        
        btn_import = Gtk.Button(label="📁 Importar arquivo .cube do PC")
        btn_import.connect("clicked", self.on_import_cube)
        vbox.pack_start(btn_import, False, False, 0)

        self.select_color_mix_band(1)
        self.refresh_custom_presets_combo()

        cur_log = int(saved_settings.get("LOG_PROFILE", 0))
        self.update_log_controls_state(cur_log > 0)

    def on_log_profile_clicked(self, p_idx):
        send_cmd(f"CMD:SET_LOG_PROFILE:{p_idx}")
        save_config_value("LOG_PROFILE", p_idx)
        self.update_log_controls_state(p_idx > 0)

    def update_log_controls_state(self, is_log):
        if hasattr(self, "lbl_log_notice"):
            self.lbl_log_notice.set_visible(is_log)
        if "CMD:SET_LOG_INTENSITY" in self.slider_boxes:
            self.slider_boxes["CMD:SET_LOG_INTENSITY"].set_visible(is_log)
        for cmd in getattr(self, "color_slider_cmds", []):
            if cmd in self.slider_boxes:
                self.slider_boxes[cmd].set_sensitive(not is_log)
        for w in getattr(self, "color_mix_widgets", []):
            w.set_sensitive(not is_log)
        for w in getattr(self, "preset_widgets", []):
            w.set_sensitive(not is_log)

    def set_slider_value(self, cmd_prefix, value):
        if cmd_prefix in self.sliders:
            adj, _ = self.sliders[cmd_prefix]
            f_val = float(value)
            if adj.get_value() != f_val:
                adj.set_value(f_val)
            else:
                send_cmd(f"{cmd_prefix}:{f_val}")

    def refresh_custom_presets_combo(self, selected_name=None):
        self.updating_custom_presets = True
        self.custom_preset_combo.remove_all()
        names = sorted(custom_presets.keys())
        active_idx = -1
        if len(names) == 0:
            self.custom_preset_combo.append_text("Nenhum preset salvo")
            self.custom_preset_combo.set_active(0)
            self.btn_apply_custom.set_sensitive(False)
            self.btn_delete_custom.set_sensitive(False)
        else:
            for i, n in enumerate(names):
                self.custom_preset_combo.append_text(n)
                if selected_name and n == selected_name:
                    active_idx = i
            self.btn_apply_custom.set_sensitive(True)
            self.btn_delete_custom.set_sensitive(True)
            if active_idx >= 0:
                self.custom_preset_combo.set_active(active_idx)
            else:
                self.custom_preset_combo.set_active(0)
        self.updating_custom_presets = False

    def on_custom_preset_combo_changed(self, combo):
        if not getattr(self, "updating_custom_presets", False):
            name = combo.get_active_text()
            if name and name in custom_presets:
                self.apply_custom_preset(name)

    def on_apply_custom_clicked(self):
        name = self.custom_preset_combo.get_active_text()
        if name and name in custom_presets:
            self.apply_custom_preset(name)

    def select_color_mix_band(self, band_idx):
        COLOR_NAMES = {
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
        name = COLOR_NAMES.get(band_idx, f"Canal {band_idx}")
        self.lbl_active_color.set_markup(f"<b>Cor selecionada:</b> {name}")

        self.updating_mix_sliders = True
        vals = self.color_mix.get(band_idx, [0.0, 0.0, 0.0])
        self.adj_mix_hue.set_value(float(vals[0]))
        self.adj_mix_sat.set_value(float(vals[1]))
        self.adj_mix_lum.set_value(float(vals[2]))
        self.updating_mix_sliders = False

    def reset_current_color_mix(self):
        b = self.current_mix_band
        self.color_mix[b] = [0.0, 0.0, 0.0]
        self.updating_mix_sliders = True
        self.adj_mix_hue.set_value(0.0)
        self.adj_mix_sat.set_value(0.0)
        self.adj_mix_lum.set_value(0.0)
        self.updating_mix_sliders = False
        send_cmd(f"CMD:SET_MIX_HUE_{b}:0")
        send_cmd(f"CMD:SET_MIX_SAT_{b}:0")
        send_cmd(f"CMD:SET_MIX_LUM_{b}:0")

    def reset_all_color_mix(self):
        for b in range(8):
            self.color_mix[b] = [0.0, 0.0, 0.0]
            send_cmd(f"CMD:SET_MIX_HUE_{b}:0")
            send_cmd(f"CMD:SET_MIX_SAT_{b}:0")
            send_cmd(f"CMD:SET_MIX_LUM_{b}:0")
        send_cmd("CMD:RESET_COLOR_MIX")
        self.select_color_mix_band(self.current_mix_band)

    def apply_custom_preset(self, name):
        if name in custom_presets:
            preset = custom_presets[name]
            for cmd_prefix, val in preset.items():
                if cmd_prefix == "LUT":
                    self.select_lut(val)
                    send_cmd(f"CMD:SET_LUT:{val}")
                elif cmd_prefix == "COLOR_MIX":
                    for b_str, vals in val.items():
                        b = int(b_str)
                        if b in self.color_mix:
                            self.color_mix[b] = list(vals)
                            send_cmd(f"CMD:SET_MIX_HUE_{b}:{vals[0]}")
                            send_cmd(f"CMD:SET_MIX_SAT_{b}:{vals[1]}")
                            send_cmd(f"CMD:SET_MIX_LUM_{b}:{vals[2]}")
                    self.select_color_mix_band(self.current_mix_band)
                else:
                    self.set_slider_value(cmd_prefix, val)
            print(f"Preset personalizado '{name}' aplicado com sucesso!")

    def on_save_preset_clicked(self, widget):
        dialog = Gtk.Dialog(
            title="Salvar Novo Preset",
            parent=self,
            flags=Gtk.DialogFlags.MODAL | Gtk.DialogFlags.DESTROY_WITH_PARENT
        )
        dialog.add_button("Cancelar", Gtk.ResponseType.CANCEL)
        dialog.add_button("Salvar", Gtk.ResponseType.OK)
        dialog.set_default_response(Gtk.ResponseType.OK)
        dialog.set_default_size(320, 130)

        box = dialog.get_content_area()
        box.set_spacing(10)
        box.set_border_width(15)

        lbl = Gtk.Label(label="Nome do novo preset:")
        lbl.set_alignment(0.0, 0.5)
        box.pack_start(lbl, False, False, 0)

        entry = Gtk.Entry()
        entry.set_placeholder_text("Ex: Estúdio Noite, Reunião Zoom...")
        entry.set_activates_default(True)
        box.pack_start(entry, False, False, 0)

        dialog.show_all()
        res = dialog.run()
        if res == Gtk.ResponseType.OK:
            preset_name = entry.get_text().strip()
            if preset_name:
                data = {}
                for prefix, (adj, _) in self.sliders.items():
                    data[prefix] = round(adj.get_value(), 2)
                lut_name = self.lut_combo.get_active_text()
                if lut_name:
                    data["LUT"] = lut_name
                # Persist Color Mixer HSL
                data["COLOR_MIX"] = {b: [round(v, 1) for v in vals] for b, vals in self.color_mix.items()}
                
                custom_presets[preset_name] = data
                save_custom_presets()
                self.refresh_custom_presets_combo(selected_name=preset_name)
                print(f"Preset '{preset_name}' salvo com sucesso!")
        dialog.destroy()

    def on_delete_preset_clicked(self, widget):
        preset_name = self.custom_preset_combo.get_active_text()
        if not preset_name or preset_name not in custom_presets:
            return

        dialog = Gtk.MessageDialog(
            parent=self,
            flags=Gtk.DialogFlags.MODAL,
            type=Gtk.MessageType.QUESTION,
            buttons=Gtk.ButtonsType.YES_NO,
            message_format=f"Deseja realmente excluir o preset '{preset_name}'?"
        )
        res = dialog.run()
        dialog.destroy()

        if res == Gtk.ResponseType.YES:
            if preset_name in custom_presets:
                del custom_presets[preset_name]
                save_custom_presets()
                self.refresh_custom_presets_combo()
                print(f"Preset '{preset_name}' excluído!")

    def reset_adjustments(self):
        for cmd_prefix, (adj, default_val) in self.sliders.items():
            adj.set_value(float(default_val))
        self.reset_all_color_mix()

    def apply_preset(self, preset):
        if preset == "natural":
            self.reset_adjustments()
        elif preset == "professional":
            self.set_slider_value("CMD:SET_TEMP", 5000)
            self.set_slider_value("CMD:SET_TINT", 0)
            self.set_slider_value("CMD:SET_EXPOSURE", -0.1)
            self.set_slider_value("CMD:SET_BRIGHTNESS", 0)
            self.set_slider_value("CMD:SET_CONTRAST", 12)
            self.set_slider_value("CMD:SET_HIGHLIGHTS", -20)
            self.set_slider_value("CMD:SET_SHADOWS", 10)
            self.set_slider_value("CMD:SET_SHARPNESS", 35)
            self.set_slider_value("CMD:SET_CLARITY", 15)
            self.set_slider_value("CMD:SET_SMOOTHING", 20)
            self.set_slider_value("CMD:SET_VIBRANCE", 5)
            self.set_slider_value("CMD:SET_SATURATION", 3)
            self.set_slider_value("CMD:SET_HUE", 0)
            self.set_slider_value("CMD:SET_GAMMA", 1.0)
            self.set_slider_value("CMD:SET_BLACKLEVEL", 0)
            self.set_slider_value("CMD:SET_VIGNETTE", 0)
            self.set_slider_value("CMD:SET_DENOISE", 50)
        elif preset == "cinematic":
            self.set_slider_value("CMD:SET_TEMP", 5300)
            self.set_slider_value("CMD:SET_TINT", 4)
            self.set_slider_value("CMD:SET_EXPOSURE", -0.3)
            self.set_slider_value("CMD:SET_BRIGHTNESS", -5)
            self.set_slider_value("CMD:SET_CONTRAST", 20)
            self.set_slider_value("CMD:SET_HIGHLIGHTS", -25)
            self.set_slider_value("CMD:SET_SHADOWS", 15)
            self.set_slider_value("CMD:SET_SHARPNESS", 25)
            self.set_slider_value("CMD:SET_CLARITY", 20)
            self.set_slider_value("CMD:SET_SMOOTHING", 10)
            self.set_slider_value("CMD:SET_VIBRANCE", -5)
            self.set_slider_value("CMD:SET_SATURATION", -5)
            self.set_slider_value("CMD:SET_HUE", 0)
            self.set_slider_value("CMD:SET_GAMMA", 1.05)
            self.set_slider_value("CMD:SET_BLACKLEVEL", 5)
            self.set_slider_value("CMD:SET_VIGNETTE", 30)
            self.set_slider_value("CMD:SET_DENOISE", 50)
        elif preset == "streamer":
            self.set_slider_value("CMD:SET_TEMP", 4900)
            self.set_slider_value("CMD:SET_TINT", -2)
            self.set_slider_value("CMD:SET_EXPOSURE", 0.1)
            self.set_slider_value("CMD:SET_BRIGHTNESS", 5)
            self.set_slider_value("CMD:SET_CONTRAST", 12)
            self.set_slider_value("CMD:SET_HIGHLIGHTS", -15)
            self.set_slider_value("CMD:SET_SHADOWS", 15)
            self.set_slider_value("CMD:SET_SHARPNESS", 40)
            self.set_slider_value("CMD:SET_CLARITY", 10)
            self.set_slider_value("CMD:SET_SMOOTHING", 35)
            self.set_slider_value("CMD:SET_VIBRANCE", 20)
            self.set_slider_value("CMD:SET_SATURATION", 10)
            self.set_slider_value("CMD:SET_HUE", 0)
            self.set_slider_value("CMD:SET_GAMMA", 1.0)
            self.set_slider_value("CMD:SET_BLACKLEVEL", -2)
            self.set_slider_value("CMD:SET_VIGNETTE", 10)
            self.set_slider_value("CMD:SET_DENOISE", 60)
        elif preset == "bw_art":
            self.set_slider_value("CMD:SET_VIBRANCE", -100)
            self.set_slider_value("CMD:SET_SATURATION", -100)
            self.set_slider_value("CMD:SET_CONTRAST", 30)
            self.set_slider_value("CMD:SET_HIGHLIGHTS", -20)
            self.set_slider_value("CMD:SET_SHADOWS", -10)
            self.set_slider_value("CMD:SET_SHARPNESS", 45)
            self.set_slider_value("CMD:SET_CLARITY", 25)
            self.set_slider_value("CMD:SET_SMOOTHING", 0)
            self.set_slider_value("CMD:SET_EXPOSURE", 0.0)
            self.set_slider_value("CMD:SET_BRIGHTNESS", 0)
            self.set_slider_value("CMD:SET_GAMMA", 1.0)
            self.set_slider_value("CMD:SET_BLACKLEVEL", 5)
            self.set_slider_value("CMD:SET_VIGNETTE", 25)
            self.set_slider_value("CMD:SET_DENOISE", 50)

    def update_wifi_ctrl_visibility(self):
        is_wifi = self.btn_mode_wifi.get_active()
        self.box_wifi_ctrl.set_visible(is_wifi)

    def on_connection_mode_toggled(self, widget):
        if not widget.get_active():
            return
        is_wifi = self.btn_mode_wifi.get_active()
        self.update_wifi_ctrl_visibility()
        if not is_wifi:
            save_config_value("CONNECTION_MODE", "usb")
            self.lbl_conn_status.set_markup("<span foreground='#FFAA00'><b>Status:</b> Conectando via USB (ADB)...</span>")
            switch_connection("127.0.0.1", mode="usb")
        else:
            save_config_value("CONNECTION_MODE", "wifi")
            ip = self.entry_wifi_ip.get_text().strip()
            if ip:
                self.lbl_conn_status.set_markup(f"<span foreground='#FFAA00'><b>Status:</b> Conectando via Wi-Fi ({ip})...</span>")
                switch_connection(ip, mode="wifi")
            else:
                self.lbl_conn_status.set_markup("<span foreground='#00E5FF'><b>Status:</b> Buscando celular na rede Wi-Fi...</span>")
                self.on_discover_clicked(self.btn_connect_wifi)

    def on_connect_wifi_clicked(self, widget):
        ip = self.entry_wifi_ip.get_text().strip()
        if not ip:
            self.lbl_conn_status.set_markup("<span foreground='#FF5555'><b>Status:</b> Informe o IP do celular.</span>")
            return
        save_config_value("CONNECTION_MODE", "wifi")
        save_config_value("WIFI_IP", ip)
        self.lbl_conn_status.set_markup(f"<span foreground='#00E5FF'><b>Status:</b> Testando e conectando a {ip}...</span>")
        
        def test_and_connect():
            import socket
            sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
            sock.settimeout(1.2)
            res = sock.connect_ex((ip, 54321))
            sock.close()
            
            def on_test_done():
                if res != 0:
                    self.lbl_conn_status.set_markup(f"<span foreground='#FFAA00'><b>Tentando conexão:</b> Porta 54321 em {ip} não respondeu de imediato. Abra o app WebDroid no celular e certifique-se de que estão na mesma rede Wi-Fi.</span>")
                else:
                    self.lbl_conn_status.set_markup(f"<span foreground='#00FF66'><b>Status:</b> Celular detectado! Estabelecendo fluxo...</span>")
                switch_connection(ip, mode="wifi")
            GLib.idle_add(on_test_done)

        threading.Thread(target=test_and_connect, daemon=True).start()

    def on_discover_clicked(self, widget):
        widget.set_sensitive(False)
        self.lbl_conn_status.set_markup("<span foreground='#00E5FF'><b>Status:</b> Buscando celular na rede Wi-Fi...</span>")
        
        def worker():
            devs = discover_devices_udp(timeout=1.8)
            def done():
                widget.set_sensitive(True)
                if devs:
                    ip, model = devs[0]
                    self.entry_wifi_ip.set_text(ip)
                    self.lbl_conn_status.set_markup(f"<span foreground='#00FF66'><b>Status:</b> Encontrado: <b>{model}</b> ({ip})</span>")
                    save_config_value("CONNECTION_MODE", "wifi")
                    save_config_value("WIFI_IP", ip)
                    switch_connection(ip, mode="wifi")
                else:
                    self.lbl_conn_status.set_markup("<span foreground='#FF5555'><b>Status:</b> Não detectado via broadcast. Digite o IP exibido na tela do app.</span>")
            GLib.idle_add(done)

        threading.Thread(target=worker, daemon=True).start()

    def update_connection_status(self, status, host):
        if status == "connected":
            is_usb = (host == "127.0.0.1")
            mode_str = "USB (127.0.0.1)" if is_usb else f"Wi-Fi ({host})"
            self.lbl_conn_status.set_markup(f"<span foreground='#00FF66'>✔ <b>Conectado via {mode_str}</b></span>")
            send_cmd("CMD:GET_CAMERAS")
            send_cmd("CMD:GET_LUTS")
        else:
            self.lbl_conn_status.set_markup(f"<span foreground='#FF5555'>✘ <b>Desconectado ({host})</b></span>")

    def update_cameras(self, cameras):
        self.updating_cameras = True
        self.camera_combo.remove_all()
        for i, c in enumerate(cameras):
            if c.strip():
                self.camera_combo.append_text(c.strip())
        if len(cameras) > 0:
            self.camera_combo.set_active(0)
        self.updating_cameras = False

    def on_camera_changed(self, combo):
        if not self.updating_cameras:
            idx = combo.get_active()
            if idx >= 0:
                send_cmd(f"CMD:SET_CAMERA:{idx}")

    def on_import_cube(self, widget):
        dialog = Gtk.FileChooserDialog(
            title="Selecione um arquivo .cube",
            parent=self,
            action=Gtk.FileChooserAction.OPEN,
        )
        dialog.add_buttons(
            Gtk.STOCK_CANCEL, Gtk.ResponseType.CANCEL,
            Gtk.STOCK_OPEN, Gtk.ResponseType.OK
        )

        filter_cube = Gtk.FileFilter()
        filter_cube.set_name("LUTs (*.cube)")
        filter_cube.add_pattern("*.cube")
        filter_cube.add_pattern("*.CUBE")
        dialog.add_filter(filter_cube)

        filter_all = Gtk.FileFilter()
        filter_all.set_name("Todos os arquivos")
        filter_all.add_pattern("*")
        dialog.add_filter(filter_all)

        response = dialog.run()
        if response == Gtk.ResponseType.OK:
            filename = dialog.get_filename()
            def worker():
                try:
                    import base64
                    with open(filename, "rb") as f:
                        content = f.read()
                    b64 = base64.b64encode(content).decode('ascii')
                    raw_name = os.path.basename(filename)
                    name = raw_name.replace(".cube", "").replace(".CUBE", "").replace(" ", "_")
                    send_cmd(f"CMD:IMPORT_CUBE:{name}:{b64}")
                    print(f"LUT '{name}' ({len(content)} bytes) enviado para o celular!")
                except Exception as e:
                    print(f"Erro ao ler arquivo .cube: {e}")
            threading.Thread(target=worker, daemon=True).start()

        dialog.destroy()

    def select_lut(self, lut_name):
        self.updating_luts = True
        model = self.lut_combo.get_model()
        if model:
            for i, row in enumerate(model):
                if row[0] == lut_name:
                    self.lut_combo.set_active(i)
                    print(f"LUT selecionado: {lut_name}")
                    break
        self.updating_luts = False

    def update_luts(self, luts):
        self.updating_luts = True
        current_lut = self.lut_combo.get_active_text()
        self.lut_combo.remove_all()
        for i, l in enumerate(luts):
            if l.strip():
                self.lut_combo.append_text(l.strip())
        if current_lut:
            for i, l in enumerate(luts):
                if l.strip() == current_lut:
                    self.lut_combo.set_active(i)
                    break
        elif len(luts) > 0:
            self.lut_combo.set_active(0)
        self.updating_luts = False

    def on_lut_changed(self, combo):
        if not getattr(self, "updating_luts", False):
            lut_name = combo.get_active_text()
            if lut_name:
                send_cmd(f"CMD:SET_LUT:{lut_name}")

    def on_delete_event(self, widget, event):
        self.hide()
        return True # Stop event propagation so window is not destroyed

settings_win = None

def show_settings(widget):
    global settings_win
    try:
        if settings_win is None:
            settings_win = SettingsWindow()
        settings_win.show_all()
        settings_win.update_wifi_ctrl_visibility()
        settings_win.present()
        send_cmd("CMD:GET_CAMERAS")
        send_cmd("CMD:GET_LUTS")
    except Exception as e:
        import traceback
        traceback.print_exc()
        print(f"Erro ao abrir janela de configurações: {e}")

def quit_app(widget):
    global preview_process
    print("Fechando WebDroid...")
    if preview_process is not None:
        try:
            preview_process.terminate()
        except:
            pass
        
    # Envia comando de encerramento diretamente ao app no celular
    try:
        send_cmd("CMD:QUIT_APP")
        time.sleep(0.15)
    except Exception as e:
        print(f"Aviso ao enviar CMD:QUIT_APP: {e}")

    # Também força encerramento via ADB (USB ou Wi-Fi)
    try:
        subprocess.run(["adb", "shell", "am", "force-stop", "com.webdroid.app"], capture_output=True, timeout=1.5)
        subprocess.run(["adb", "forward", "--remove-all"], capture_output=True, timeout=1.0)
    except:
        pass

    stop_receiver()
    Gtk.main_quit()

def build_menu():
    global item_status
    menu = Gtk.Menu()

    initial_txt = "WebDroid: Conectando via Wi-Fi..." if current_mode == "wifi" else "WebDroid: Conectando via USB..."
    item_status = Gtk.MenuItem(label=initial_txt)
    item_status.set_sensitive(False)
    menu.append(item_status)

    sep0 = Gtk.SeparatorMenuItem()
    menu.append(sep0)

    item_settings = Gtk.MenuItem(label="Abrir Configurações")
    item_settings.connect("activate", show_settings)
    menu.append(item_settings)

    item_preview = Gtk.MenuItem(label="Ligar Preview")
    item_preview.connect("activate", toggle_preview)
    menu.append(item_preview)
    
    separator = Gtk.SeparatorMenuItem()
    menu.append(separator)

    item_quit = Gtk.MenuItem(label="Sair")
    item_quit.connect("activate", quit_app)
    menu.append(item_quit)

    menu.show_all()
    return menu

def main():
    signal.signal(signal.SIGINT, signal.SIG_DFL)
    
    # Load settings and presets on start
    load_settings()
    load_custom_presets()
    
    # Start backend
    start_receiver()
    
    # Start periodic preview check (every 1 second)
    GLib.timeout_add(1000, check_background_processes)

    indicator = AppIndicator3.Indicator.new(
        "webdroid_tray",
        "camera-web",
        AppIndicator3.IndicatorCategory.APPLICATION_STATUS
    )
    indicator.set_status(AppIndicator3.IndicatorStatus.ACTIVE)
    indicator.set_menu(build_menu())

    if "--settings" in sys.argv or "-s" in sys.argv:
        GLib.idle_add(show_settings, None)

    print("WebDroid Tray App running...")
    Gtk.main()

if __name__ == "__main__":
    main()
