import os
import signal
import subprocess
import sys
import threading
import time

import gi
gi.require_version("Gtk", "3.0")
gi.require_version("AppIndicator3", "0.1")
from gi.repository import Gtk, AppIndicator3, GLib

RECEIVER_BIN = os.path.expanduser("~/.local/bin/webdroid-backend")
current_process = None
preview_process = None
preview_enabled = False

def check_adb_and_launch_app():
    try:
        result = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=2)
        if "device\n" in result.stdout or "device\r\n" in result.stdout:
            print("Dispositivo USB detectado via ADB. Configurando ponte e iniciando WebDroid...")
            subprocess.run(["adb", "shell", "input", "keyevent", "KEYCODE_WAKEUP"], capture_output=True, timeout=2)
            subprocess.run(["adb", "shell", "wm", "dismiss-keyguard"], capture_output=True, timeout=2)
            subprocess.run(["adb", "forward", "tcp:54321", "tcp:54321"], capture_output=True, timeout=2)
            subprocess.run(["adb", "forward", "tcp:54322", "tcp:54322"], capture_output=True, timeout=2)
            subprocess.run(["adb", "shell", "am", "start", "-n", "com.webdroid.app/.MainActivity"], capture_output=True, timeout=2)
    except Exception as e:
        print(f"Aviso: Automação ADB falhou ou dispositivo não conectado: {e}")

def start_receiver():
    threading.Thread(target=check_adb_and_launch_app, daemon=True).start()
    
    global current_process
    if current_process is None or current_process.poll() is not None:
        try:
            current_process = subprocess.Popen(
                [RECEIVER_BIN],
                stdin=subprocess.PIPE,
                stdout=subprocess.PIPE,
                stderr=subprocess.DEVNULL,
                text=True,
                bufsize=1
            )
            print("WebDroid Backend started.")
            
            def stdout_reader():
                while current_process and current_process.poll() is None:
                    line = current_process.stdout.readline()
                    if not line: break
                    line = line.strip()
                    if line.startswith("REPLY:CAMERAS:"):
                        cams = line.split(":", 2)[2].split(";")
                        if settings_win is not None:
                            GLib.idle_add(settings_win.update_cameras, cams)
                    elif line.startswith("REPLY:LUTS:"):
                        luts = line.split(":", 2)[2].split(";")
                        if settings_win is not None:
                            GLib.idle_add(settings_win.update_luts, luts)
            
            threading.Thread(target=stdout_reader, daemon=True).start()
            
        except Exception as e:
            print(f"Failed to start receiver: {e}")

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
    if current_process is not None and current_process.poll() is None:
        try:
            current_process.stdin.write(f"{cmd}\n")
            current_process.stdin.flush()
            print(f"Sent: {cmd}")
        except Exception as e:
            print(f"Error sending command: {e}")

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

def check_preview_status():
    global preview_enabled, preview_process
    # If preview is supposed to be ON but the process died (e.g., TCP stream restarted due to resolution change)
    if preview_enabled:
        if preview_process is not None and preview_process.poll() is not None:
            print("Preview process died unexpectedly (stream reset?), restarting...")
            cmd = ["gst-launch-1.0", "-v", "tcpclientsrc", "host=127.0.0.1", "port=54323", "!", "gdpdepay", "!", "autovideosink", "sync=false"]
            preview_process = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return True # return True so GLib keeps calling this timeout

class SettingsWindow(Gtk.Window):
    def __init__(self):
        super().__init__(title="WebDroid Configs")
        self.set_default_size(320, 500)
        self.set_position(Gtk.WindowPosition.CENTER)
        
        self.connect("delete-event", self.on_delete_event)

        scroll = Gtk.ScrolledWindow()
        scroll.set_policy(Gtk.PolicyType.NEVER, Gtk.PolicyType.AUTOMATIC)
        self.add(scroll)

        vbox = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10)
        vbox.set_border_width(10)
        scroll.add(vbox)

        # Camera
        vbox.pack_start(Gtk.Label(label="Câmera:"), False, False, 0)
        self.camera_combo = Gtk.ComboBoxText()
        self.camera_combo.connect("changed", self.on_camera_changed)
        vbox.pack_start(self.camera_combo, False, False, 0)
        self.updating_cameras = False

        # Zoom
        vbox.pack_start(Gtk.Label(label="Zoom:"), False, False, 0)
        hbox_zoom = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        adj_zoom = Gtk.Adjustment(value=1.0, lower=1.0, upper=5.0, step_increment=0.1, page_increment=0.5, page_size=0)
        self.scale_zoom = Gtk.Scale(orientation=Gtk.Orientation.HORIZONTAL, adjustment=adj_zoom)
        self.scale_zoom.set_digits(1)
        self.scale_zoom.set_value_pos(Gtk.PositionType.RIGHT)
        self.scale_zoom.connect("value-changed", lambda w: send_cmd(f"CMD:SET_ZOOM:{w.get_value()}"))
        hbox_zoom.pack_start(self.scale_zoom, True, True, 0)
        vbox.pack_start(hbox_zoom, False, False, 0)

        # Resolution
        vbox.pack_start(Gtk.Label(label="Resolução:"), False, False, 0)
        hbox_res = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        
        btn_480 = Gtk.Button(label="480p")
        btn_480.connect("clicked", lambda x: send_cmd("CMD:SET_RES:640:480"))
        hbox_res.pack_start(btn_480, True, True, 0)

        btn_720 = Gtk.Button(label="720p")
        btn_720.connect("clicked", lambda x: send_cmd("CMD:SET_RES:1280:720"))
        hbox_res.pack_start(btn_720, True, True, 0)

        btn_1080 = Gtk.Button(label="1080p")
        btn_1080.connect("clicked", lambda x: send_cmd("CMD:SET_RES:1920:1080"))
        hbox_res.pack_start(btn_1080, True, True, 0)

        btn_4k = Gtk.Button(label="4K")
        btn_4k.connect("clicked", lambda x: send_cmd("CMD:SET_RES:3840:2160"))
        hbox_res.pack_start(btn_4k, True, True, 0)

        vbox.pack_start(hbox_res, False, False, 0)
        
        # FPS
        vbox.pack_start(Gtk.Label(label="FPS:"), False, False, 0)
        hbox_fps = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)

        btn_30 = Gtk.Button(label="30 FPS")
        btn_30.connect("clicked", lambda x: send_cmd("CMD:SET_FPS:30"))
        hbox_fps.pack_start(btn_30, True, True, 0)

        btn_60 = Gtk.Button(label="60 FPS")
        btn_60.connect("clicked", lambda x: send_cmd("CMD:SET_FPS:60"))
        hbox_fps.pack_start(btn_60, True, True, 0)

        vbox.pack_start(hbox_fps, False, False, 0)

        # Bitrate
        vbox.pack_start(Gtk.Label(label="Bitrate:"), False, False, 0)
        hbox_bit = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)

        btn_low = Gtk.Button(label="Low")
        btn_low.connect("clicked", lambda x: send_cmd("CMD:SET_BITRATE:0"))
        hbox_bit.pack_start(btn_low, True, True, 0)

        btn_med = Gtk.Button(label="Med")
        btn_med.connect("clicked", lambda x: send_cmd("CMD:SET_BITRATE:1"))
        hbox_bit.pack_start(btn_med, True, True, 0)

        btn_high = Gtk.Button(label="High")
        btn_high.connect("clicked", lambda x: send_cmd("CMD:SET_BITRATE:2"))
        hbox_bit.pack_start(btn_high, True, True, 0)

        vbox.pack_start(hbox_bit, False, False, 0)

        # Bokeh
        vbox.pack_start(Gtk.Label(label="Efeitos:"), False, False, 0)
        btn_bokeh = Gtk.Button(label="Ligar/Desligar Bokeh")
        btn_bokeh.connect("clicked", lambda x: send_cmd("CMD:TOGGLE_BOKEH"))
        vbox.pack_start(btn_bokeh, False, False, 0)

        # Presets Profissionais
        vbox.pack_start(Gtk.Label(label="Presets de Processamento:"), False, False, 0)
        hbox_presets = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
        
        btn_prof = Gtk.Button(label="Professional")
        btn_prof.connect("clicked", lambda x: self.apply_preset("professional"))
        hbox_presets.pack_start(btn_prof, True, True, 0)

        btn_cine = Gtk.Button(label="Cinematic")
        btn_cine.connect("clicked", lambda x: self.apply_preset("cinematic"))
        hbox_presets.pack_start(btn_cine, True, True, 0)

        vbox.pack_start(hbox_presets, False, False, 0)
        
        # Controles Manuais
        vbox.pack_start(Gtk.Label(label="Controles Manuais:"), False, False, 0)

        def create_slider(name, min_val, max_val, default_val, step, digits, cmd_prefix):
            hbox = Gtk.Box(orientation=Gtk.Orientation.HORIZONTAL, spacing=5)
            lbl = Gtk.Label(label=name)
            lbl.set_size_request(80, -1)
            hbox.pack_start(lbl, False, False, 0)
            
            adj = Gtk.Adjustment(value=default_val, lower=min_val, upper=max_val, step_increment=step, page_increment=step*10, page_size=0)
            scale = Gtk.Scale(orientation=Gtk.Orientation.HORIZONTAL, adjustment=adj)
            scale.set_digits(digits)
            scale.set_value_pos(Gtk.PositionType.RIGHT)
            scale.connect("value-changed", lambda w: send_cmd(f"{cmd_prefix}:{w.get_value()}"))
            hbox.pack_start(scale, True, True, 0)
            return hbox

        vbox.pack_start(create_slider("Temp", 2500, 8500, 5000, 50, 0, "CMD:SET_TEMP"), False, False, 0)
        vbox.pack_start(create_slider("Tint", -100, 100, 0, 1, 0, "CMD:SET_TINT"), False, False, 0)
        vbox.pack_start(create_slider("Exp", -2.0, 2.0, 0, 0.1, 1, "CMD:SET_EXPOSURE"), False, False, 0)
        vbox.pack_start(create_slider("High", -100, 100, 0, 1, 0, "CMD:SET_HIGHLIGHTS"), False, False, 0)
        vbox.pack_start(create_slider("Shad", -100, 100, 0, 1, 0, "CMD:SET_SHADOWS"), False, False, 0)
        vbox.pack_start(create_slider("Sharp", -100, 100, 0, 1, 0, "CMD:SET_SHARPNESS"), False, False, 0)
        vbox.pack_start(create_slider("Sat", -100, 100, 0, 1, 0, "CMD:SET_SATURATION"), False, False, 0)


        # LUT / Filtros
        vbox.pack_start(Gtk.Label(label="Filtro de Cor (LUT):"), False, False, 0)
        self.lut_combo = Gtk.ComboBoxText()
        self.lut_combo.append_text("Nenhum")
        self.lut_combo.set_active(0)
        self.lut_combo.connect("changed", self.on_lut_changed)
        vbox.pack_start(self.lut_combo, False, False, 0)
        self.updating_luts = False
        
        btn_import = Gtk.Button(label="Importar arquivo .cube do PC")
        btn_import.connect("clicked", self.on_import_cube)
        vbox.pack_start(btn_import, False, False, 0)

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
        filter_cube.set_name("LUTs (.cube)")
        filter_cube.add_pattern("*.cube")
        dialog.add_filter(filter_cube)

        response = dialog.run()
        if response == Gtk.ResponseType.OK:
            filename = dialog.get_filename()
            def worker():
                try:
                    import base64
                    with open(filename, "rb") as f:
                        content = f.read()
                    b64 = base64.b64encode(content).decode('ascii')
                    name = os.path.basename(filename).replace(".cube", "").replace(" ", "_")
                    send_cmd(f"CMD:IMPORT_CUBE:{name}:{b64}")
                    print(f"Enviado {name} para o celular...")
                except Exception as e:
                    print(f"Erro ao ler .cube: {e}")
            threading.Thread(target=worker, daemon=True).start()

        dialog.destroy()

    def update_luts(self, luts):
        self.updating_luts = True
        
        # Save current selection to restore if possible
        current_lut = self.lut_combo.get_active_text()
        
        self.lut_combo.remove_all()
        for i, l in enumerate(luts):
            if l.strip():
                self.lut_combo.append_text(l.strip())
        
        # Try to restore selection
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

    def apply_preset(self, preset):
        if preset == "professional":
            send_cmd("CMD:SET_TEMP:5000")
            send_cmd("CMD:SET_TINT:2")
            send_cmd("CMD:SET_EXPOSURE:-0.3")
            send_cmd("CMD:SET_HIGHLIGHTS:-20")
            send_cmd("CMD:SET_SHADOWS:10")
            send_cmd("CMD:SET_SHARPNESS:-15")
            send_cmd("CMD:SET_SATURATION:-5")
        elif preset == "cinematic":
            send_cmd("CMD:SET_TEMP:5200")
            send_cmd("CMD:SET_TINT:4")
            send_cmd("CMD:SET_EXPOSURE:-0.4")
            send_cmd("CMD:SET_HIGHLIGHTS:-25")
            send_cmd("CMD:SET_SHADOWS:12")
            send_cmd("CMD:SET_SHARPNESS:-20")
            send_cmd("CMD:SET_SATURATION:-8")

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

    def on_delete_event(self, widget, event):
        self.hide()
        return True # Stop event propagation so window is not destroyed

settings_win = None

def show_settings(widget):
    global settings_win
    if settings_win is None:
        settings_win = SettingsWindow()
    settings_win.show_all()
    settings_win.present()
    send_cmd("CMD:GET_CAMERAS")
    send_cmd("CMD:GET_LUTS")

def quit_app(widget):
    global preview_process
    if preview_process is not None:
        preview_process.terminate()
    stop_receiver()
    
    try:
        result = subprocess.run(["adb", "devices"], capture_output=True, text=True, timeout=1)
        if "device\n" in result.stdout or "device\r\n" in result.stdout:
            print("Fechando WebDroid no celular...")
            subprocess.run(["adb", "shell", "am", "force-stop", "com.webdroid.app"], capture_output=True, timeout=2)
            subprocess.run(["adb", "forward", "--remove-all"], capture_output=True, timeout=2)
    except:
        pass
        
    Gtk.main_quit()

def build_menu():
    menu = Gtk.Menu()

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
    
    # Start backend
    start_receiver()

    # Start periodic preview check (every 1 second)
    GLib.timeout_add(1000, check_preview_status)

    indicator = AppIndicator3.Indicator.new(
        "webdroid_tray",
        "camera-web",
        AppIndicator3.IndicatorCategory.APPLICATION_STATUS
    )
    indicator.set_status(AppIndicator3.IndicatorStatus.ACTIVE)
    indicator.set_menu(build_menu())

    print("WebDroid Tray App running...")
    Gtk.main()

if __name__ == "__main__":
    main()
