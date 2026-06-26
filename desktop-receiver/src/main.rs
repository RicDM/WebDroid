use std::io::{self, BufRead};
use tokio::net::TcpStream;
use tokio::io::AsyncWriteExt;
use std::process::{Command, Child};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::Arc;
use tokio::sync::mpsc;
use tokio::time::{sleep, Duration};

#[tokio::main]
async fn main() {
    println!("WebDroid Receiver (Headless) started");
    let (tx, mut rx) = mpsc::unbounded_channel::<String>();
    
    // Spawn network task
    tokio::spawn(async move {
        let addr = "127.0.0.1:54322";
        let mut gstreamer_child: Option<Child> = None;
        let mut preview_enabled = false;
        
        loop {
            let socket = match TcpStream::connect(&addr).await {
                Ok(s) => s,
                Err(_) => {
                    sleep(Duration::from_millis(500)).await;
                    continue;
                }
            };
            
            println!("Connected to Android device on 54321");
            let (mut reader, mut writer) = tokio::io::split(socket);
            
            // Start pipeline on connect
            let mut cmd = Command::new("gst-launch-1.0");
            cmd.arg("-v")
               .arg("tcpclientsrc")
               .arg("host=127.0.0.1")
               .arg("port=54321")
               .arg("!")
               .arg("h265parse")
               .arg("!")
               .arg("avdec_h265")
               .arg("!")
               .arg("videoconvert")
               .arg("!")
               .arg("video/x-raw,format=I420")
               .arg("!");
               
            let has_video10 = std::path::Path::new("/dev/video3").exists();
            let sink_dev = if has_video10 { "v4l2sink" } else { "fakesink" };
            
            if preview_enabled {
                cmd.arg("tee").arg("name=t")
                   .arg("t.").arg("!").arg("queue").arg("max-size-buffers=1").arg("leaky=downstream").arg("!").arg(sink_dev);
                if has_video10 { cmd.arg("device=/dev/video3").arg("sync=false"); }
                cmd.arg("t.").arg("!").arg("queue").arg("max-size-buffers=1").arg("leaky=downstream").arg("!").arg("autovideosink").arg("sync=false");
            } else {
                cmd.arg(sink_dev);
                if has_video10 { cmd.arg("device=/dev/video3").arg("sync=false"); }
            }
            
            gstreamer_child = cmd.spawn().ok();

            use tokio::io::AsyncBufReadExt;
            let mut reader_lines = tokio::io::BufReader::new(reader).lines();
            loop {
                tokio::select! {
                    Ok(Some(line)) = reader_lines.next_line() => {
                        println!("{}", line);
                        use std::io::Write;
                        let _ = std::io::stdout().flush();
                    }
                    msg = rx.recv() => {
                        if let Some(msg) = msg {
                            if msg.starts_with("CMD:PREVIEW:ON") {
                                preview_enabled = true;
                                if let Some(mut child) = gstreamer_child.take() {
                                    let _ = child.kill();
                                }
                                break; 
                            } else if msg.starts_with("CMD:PREVIEW:OFF") {
                                preview_enabled = false;
                                if let Some(mut child) = gstreamer_child.take() {
                                    let _ = child.kill();
                                }
                                break;
                            } else if msg.starts_with("CMD:") {
                                // Forward to android
                                let _ = writer.write_all(msg.as_bytes()).await;
                                let _ = writer.write_all(b"\n").await;
                            } else if msg == "QUIT" {
                                if let Some(mut child) = gstreamer_child.take() {
                                    let _ = child.kill();
                                }
                                std::process::exit(0);
                            }
                        }
                    }
                    _ = sleep(Duration::from_millis(100)) => {
                        if let Some(ref mut child) = gstreamer_child {
                            if let Ok(Some(_)) = child.try_wait() {
                                println!("GStreamer exited, reconnecting...");
                                break;
                            }
                        }
                    }
                }
            }
            
            if let Some(mut child) = gstreamer_child.take() {
                let _ = child.kill();
            }
            sleep(Duration::from_millis(1000)).await;
        }
    });

    let stdin = io::stdin();
    for line in stdin.lock().lines() {
        if let Ok(line) = line {
            let line = line.trim();
            if line.is_empty() {
                continue;
            }
            if let Err(_) = tx.send(line.to_string()) {
                break;
            }
            if line == "QUIT" {
                break;
            }
        }
    }
}
