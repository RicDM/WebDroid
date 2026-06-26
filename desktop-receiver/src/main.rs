use eframe::egui;
use std::env;
use std::process::{Command, Stdio};
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use std::thread;

struct WebDroidApp {
    tx: mpsc::UnboundedSender<String>,
    resolution: String,
    fps: String,
}

impl WebDroidApp {
    fn new(tx: mpsc::UnboundedSender<String>) -> Self {
        Self {
            tx,
            resolution: "1920x1080".to_owned(),
            fps: "30".to_owned(),
        }
    }
}

impl eframe::App for WebDroidApp {
    fn update(&mut self, ctx: &egui::Context, _frame: &mut eframe::Frame) {
        egui::CentralPanel::default().show(ctx, |ui| {
            ui.heading("WebDroid Configs");

            ui.add_space(10.0);
            ui.label("Resolution:");
            ui.horizontal(|ui| {
                if ui.button("720p").clicked() {
                    self.resolution = "1280x720".to_owned();
                    let _ = self.tx.send("CMD:SET_RES:1280:720\n".to_owned());
                }
                if ui.button("1080p").clicked() {
                    self.resolution = "1920x1080".to_owned();
                    let _ = self.tx.send("CMD:SET_RES:1920:1080\n".to_owned());
                }
                if ui.button("4K").clicked() {
                    self.resolution = "3840x2160".to_owned();
                    let _ = self.tx.send("CMD:SET_RES:3840:2160\n".to_owned());
                }
            });

            ui.add_space(10.0);
            ui.label("FPS:");
            ui.horizontal(|ui| {
                if ui.button("30 FPS").clicked() {
                    self.fps = "30".to_owned();
                    let _ = self.tx.send("CMD:SET_FPS:30\n".to_owned());
                }
                if ui.button("60 FPS").clicked() {
                    self.fps = "60".to_owned();
                    let _ = self.tx.send("CMD:SET_FPS:60\n".to_owned());
                }
            });

            ui.add_space(10.0);
            ui.label("Bitrate:");
            ui.horizontal(|ui| {
                if ui.button("Low").clicked() {
                    let _ = self.tx.send("CMD:SET_BITRATE:0\n".to_owned());
                }
                if ui.button("Medium").clicked() {
                    let _ = self.tx.send("CMD:SET_BITRATE:1\n".to_owned());
                }
                if ui.button("High").clicked() {
                    let _ = self.tx.send("CMD:SET_BITRATE:2\n".to_owned());
                }
            });

            ui.add_space(10.0);
            if ui.button("Toggle Bokeh").clicked() {
                let _ = self.tx.send("CMD:TOGGLE_BOKEH\n".to_owned());
            }
        });
    }
}

fn main() -> Result<(), eframe::Error> {
    let (tx, rx) = mpsc::unbounded_channel::<String>();

    thread::spawn(move || {
        let rt = tokio::runtime::Runtime::new().unwrap();
        rt.block_on(async {
            network_task(rx).await;
        });
    });

    let options = eframe::NativeOptions {
        viewport: egui::ViewportBuilder::default().with_inner_size([400.0, 300.0]),
        ..Default::default()
    };
    eframe::run_native(
        "WebDroid Configs",
        options,
        Box::new(|_cc| Box::new(WebDroidApp::new(tx))),
    )
}

async fn network_task(mut rx: mpsc::UnboundedReceiver<String>) {
    let port = env::var("PORT").unwrap_or_else(|_| "54321".to_string());
    let addr = format!("127.0.0.1:{}", port);
    let video_device = env::var("VIDEO_DEVICE").unwrap_or_else(|_| "/dev/video3".to_string());

    println!("WebDroid Desktop Receiver");
    println!("Injetando vídeo no dispositivo: {}", video_device);

    loop {
        let _ = Command::new("adb")
            .args(&["forward", &format!("tcp:{}", port), &format!("tcp:{}", port)])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();

        let mut socket = match TcpStream::connect(&addr).await {
            Ok(s) => s,
            Err(_) => {
                tokio::time::sleep(Duration::from_secs(2)).await;
                continue;
            }
        };

        println!("Conectado com sucesso ao Android!");

        let mut child = Command::new("gst-launch-1.0")
            .arg("-v")
            .arg("fdsrc")
            .arg("fd=0")
            .arg("!")
            .arg("h265parse")
            .arg("!")
            .arg("decodebin")
            .arg("!")
            .arg("videoconvert")
            .arg("!")
            .arg("tee")
            .arg("name=t")
            .arg("!")
            .arg("queue")
            .arg("!")
            .arg("video/x-raw,format=YUY2")
            .arg("!")
            .arg("v4l2sink")
            .arg(format!("device={}", video_device))
            .arg("sync=false")
            .arg("t.")
            .arg("!")
            .arg("queue")
            .arg("!")
            .arg("autovideosink")
            .arg("sync=false")
            .stdin(Stdio::piped())
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .spawn()
            .expect("Falha ao iniciar o GStreamer. Instale: sudo apt install gstreamer1.0-tools");

        let mut stdin = child.stdin.take().unwrap();
        let (mut socket_read, mut socket_write) = tokio::io::split(socket);
        let mut buf = [0u8; 32768];

        loop {
            tokio::select! {
                n = socket_read.read(&mut buf) => {
                    match n {
                        Ok(0) => {
                            println!("Conexão fechada pelo Android.");
                            break;
                        }
                        Ok(n) => {
                            use std::io::Write;
                            if let Err(_) = stdin.write_all(&buf[..n]) {
                                println!("Falha ao escrever no GStreamer.");
                                break;
                            }
                        }
                        Err(e) => {
                            println!("Erro ao ler socket: {}", e);
                            break;
                        }
                    }
                }
                cmd = rx.recv() => {
                    if let Some(c) = cmd {
                        if let Err(e) = socket_write.write_all(c.as_bytes()).await {
                            println!("Erro ao enviar comando: {}", e);
                            break;
                        }
                    }
                }
                _ = tokio::time::sleep(Duration::from_millis(500)) => {
                    if let Ok(Some(_)) = child.try_wait() {
                        println!("GStreamer foi fechado.");
                        break;
                    }
                }
            }
        }
        
        let _ = child.kill();
        let _ = child.wait();
        println!("Aguardando antes de reconectar...");
        tokio::time::sleep(Duration::from_secs(2)).await;
    }
}
