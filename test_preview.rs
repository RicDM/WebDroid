use std::process::Command;
fn main() {
    let mut cmd = Command::new("gst-launch-1.0");
    cmd.arg("-v").arg("v4l2src").arg("device=/dev/video3").arg("!").arg("videoconvert").arg("!").arg("autovideosink");
    let status = cmd.status().unwrap();
    println!("Status: {:?}", status);
}
