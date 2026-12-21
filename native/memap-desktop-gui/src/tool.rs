//! Memap Desktop's Kotlin side (refining a scan, writing training inputs, making the shared 3D
//! view), run as a separate program: `java -cp <classpath> com.signmapper.desktop.MainKt --prepare …`.
//! Lines it prints: `PROGRESS 0.4200`, `VIEW <folder>`, anything else is the log.

use std::io::{BufRead, BufReader};
use std::path::PathBuf;
use std::process::{Child, Command, Stdio};
use std::sync::mpsc::Sender;
use std::sync::{Arc, Mutex};

pub enum Msg {
    Log(String),
    Progress(f32),
    /// The steps ahead: each one's name and where it ends on the progress (0..1).
    Steps(Vec<(String, f32)>),
    View(PathBuf),
    /// The program ended; Ok when it succeeded.
    Done(Result<(), String>),
}

/// Java and the classpath: `MEMAP_JAVA` and `MEMAP_CLASSPATH` (the launcher sets them), else
/// `java` on the PATH and the jars in `lib/` beside this program.
fn java() -> (PathBuf, String) {
    let java = std::env::var_os("MEMAP_JAVA").map(PathBuf::from).unwrap_or_else(|| "java".into());
    let cp = std::env::var("MEMAP_CLASSPATH").ok().unwrap_or_else(|| {
        let dir = std::env::current_exe().ok().and_then(|e| e.parent().map(|p| p.join("lib"))).unwrap_or_default();
        let sep = if cfg!(windows) { ";" } else { ":" };
        std::fs::read_dir(&dir)
            .map(|r| r.flatten().map(|e| e.path()).filter(|p| p.extension().is_some_and(|x| x == "jar")).map(|p| p.display().to_string()).collect::<Vec<_>>().join(sep))
            .unwrap_or_default()
    });
    (java, cp)
}

/// A running Kotlin step; dropping it leaves it running, [Job::cancel] stops it.
pub struct Job {
    child: Arc<Mutex<Option<Child>>>,
}

impl Job {
    pub fn cancel(&self) {
        if let Some(c) = self.child.lock().unwrap().as_mut() {
            let _ = c.kill();
        }
    }
}

/// Runs `args` (for example `["--prepare", zip, folder]`) and reports on `tx`; `wake` repaints.
pub fn run(args: Vec<String>, tx: Sender<Msg>, wake: impl Fn() + Send + 'static) -> Job {
    let (java, cp) = java();
    let mut cmd = Command::new(java);
    // UTF-8 output whatever the system's code page (scan names have "·"; Windows Java otherwise
    // writes cp1252, which the reader can't take).
    cmd.arg("-Dstdout.encoding=UTF-8").arg("-Dstderr.encoding=UTF-8");
    cmd.arg("-cp").arg(cp).arg("com.signmapper.desktop.MainKt").args(&args).stdout(Stdio::piped()).stderr(Stdio::piped());
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // no console window
    }
    let child = Arc::new(Mutex::new(None));
    let job = Job { child: child.clone() };
    match cmd.spawn() {
        Err(e) => {
            let _ = tx.send(Msg::Done(Err(format!("Couldn't start Java: {e}"))));
            wake();
        }
        Ok(mut c) => {
            let out = c.stdout.take();
            let err = c.stderr.take();
            *child.lock().unwrap() = Some(c);
            let etx = tx.clone();
            let errs = std::thread::spawn(move || {
                let mut last = Vec::new();
                for line in err.map(|e| lines(BufReader::new(e)).collect::<Vec<_>>()).unwrap_or_default() {
                    if !line.starts_with("Picked up ") {
                        let _ = etx.send(Msg::Log(line.clone()));
                        last.push(line);
                    }
                }
                last
            });
            std::thread::spawn(move || {
                if let Some(out) = out {
                    for line in lines(BufReader::new(out)) {
                        let msg = if let Some(p) = line.strip_prefix("PROGRESS ") {
                            Msg::Progress(p.trim().parse().unwrap_or(0.0))
                        } else if let Some(v) = line.strip_prefix("STEPS ") {
                            Msg::Steps(steps(v))
                        } else if let Some(v) = line.strip_prefix("VIEW ") {
                            Msg::View(v.into())
                        } else {
                            Msg::Log(line)
                        };
                        let _ = tx.send(msg);
                        wake();
                    }
                }
                let errs = errs.join().unwrap_or_default();
                let status = child.lock().unwrap().as_mut().map(|c| c.wait());
                let ok = matches!(status, Some(Ok(s)) if s.success());
                let _ = tx.send(Msg::Done(if ok { Ok(()) } else { Err(errs.last().cloned().unwrap_or_else(|| "It stopped.".into())) }));
                wake();
            });
        }
    }
    job
}

/// Lines of `r` until it ends; bytes that aren't UTF-8 become U+FFFD instead of ending the read
/// (a reader that stopped would leave the program blocked on a full pipe, or its last lines unseen).
fn lines(mut r: impl BufRead) -> impl Iterator<Item = String> {
    std::iter::from_fn(move || {
        let mut buf = Vec::new();
        match r.read_until(b'\n', &mut buf) {
            Ok(0) | Err(_) => None,
            Ok(_) => {
                while buf.last().is_some_and(|b| *b == b'\n' || *b == b'\r') {
                    buf.pop();
                }
                Some(String::from_utf8_lossy(&buf).into_owned())
            }
        }
    })
}

#[cfg(test)]
mod tests {
    #[test]
    fn lines_survive_bytes_that_are_not_utf8() {
        let input: &[u8] = b"Scan 28 \xb7 Dec 17\r\nVIEW /x\n";
        let got: Vec<String> = super::lines(input).collect();
        assert_eq!(got, vec!["Scan 28 \u{fffd} Dec 17".to_string(), "VIEW /x".to_string()]);
    }
}

/// "SLAM=0.291;Cleaning=0.369" into names and ends.
fn steps(v: &str) -> Vec<(String, f32)> {
    v.trim().split(';').filter_map(|s| s.rsplit_once('=')).filter_map(|(n, e)| Some((n.to_string(), e.parse().ok()?))).collect()
}
