use tokio::net::TcpStream;
use tokio::io::AsyncReadExt;
use std::process::{Command, Stdio};
use std::env;
use std::time::Duration;

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let port = env::var("PORT").unwrap_or_else(|_| "54321".to_string());
    let addr = format!("127.0.0.1:{}", port);

    println!("WebDroid Desktop Receiver");
    println!("Aguardando dispositivo Android conectar...");
    
    let video_device = env::var("VIDEO_DEVICE").unwrap_or_else(|_| "/dev/video3".to_string());
    println!("Injetando vídeo no dispositivo: {}", video_device);

    loop {
        // Tenta fazer o forward do adb toda vez (falha silenciosamente se o adb ou celular não estiverem disponíveis)
        let _ = Command::new("adb")
            .args(&["forward", &format!("tcp:{}", port), &format!("tcp:{}", port)])
            .stdout(Stdio::null())
            .stderr(Stdio::null())
            .status();

        println!("Tentando conectar ao Android em {}...", addr);
        
        let mut socket = match TcpStream::connect(&addr).await {
            Ok(s) => {
                s
            },
            Err(e) => {
                println!("Aguardando o app Android... ({})", e);
                tokio::time::sleep(Duration::from_secs(2)).await;
                continue;
            }
        };
        
        println!("Conectado com sucesso ao Android!");
        let mut notified = false;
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
            .arg("video/x-raw,format=YUY2")
            .arg("!")
            .arg("v4l2sink")
            .arg(format!("device={}", video_device))
            .arg("sync=false")
            .stdin(Stdio::piped())
            .stdout(Stdio::inherit())
            .stderr(Stdio::inherit())
            .spawn()
            .expect("Falha ao iniciar o GStreamer. Verifique dependências.");

        let mut stdin = child.stdin.take().expect("Falha ao abrir stdin do GStreamer");

        let mut buf = vec![0; 65536];
        loop {
            match socket.read(&mut buf).await {
                Ok(0) => {
                    println!("Conexão encerrada pelo Android.");
                    break;
                }
                Ok(n) => {
                    if !notified {
                        notified = true;
                        println!("Fluxo de vídeo recebido, notificando!");
                        let _ = Command::new("notify-send")
                            .arg("-a")
                            .arg("WebDroid")
                            .arg("-i")
                            .arg("camera-web")
                            .arg("WebDroid: Celular Conectado com Sucesso!")
                            .status();
                    }
                    use std::io::Write;
                    if let Err(e) = stdin.write_all(&buf[..n]) {
                        println!("Erro ao escrever no GStreamer: {}", e);
                        break;
                    }
                }
                Err(e) => {
                    println!("Erro na leitura do socket: {}", e);
                    break;
                }
            }
        }

        let _ = child.kill();
        let _ = child.wait();
        tokio::time::sleep(Duration::from_secs(1)).await;
    }
}
