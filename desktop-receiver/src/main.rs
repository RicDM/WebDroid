use std::io::{self, BufRead};
use tokio::net::TcpStream;
use tokio::io::AsyncReadExt;
use std::process::{Command, Child, Stdio};
use tokio::sync::mpsc;
use tokio::time::{sleep, Duration};

#[tokio::main]
async fn main() {
    println!("WebDroid Receiver (Headless) started");
    let (tx, mut rx) = mpsc::unbounded_channel::<String>();

    tokio::spawn(async move {
        let addr = "127.0.0.1:54322";

        loop {
            let mut socket = match TcpStream::connect("127.0.0.1:54321").await {
                Ok(s) => s,
                Err(_) => {
                    sleep(Duration::from_millis(500)).await;
                    continue;
                }
            };

            let cmd_socket = match TcpStream::connect(&addr).await {
                Ok(s) => s,
                Err(_) => {
                    sleep(Duration::from_millis(500)).await;
                    continue;
                }
            };
            
            println!("Connected to Android device on 54321 and 54322");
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
