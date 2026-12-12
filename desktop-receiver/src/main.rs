use std::io::{self, BufRead};
use tokio::net::TcpStream;
use tokio::io::AsyncReadExt;
use std::process::{Command, Stdio};
use tokio::sync::mpsc;
use tokio::time::{sleep, Duration};

#[tokio::main]
async fn main() {
    let host = std::env::args().nth(1).unwrap_or_else(|| "127.0.0.1".to_string());
    println!("WebDroid Receiver (Headless) started for host: {}", host);
    let (tx, mut rx) = mpsc::unbounded_channel::<String>();

    let host_target = host.clone();
    tokio::spawn(async move {
        let video_addr = format!("{}:54321", host_target);
        let cmd_addr = format!("{}:54322", host_target);

        loop {
            let (v_res, c_res) = tokio::select! {
                res = async {
                    let v = TcpStream::connect(&video_addr).await;
                    let c = TcpStream::connect(&cmd_addr).await;
                    (v, c)
                } => res,
                msg = rx.recv() => {
                    if let Some(msg) = msg {
                        if msg == "QUIT" {
                            std::process::exit(0);
                        }
                    }
                    continue;
                }
            };

            let (mut socket, cmd_socket) = match (v_res, c_res) {
                (Ok(s1), Ok(s2)) => {
                    let _ = s1.set_nodelay(true);
                    let _ = s2.set_nodelay(true);
                    (s1, s2)
                },
                _ => {
                    sleep(Duration::from_millis(600)).await;
                    continue;
                }
            };
            
            println!("STATUS:CONNECTED:{}", host_target);
            println!("Connected to Android device ({}) on 54321 and 54322", host_target);
            let (cmd_reader, mut cmd_writer) = tokio::io::split(cmd_socket);

            // Spawns task to read replies from Android and print them to stdout for tray_app.py
            let mut reader = tokio::io::BufReader::new(cmd_reader);
            tokio::spawn(async move {
                let mut line = String::new();
                use tokio::io::AsyncBufReadExt;
                while let Ok(n) = reader.read_line(&mut line).await {
                    if n == 0 { break; }
                    println!("{}", line.trim());
                    line.clear();
                }
            });

            let has_video10 = std::path::Path::new("/dev/video3").exists();
            
            let mut main_cmd = Command::new("gst-launch-1.0");
            main_cmd.arg("-v")
                .arg("fdsrc").arg("fd=0")
                .arg("!").arg("h265parse")
                .arg("!").arg("decodebin")
                .arg("!").arg("videoconvert")
                .arg("!").arg("video/x-raw,format=I420")
                .arg("!").arg("tee").arg("name=t");
                
            if has_video10 {
                main_cmd.arg("t.").arg("!").arg("queue").arg("max-size-buffers=2").arg("leaky=downstream")
                    .arg("!").arg("v4l2sink").arg("device=/dev/video3").arg("sync=false");
            } else {
                main_cmd.arg("t.").arg("!").arg("queue").arg("max-size-buffers=2").arg("leaky=downstream")
                    .arg("!").arg("fakesink").arg("sync=false");
            }
            
            main_cmd.arg("t.").arg("!").arg("queue").arg("max-size-buffers=2").arg("leaky=downstream")
                .arg("!").arg("gdppay")
                .arg("!").arg("tcpserversink").arg("host=127.0.0.1").arg("port=54323").arg("sync-method=latest-keyframe").arg("resend-streamheader=true");
            
            main_cmd.stdin(Stdio::piped());
            main_cmd.stdout(Stdio::null());
            main_cmd.stderr(Stdio::null());
            
            let mut main_child = main_cmd.spawn().expect("Failed to start main gst-launch");
            let mut main_stdin = main_child.stdin.take().unwrap();

            let mut buf = vec![0u8; 65536];
            
            loop {
                tokio::select! {
                    res = socket.read(&mut buf) => {
                        match res {
                            Ok(n) if n > 0 => {
                                use std::io::Write;
                                if main_stdin.write_all(&buf[..n]).is_err() {
                                    println!("Main pipeline exited, restarting...");
                                    break;
                                }
                            }
                            _ => {
                                println!("STATUS:DISCONNECTED:{}", host_target);
                                println!("Video socket disconnected");
                                break;
                            }
                        }
                    }
                    msg = rx.recv() => {
                        if let Some(msg) = msg {
                            if msg.starts_with("CMD:") {
                                if !msg.starts_with("CMD:PREVIEW:") {
                                    use tokio::io::AsyncWriteExt;
                                    let _ = cmd_writer.write_all(msg.as_bytes()).await;
                                    let _ = cmd_writer.write_all(b"\n").await;
                                }
                            } else if msg == "QUIT" {
                                let _ = main_child.kill();
                                std::process::exit(0);
                            }
                        }
                    }
                }
            }

            let _ = main_child.kill();
            sleep(Duration::from_millis(1000)).await;
        }
    });

    let stdin = io::stdin();
    for line in stdin.lock().lines() {
        if let Ok(line) = line {
            let line = line.trim();
            if line.is_empty() { continue; }
            if let Err(_) = tx.send(line.to_string()) { break; }
            if line == "QUIT" { break; }
        }
    }
}
