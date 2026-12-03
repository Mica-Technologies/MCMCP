//! A pipeline's local process: started without a shell, its output kept in a log, and ended —
//! with everything it started — on a cancel, a timeout or the orchestrator going away.
//!
//! The "everything it started" is the point (#243). A helper script an agent launched kept driving
//! the shared player after the agent's turn with it ended, and the agent could not stop it. On
//! Windows each process goes into a Job Object set to kill on close: terminating the job ends the
//! whole tree, grandchildren whose parents already exited included, and if the orchestrator itself
//! dies the system closes the handle and ends them too. On Unix the process leads its own group and
//! the group is killed.

use anyhow::{Context, Result};
use std::collections::BTreeMap;
use std::path::Path;
use std::process::Stdio;
use std::time::Duration;
use tokio::io::{AsyncBufReadExt, AsyncWriteExt, BufReader};
use tokio::sync::watch;

/// The most output kept in memory for gates; the log file keeps all of it.
const KEPT_OUTPUT: usize = 4 << 20;

#[derive(Debug)]
pub struct Outcome {
    /// None when it was killed.
    pub exit: Option<i32>,
    /// stdout and stderr together, in the order the lines arrived; the tail if it was very long.
    pub output: String,
    pub timed_out: bool,
    pub cancelled: bool,
}

/// Runs one process to its end. `cancel` turning true ends it and everything it started.
pub async fn run(
    argv: &[String],
    cwd: &Path,
    env: &BTreeMap<String, String>,
    log: &Path,
    timeout: Duration,
    mut cancel: watch::Receiver<bool>,
) -> Result<Outcome> {
    let (program, arguments) = argv.split_first().context("no program to run")?;
    // A relative program path means the step's folder. Left as it is, it would be found from the
    // orchestrator's own working folder, wherever it was started.
    let named = program;
    let program = if (program.contains('/') || program.contains('\\')) && Path::new(program).is_relative() {
        cwd.join(program).into_os_string()
    } else {
        std::ffi::OsString::from(program)
    };
    let mut command = tokio::process::Command::new(&program);
    command
        .args(arguments)
        .current_dir(cwd)
        .stdin(Stdio::null())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped())
        // Python buffers a pipe's output in blocks; a gate reading it line by line, and a person
        // tailing the log, want it as it is written.
        .env("PYTHONUNBUFFERED", "1")
        .env("PYTHONIOENCODING", "utf-8")
        .envs(env)
        .kill_on_drop(true);
    #[cfg(windows)]
    {
        const CREATE_NO_WINDOW: u32 = 0x0800_0000;
        command.creation_flags(CREATE_NO_WINDOW);
    }
    #[cfg(unix)]
    {
        command.process_group(0);
    }
    if let Some(parent) = log.parent() {
        std::fs::create_dir_all(parent).with_context(|| format!("creating {}", parent.display()))?;
    }
    let mut file = tokio::fs::File::create(log)
        .await
        .with_context(|| format!("creating the log {}", log.display()))?;
    file.write_all(format!("$ {}\n# in {}\n", argv.join(" "), cwd.display()).as_bytes())
        .await?;

    let mut child = command.spawn().with_context(|| {
        format!(
            "could not start '{named}' in {}. Is it installed and on PATH?",
            cwd.display()
        )
    })?;
    let tree = Tree::adopt(&child);

    let stdout = child.stdout.take().context("no stdout")?;
    let stderr = child.stderr.take().context("no stderr")?;
    let (lines_tx, mut lines_rx) = tokio::sync::mpsc::channel::<String>(1024);
    for stream in [
        Box::new(stdout) as Box<dyn tokio::io::AsyncRead + Unpin + Send>,
        Box::new(stderr),
    ] {
        let lines_tx = lines_tx.clone();
        tokio::spawn(async move {
            let mut reader = BufReader::new(stream);
            let mut buffer = Vec::new();
            loop {
                buffer.clear();
                match reader.read_until(b'\n', &mut buffer).await {
                    Ok(0) | Err(_) => break,
                    Ok(_) => {
                        let line = String::from_utf8_lossy(&buffer).into_owned();
                        if lines_tx.send(line).await.is_err() {
                            break;
                        }
                    }
                }
            }
        });
    }
    drop(lines_tx);

    let mut output = String::new();
    let deadline = tokio::time::Instant::now() + timeout;
    let mut timed_out = false;
    let mut cancelled = false;
    let mut exit: Option<i32> = None;
    let mut exited = false;
    let mut streams_open = true;
    while !exited || streams_open {
        tokio::select! {
            line = lines_rx.recv(), if streams_open => match line {
                Some(line) => {
                    let _ = file.write_all(line.as_bytes()).await;
                    output.push_str(&line);
                    if output.len() > KEPT_OUTPUT {
                        let cut = output.len() - KEPT_OUTPUT / 2;
                        let boundary = (cut..output.len()).find(|&i| output.is_char_boundary(i)).unwrap_or(output.len());
                        output.drain(..boundary);
                    }
                }
                None => streams_open = false,
            },
            status = child.wait(), if !exited => {
                exited = true;
                exit = status.ok().and_then(|status| status.code());
                // Whatever it left running dies with it: the step is over.
                tree.kill();
            }
            _ = tokio::time::sleep_until(deadline), if !exited => {
                timed_out = true;
                tree.kill();
                let _ = child.kill().await;
            }
            changed = cancel.changed(), if !exited => {
                if changed.is_err() || *cancel.borrow() {
                    cancelled = true;
                    tree.kill();
                    let _ = child.kill().await;
                }
            }
        }
        if exited && !streams_open {
            break;
        }
        // A grandchild can hold the pipes open after the tree is killed only for a moment; past
        // that, stop reading rather than hang the step.
        if exited && streams_open && (timed_out || cancelled) {
            let _ = tokio::time::timeout(Duration::from_secs(2), async {
                while let Some(line) = lines_rx.recv().await {
                    output.push_str(&line);
                }
            })
            .await;
            break;
        }
    }
    if timed_out || cancelled {
        exit = None;
    }
    let _ = file
        .write_all(
            format!(
                "# {}\n",
                match (timed_out, cancelled, exit) {
                    (true, _, _) => "timed out; killed with everything it started".to_string(),
                    (_, true, _) => "cancelled; killed with everything it started".to_string(),
                    (_, _, Some(code)) => format!("exit {code}"),
                    _ => "ended without an exit code".to_string(),
                }
            )
            .as_bytes(),
        )
        .await;
    let _ = file.flush().await;
    Ok(Outcome {
        exit,
        output,
        timed_out,
        cancelled,
    })
}

/// The process and everything it starts.
struct Tree {
    #[cfg(windows)]
    job: Option<windows::Job>,
    #[cfg(unix)]
    group: Option<i32>,
}

impl Tree {
    fn adopt(child: &tokio::process::Child) -> Self {
        #[cfg(windows)]
        {
            let job = child.raw_handle().and_then(windows::Job::containing);
            Tree { job }
        }
        #[cfg(unix)]
        {
            Tree {
                group: child.id().map(|pid| pid as i32),
            }
        }
        #[cfg(not(any(windows, unix)))]
        {
            let _ = child;
            Tree {}
        }
    }

    fn kill(&self) {
        #[cfg(windows)]
        if let Some(job) = &self.job {
            job.terminate();
        }
        #[cfg(unix)]
        if let Some(group) = self.group {
            // SAFETY: kill(2) with a negative pid signals the process group this child leads; it
            // touches no memory of ours.
            unsafe {
                libc::kill(-group, libc::SIGKILL);
            }
        }
    }
}

#[cfg(windows)]
mod windows {
    use std::ffi::c_void;
    use windows_sys::Win32::Foundation::{CloseHandle, HANDLE};
    use windows_sys::Win32::System::JobObjects::{
        AssignProcessToJobObject, CreateJobObjectW, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
        JOBOBJECT_EXTENDED_LIMIT_INFORMATION, JobObjectExtendedLimitInformation, SetInformationJobObject,
        TerminateJobObject,
    };

    /// A Job Object that ends its processes when closed. In Java terms, a handle with a finaliser
    /// that actually runs: `Drop` closes it, and closing it kills what is left inside.
    pub struct Job(HANDLE);

    // SAFETY: a job handle is a kernel object reference, usable from any thread.
    unsafe impl Send for Job {}
    unsafe impl Sync for Job {}

    impl Job {
        /// A new job holding the process. None if the system refused, in which case only the
        /// process itself can be killed.
        pub fn containing(process: *mut c_void) -> Option<Job> {
            // SAFETY: plain Win32 calls on handles we own; the information struct is zeroed and
            // sized as the call expects.
            unsafe {
                let job = CreateJobObjectW(std::ptr::null(), std::ptr::null());
                if job.is_null() {
                    return None;
                }
                let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = std::mem::zeroed();
                info.BasicLimitInformation.LimitFlags = JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE;
                let set = SetInformationJobObject(
                    job,
                    JobObjectExtendedLimitInformation,
                    &info as *const _ as *const c_void,
                    std::mem::size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
                );
                if set == 0 || AssignProcessToJobObject(job, process as HANDLE) == 0 {
                    CloseHandle(job);
                    return None;
                }
                Some(Job(job))
            }
        }

        pub fn terminate(&self) {
            // SAFETY: our own job handle, still open.
            unsafe {
                TerminateJobObject(self.0, 1);
            }
        }
    }

    impl Drop for Job {
        fn drop(&mut self) {
            // SAFETY: closed once, here. Closing ends whatever is still in the job.
            unsafe {
                CloseHandle(self.0);
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn scratch(name: &str) -> std::path::PathBuf {
        let directory =
            std::env::temp_dir().join(format!("mcmcp-process-test-{}-{name}", std::process::id()));
        let _ = std::fs::remove_dir_all(&directory);
        std::fs::create_dir_all(&directory).unwrap();
        directory
    }

    fn shell(script: &str) -> Vec<String> {
        if cfg!(windows) {
            vec!["cmd".into(), "/C".into(), script.into()]
        } else {
            vec!["sh".into(), "-c".into(), script.into()]
        }
    }

    #[tokio::test]
    async fn output_and_exit_code_come_back_and_go_to_the_log() {
        let directory = scratch("output");
        let log = directory.join("step.log");
        let (_cancel_tx, cancel) = watch::channel(false);
        let outcome = run(
            &shell("echo hello pipeline && exit 3"),
            &directory,
            &BTreeMap::new(),
            &log,
            Duration::from_secs(30),
            cancel,
        )
        .await
        .unwrap();
        assert_eq!(outcome.exit, Some(3));
        assert!(outcome.output.contains("hello pipeline"), "{}", outcome.output);
        let logged = std::fs::read_to_string(&log).unwrap();
        assert!(
            logged.contains("hello pipeline") && logged.contains("# exit 3"),
            "{logged}"
        );
    }

    #[tokio::test]
    async fn a_timeout_kills_it_and_says_so() {
        let directory = scratch("timeout");
        let (_cancel_tx, cancel) = watch::channel(false);
        let slow = if cfg!(windows) {
            "ping -n 30 127.0.0.1 > NUL"
        } else {
            "sleep 30"
        };
        let started = std::time::Instant::now();
        let outcome = run(
            &shell(slow),
            &directory,
            &BTreeMap::new(),
            &directory.join("t.log"),
            Duration::from_millis(800),
            cancel,
        )
        .await
        .unwrap();
        assert!(outcome.timed_out && outcome.exit.is_none());
        assert!(started.elapsed() < Duration::from_secs(10));
    }

    #[tokio::test]
    async fn a_cancel_ends_the_process_and_what_it_started() {
        let directory = scratch("cancel");
        let marker = directory.join("grandchild-ran.txt");
        // The child starts a grandchild that would write a file after a few seconds, then waits.
        let script = if cfg!(windows) {
            format!(
                "start /b cmd /c \"ping -n 4 127.0.0.1 > NUL && echo late > {}\" & ping -n 30 127.0.0.1 > NUL",
                marker.display()
            )
        } else {
            format!("(sleep 3; echo late > '{}') & sleep 30", marker.display())
        };
        let (cancel_tx, cancel) = watch::channel(false);
        tokio::spawn(async move {
            tokio::time::sleep(Duration::from_millis(700)).await;
            let _ = cancel_tx.send(true);
        });
        let outcome = run(
            &shell(&script),
            &directory,
            &BTreeMap::new(),
            &directory.join("c.log"),
            Duration::from_secs(60),
            cancel,
        )
        .await
        .unwrap();
        assert!(outcome.cancelled);
        tokio::time::sleep(Duration::from_secs(5)).await;
        assert!(!marker.exists(), "the grandchild outlived the cancel");
    }

    #[tokio::test]
    async fn a_missing_program_says_so() {
        let directory = scratch("missing");
        let (_cancel_tx, cancel) = watch::channel(false);
        let error = run(
            &["no-such-program-mcmcp".into()],
            &directory,
            &BTreeMap::new(),
            &directory.join("m.log"),
            Duration::from_secs(5),
            cancel,
        )
        .await
        .unwrap_err();
        assert!(format!("{error:#}").contains("could not start 'no-such-program-mcmcp'"));
    }
}
