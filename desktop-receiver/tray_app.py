import os
import signal
import subprocess
import sys
import threading
import time

import gi
gi.require_version('Gtk', '3.0')
gi.require_version('AppIndicator3', '0.1')
from gi.repository import Gtk, AppIndicator3, GLib

RECEIVER_BIN = os.path.join(os.path.dirname(__file__), "target", "release", "desktop-receiver")
current_process = None

def start_receiver():
    global current_process
    if current_process is None or current_process.poll() is not None:
        try:
            log_path = os.path.join(os.path.dirname(__file__), "receiver.log")
            log_file = open(log_path, "a")
            log_file.write("\n--- Starting WebDroid Receiver ---\n")
            log_file.flush()
            # Run the rust receiver in the background
            current_process = subprocess.Popen(
                [RECEIVER_BIN],
                stdout=log_file,
                stderr=log_file,
                start_new_session=True
            )
            print("WebDroid Receiver started.")
        except Exception as e:
            print(f"Failed to start receiver: {e}")

def stop_receiver():
    global current_process
    if current_process is not None and current_process.poll() is None:
        current_process.terminate()
        try:
            current_process.wait(timeout=3)
        except subprocess.TimeoutExpired:
            current_process.kill()
        current_process = None
        print("WebDroid Receiver stopped.")

def build_menu():
    menu = Gtk.Menu()

    item_restart = Gtk.MenuItem(label='Reiniciar Câmera')
    item_restart.connect('activate', restart_action)
    menu.append(item_restart)

    item_stop = Gtk.MenuItem(label='Parar')
    item_stop.connect('activate', stop_action)
    menu.append(item_stop)
    
    separator = Gtk.SeparatorMenuItem()
    menu.append(separator)

    item_quit = Gtk.MenuItem(label='Sair')
    item_quit.connect('activate', quit_action)
    menu.append(item_quit)

    menu.show_all()
    return menu

def restart_action(source):
    stop_receiver()
    start_receiver()

def stop_action(source):
    stop_receiver()

def quit_action(source):
    stop_receiver()
    Gtk.main_quit()

def main():
    # Inicia o processo Rust
    start_receiver()

    # Cria o indicador
    indicator = AppIndicator3.Indicator.new(
        "webdroid_tray",
        "camera-web", # Usa o icone padrao do sistema para webcams
        AppIndicator3.IndicatorCategory.APPLICATION_STATUS
    )
    
    indicator.set_status(AppIndicator3.IndicatorStatus.ACTIVE)
    indicator.set_menu(build_menu())

    # Graceful exit handlers
    signal.signal(signal.SIGINT, signal.SIG_DFL)
    
    Gtk.main()

if __name__ == "__main__":
    main()
