use crate::auth::AuthManager;
use crate::sidecar::{SidecarError, SidecarSupervisor, EVENT_GAME_STATE_CHANGED};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::fs::{self, OpenOptions};
use std::path::Path;
use std::process::{Child, Command, Stdio};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{SystemTime, UNIX_EPOCH};
use tauri::{AppHandle, Emitter};

#[cfg(windows)]
const WINDOWS_ERROR_ACCESS_DENIED: i32 = 5;

/// Internal launch specification returned exclusively by Java sidecar `launch.prepare`.
/// Intentionally does NOT implement `Serialize` so `args` (containing `--accessToken`)
/// and `env` can never be returned to the WebView frontend.
#[derive(Debug, Clone, Deserialize)]
pub struct LaunchSpec {
    pub stage_id: String,
    pub version_id: String,
    pub executable: String,
    pub args: Vec<String>,
    pub env: HashMap<String, String>,
    pub working_dir: String,
    pub log_file: String,
}

/// Sanitized running-game summary safe to expose to the WebView frontend.
/// Never includes `args` or `env`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct RunningGameSummary {
    pub stage_id: String,
    pub version_id: String,
    pub pid: u32,
    pub state: String,
    pub started_at: String,
    pub log_file: String,
}

/// Payload emitted on `sidecar:game-state-changed` and reported via `launch.reportState`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct GameStateChangedEvent {
    pub stage_id: String,
    pub version_id: String,
    pub state: String,
    pub pid: Option<u32>,
    pub exit_code: Option<i32>,
    pub crashed: bool,
    pub log_file: Option<String>,
    pub timestamp: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct GameTerminateResult {
    pub stage_id: String,
    pub pid: u32,
    pub terminated: bool,
}

#[derive(Debug, Clone)]
struct RunningGame {
    stage_id: String,
    version_id: String,
    pid: u32,
    started_at: String,
    log_file: String,
    state: String,
    terminated_by_user: Arc<AtomicBool>,
}

impl RunningGame {
    fn to_summary(&self) -> RunningGameSummary {
        RunningGameSummary {
            stage_id: self.stage_id.clone(),
            version_id: self.version_id.clone(),
            pid: self.pid,
            state: self.state.clone(),
            started_at: self.started_at.clone(),
            log_file: self.log_file.clone(),
        }
    }
}

#[derive(Default)]
struct ManagerInner {
    running: HashMap<String, RunningGame>,
    launching: HashSet<String>,
}

pub type ExitCallback = Arc<dyn Fn(GameStateChangedEvent) + Send + Sync>;
pub type WarnLogger = Arc<dyn Fn(String) + Send + Sync>;

/// Manages detached Minecraft processes spawned from `LaunchSpec`.
///
/// **Hard Process-Detach Invariant:** `Drop` MUST NEVER terminate running game processes.
/// Child processes are spawned detached (Windows `CREATE_BREAKAWAY_FROM_JOB` / Unix
/// `process_group(0)`) with `stdin(Stdio::null())` and file-backed `stdout`/`stderr`, so
/// closing the launcher or crashing the sidecar never kills an active game.
pub struct GameProcessManager {
    inner: Mutex<ManagerInner>,
    warn_logger: WarnLogger,
}

impl Drop for GameProcessManager {
    fn drop(&mut self) {
        // Explicitly do NOT kill any running child processes on launcher exit.
    }
}

struct LaunchingSlotGuard {
    manager: Arc<GameProcessManager>,
    stage_id: String,
    armed: bool,
}

impl LaunchingSlotGuard {
    fn disarm(&mut self) {
        self.armed = false;
    }
}

impl Drop for LaunchingSlotGuard {
    fn drop(&mut self) {
        if self.armed {
            let mut guard = self.manager.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.launching.remove(&self.stage_id);
        }
    }
}

impl GameProcessManager {
    #[cfg(test)]
    pub fn new() -> Arc<Self> {
        Self::with_warn_logger(Arc::new(|msg| eprintln!("{msg}")))
    }

    pub fn with_warn_logger(warn_logger: WarnLogger) -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(ManagerInner::default()),
            warn_logger,
        })
    }

    pub fn list_running(&self) -> Vec<RunningGameSummary> {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let mut out: Vec<RunningGameSummary> = guard.running.values().map(RunningGame::to_summary).collect();
        out.sort_by(|a, b| a.started_at.cmp(&b.started_at).then_with(|| a.stage_id.cmp(&b.stage_id)));
        out
    }

    /// Builds the `launch.syncRunning` payload when one or more games are currently active.
    /// Returns `None` when no games are running so cold startups incur zero extra RPC traffic.
    pub fn sync_running_payload_if_non_empty(&self) -> Option<Value> {
        let games = self.list_running();
        if games.is_empty() {
            return None;
        }
        Some(json!({ "games": games }))
    }

    /// Full orchestrated launch invoked by the `game_launch` Tauri command:
    /// 1. Validates `stage_id` and rejects any frontend-supplied `auth` object.
    /// 2. Reserves per-stage launch slot.
    /// 3. Resolves valid MSA credentials from `AuthManager` (silently refreshing if missing/expiring within 5 min).
    /// 4. Calls internal Java RPC `launch.prepare` (never exposed to frontend whitelist) with `mode: "msa"`.
    /// 5. Reports `LAUNCHING` to Java sidecar (best-effort).
    /// 6. Spawns detached OS child process with null stdin & file-backed stdout/stderr.
    /// 7. Reports `RUNNING` to Java sidecar and returns ONLY a sanitized summary (never `args`/`env`).
    pub async fn launch_with_sidecar(
        self: &Arc<Self>,
        app: &AppHandle,
        supervisor: &Arc<SidecarSupervisor>,
        auth_manager: &Arc<AuthManager>,
        params: Value,
    ) -> Result<RunningGameSummary, SidecarError> {
        let mut prepare_obj = params
            .as_object()
            .cloned()
            .ok_or_else(|| SidecarError {
                code: "INVALID_PARAMS".to_string(),
                message: "Launch parameters must be a JSON object".to_string(),
                retryable: false,
                details: None,
            })?;

        if prepare_obj.contains_key("auth") {
            return Err(SidecarError {
                code: "INVALID_PARAMS".to_string(),
                message: "Parameter 'auth' is managed internally by AuthManager and must not be supplied by frontend".to_string(),
                retryable: false,
                details: None,
            });
        }

        let stage_id = prepare_obj
            .get("stage_id")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| SidecarError {
                code: "INVALID_PARAMS".to_string(),
                message: "Missing required string parameter 'stage_id'".to_string(),
                retryable: false,
                details: None,
            })?
            .to_string();

        let mut slot_guard = self.reserve_launching(&stage_id)?;

        // Resolve authenticated MSA session (auto-refreshing if missing or expiring within 5 minutes)
        let msa_auth = auth_manager.resolve_launch_auth(app, supervisor).await?;
        prepare_obj.insert(
            "auth".to_string(),
            json!({
                "mode": "msa",
                "username": msa_auth.username,
                "uuid": msa_auth.uuid,
                "access_token": msa_auth.access_token,
            }),
        );

        // Step 1: Prepare LaunchSpec in Java sidecar (internal RPC)
        let raw_spec = supervisor
            .call_internal_rpc("launch.prepare", Value::Object(prepare_obj))
            .await?;
        let spec: LaunchSpec = serde_json::from_value(raw_spec).map_err(|e| SidecarError {
            code: "LAUNCH_PREPARE_FAILED".to_string(),
            message: format!("Invalid LaunchSpec returned by sidecar: {e}"),
            retryable: false,
            details: Some(json!({ "stage_id": stage_id })),
        })?;

        // Step 2: Best-effort report LAUNCHING
        let _ = supervisor
            .call_internal_rpc(
                "launch.reportState",
                json!({
                    "stage_id": spec.stage_id,
                    "version_id": spec.version_id,
                    "state": "LAUNCHING",
                    "log_file": spec.log_file,
                }),
            )
            .await;

        // Step 3: Spawn detached OS process and attach exit watcher thread
        let app_for_exit = app.clone();
        let sup_for_exit = Arc::clone(supervisor);
        let on_exit: ExitCallback = Arc::new(move |evt: GameStateChangedEvent| {
            let report_params = json!({
                "stage_id": evt.stage_id,
                "version_id": evt.version_id,
                "state": evt.state,
                "pid": evt.pid,
                "exit_code": evt.exit_code,
                "crashed": evt.crashed,
                "log_file": evt.log_file,
            });
            let sup = Arc::clone(&sup_for_exit);
            let app_handle = app_for_exit.clone();
            tauri::async_runtime::spawn(async move {
                // Report to Java sidecar so RunningGameRegistry clears and Java emits event.gameStateChanged
                // (which SidecarSupervisor forwards to EVENT_GAME_STATE_CHANGED).
                // If sidecar is unavailable/restarting, emit directly so UI never misses game exit.
                if sup
                    .call_internal_rpc("launch.reportState", report_params)
                    .await
                    .is_err()
                {
                    let _ = app_handle.emit(EVENT_GAME_STATE_CHANGED, &evt);
                }
            });
        });

        let mgr = Arc::clone(self);
        let spec_for_spawn = spec.clone();
        let spawn_res = tauri::async_runtime::spawn_blocking(move || {
            mgr.spawn_and_track(&spec_for_spawn, Some(on_exit))
        })
        .await
        .map_err(|e| SidecarError {
            code: "LAUNCH_SPAWN_FAILED".to_string(),
            message: format!("Detached spawn task failed: {e}"),
            retryable: false,
            details: Some(json!({ "stage_id": spec.stage_id })),
        })?;

        let summary = match spawn_res {
            Ok(summary) => {
                slot_guard.disarm();
                summary
            }
            Err(err) => {
                let _ = supervisor
                    .call_internal_rpc(
                        "launch.reportState",
                        json!({
                            "stage_id": spec.stage_id,
                            "version_id": spec.version_id,
                            "state": "FAILED",
                            "crashed": false,
                            "log_file": spec.log_file,
                        }),
                    )
                    .await;
                return Err(err);
            }
        };

        // Step 4: Report RUNNING to Java sidecar (fallback direct UI event if sidecar unavailable)
        let report_running = supervisor
            .call_internal_rpc(
                "launch.reportState",
                json!({
                    "stage_id": summary.stage_id,
                    "version_id": summary.version_id,
                    "state": "RUNNING",
                    "pid": summary.pid,
                    "started_at": summary.started_at,
                    "log_file": summary.log_file,
                }),
            )
            .await;

        if report_running.is_err() {
            let _ = app.emit(
                EVENT_GAME_STATE_CHANGED,
                GameStateChangedEvent {
                    stage_id: summary.stage_id.clone(),
                    version_id: summary.version_id.clone(),
                    state: "RUNNING".to_string(),
                    pid: Some(summary.pid),
                    exit_code: None,
                    crashed: false,
                    log_file: Some(summary.log_file.clone()),
                    timestamp: summary.started_at.clone(),
                },
            );
        }

        Ok(summary)
    }

    /// Spawns a detached OS process from `spec`, records it in `GameProcessManager`, and starts a
    /// dedicated background waiter thread calling `child.wait()`.
    pub fn spawn_and_track(
        self: &Arc<Self>,
        spec: &LaunchSpec,
        on_exit: Option<ExitCallback>,
    ) -> Result<RunningGameSummary, SidecarError> {
        {
            let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if guard.running.contains_key(&spec.stage_id) {
                return Err(SidecarError {
                    code: "GAME_ALREADY_RUNNING".to_string(),
                    message: format!("Game is already running for stage '{}'", spec.stage_id),
                    retryable: false,
                    details: Some(json!({ "stage_id": spec.stage_id })),
                });
            }
        }

        let mut child = spawn_detached(spec, &self.warn_logger).map_err(|msg| SidecarError {
            code: "LAUNCH_SPAWN_FAILED".to_string(),
            message: msg,
            retryable: false,
            details: Some(json!({ "stage_id": spec.stage_id })),
        })?;

        let pid = child.id();
        let started_at = utc_now_iso8601();
        let terminated_by_user = Arc::new(AtomicBool::new(false));
        let running_entry = RunningGame {
            stage_id: spec.stage_id.clone(),
            version_id: spec.version_id.clone(),
            pid,
            started_at: started_at.clone(),
            log_file: spec.log_file.clone(),
            state: "RUNNING".to_string(),
            terminated_by_user: Arc::clone(&terminated_by_user),
        };
        let summary = running_entry.to_summary();

        {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.launching.remove(&spec.stage_id);
            guard.running.insert(spec.stage_id.clone(), running_entry);
        }

        let mgr = Arc::clone(self);
        let stage_id = spec.stage_id.clone();
        let version_id = spec.version_id.clone();
        let log_file = spec.log_file.clone();

        let _ = thread::Builder::new()
            .name(format!("chiffon-game-waiter-{stage_id}"))
            .spawn(move || {
                let wait_status = child.wait();
                let exit_code = wait_status.ok().and_then(|s| s.code());
                let was_terminated = terminated_by_user.load(Ordering::SeqCst);
                let crashed = !was_terminated && exit_code.map(|c| c != 0).unwrap_or(true);

                {
                    let mut guard = mgr.inner.lock().unwrap_or_else(|e| e.into_inner());
                    let should_remove = guard
                        .running
                        .get(&stage_id)
                        .map(|entry| entry.pid == pid)
                        .unwrap_or(false);
                    if should_remove {
                        guard.running.remove(&stage_id);
                    }
                }

                let event = GameStateChangedEvent {
                    stage_id,
                    version_id,
                    state: "EXITED".to_string(),
                    pid: Some(pid),
                    exit_code,
                    crashed,
                    log_file: Some(log_file),
                    timestamp: utc_now_iso8601(),
                };
                if let Some(cb) = on_exit {
                    cb(event);
                }
            });

        Ok(summary)
    }

    /// Terminates a running game process for `stage_id` without marking it as crashed.
    pub fn terminate(&self, stage_id: &str) -> Result<GameTerminateResult, SidecarError> {
        let trimmed = stage_id.trim();
        let pid = {
            let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            let Some(entry) = guard.running.get(trimmed) else {
                return Err(SidecarError {
                    code: "GAME_NOT_RUNNING".to_string(),
                    message: format!("No running game found for stage '{trimmed}'"),
                    retryable: false,
                    details: Some(json!({ "stage_id": trimmed })),
                });
            };
            entry.terminated_by_user.store(true, Ordering::SeqCst);
            entry.pid
        };

        terminate_process_by_pid(pid).map_err(|msg| SidecarError {
            code: "LAUNCH_SPAWN_FAILED".to_string(),
            message: format!("Failed to terminate game process (pid={pid}) for stage '{trimmed}': {msg}"),
            retryable: false,
            details: Some(json!({ "stage_id": trimmed, "pid": pid })),
        })?;

        Ok(GameTerminateResult {
            stage_id: trimmed.to_string(),
            pid,
            terminated: true,
        })
    }

    fn reserve_launching(self: &Arc<Self>, stage_id: &str) -> Result<LaunchingSlotGuard, SidecarError> {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.running.contains_key(stage_id) || guard.launching.contains(stage_id) {
            return Err(SidecarError {
                code: "GAME_ALREADY_RUNNING".to_string(),
                message: format!("Game is already launching or running for stage '{stage_id}'"),
                retryable: false,
                details: Some(json!({ "stage_id": stage_id })),
            });
        }
        guard.launching.insert(stage_id.to_string());
        Ok(LaunchingSlotGuard {
            manager: Arc::clone(self),
            stage_id: stage_id.to_string(),
            armed: true,
        })
    }
}

/// Spawns a detached game process from `LaunchSpec`.
///
/// - **Windows**: tries `CREATE_BREAKAWAY_FROM_JOB | CREATE_NO_WINDOW`; if `CreateProcess` fails
///   with `ERROR_ACCESS_DENIED` (OS error 5), logs a warning and retries with `CREATE_NO_WINDOW` only.
/// - **Unix/macOS**: isolates the child into its own process group via standard library
///   `CommandExt::process_group(0)` (zero `unsafe`, zero extra crates).
/// - **Standard I/O**: `stdin` is `Stdio::null()`; `stdout` and `stderr` are redirected directly to
///   `spec.log_file` via cloned file descriptors (never piped, preventing `SIGPIPE` on launcher exit).
pub fn spawn_detached(spec: &LaunchSpec, warn_logger: &WarnLogger) -> Result<Child, String> {
    let log_path = Path::new(&spec.log_file);
    if let Some(parent) = log_path.parent() {
        if !parent.as_os_str().is_empty() {
            fs::create_dir_all(parent).map_err(|e| {
                format!(
                    "Failed to create game log directory '{}': {e}",
                    parent.display()
                )
            })?;
        }
    }

    let open_log_pair = || -> Result<(fs::File, fs::File), String> {
        let stdout_file = OpenOptions::new()
            .create(true)
            .write(true)
            .truncate(true)
            .open(log_path)
            .map_err(|e| format!("Failed to open game log file '{}': {e}", log_path.display()))?;
        let stderr_file = stdout_file
            .try_clone()
            .map_err(|e| format!("Failed to clone game log handle '{}': {e}", log_path.display()))?;
        Ok((stdout_file, stderr_file))
    };

    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        use windows_sys::Win32::System::Threading::{CREATE_BREAKAWAY_FROM_JOB, CREATE_NO_WINDOW};

        let build_cmd = |flags: u32, stdout_file: fs::File, stderr_file: fs::File| -> Command {
            let mut cmd = Command::new(&spec.executable);
            cmd.args(&spec.args)
                .envs(&spec.env)
                .stdin(Stdio::null())
                .stdout(Stdio::from(stdout_file))
                .stderr(Stdio::from(stderr_file))
                .creation_flags(flags);
            if !spec.working_dir.is_empty() {
                cmd.current_dir(&spec.working_dir);
            }
            cmd
        };

        let (stdout_file, stderr_file) = open_log_pair()?;
        let primary_flags = CREATE_BREAKAWAY_FROM_JOB | CREATE_NO_WINDOW;
        match build_cmd(primary_flags, stdout_file, stderr_file).spawn() {
            Ok(child) => Ok(child),
            Err(err) if err.raw_os_error() == Some(WINDOWS_ERROR_ACCESS_DENIED) => {
                warn_logger(format!(
                    "[game] CREATE_BREAKAWAY_FROM_JOB failed with ERROR_ACCESS_DENIED (OS error 5) for stage '{}'; retrying with CREATE_NO_WINDOW only",
                    spec.stage_id
                ));
                let (retry_out, retry_err) = open_log_pair()?;
                build_cmd(CREATE_NO_WINDOW, retry_out, retry_err)
                    .spawn()
                    .map_err(|retry_e| {
                        format!(
                            "Failed to spawn detached game process '{}' (fallback without breakaway): {retry_e}",
                            spec.executable
                        )
                    })
            }
            Err(err) => Err(format!(
                "Failed to spawn detached game process '{}': {err}",
                spec.executable
            )),
        }
    }

    #[cfg(not(windows))]
    {
        use std::os::unix::process::CommandExt;

        let _ = warn_logger;
        let (stdout_file, stderr_file) = open_log_pair()?;
        let mut cmd = Command::new(&spec.executable);
        cmd.args(&spec.args)
            .envs(&spec.env)
            .stdin(Stdio::null())
            .stdout(Stdio::from(stdout_file))
            .stderr(Stdio::from(stderr_file))
            .process_group(0);
        if !spec.working_dir.is_empty() {
            cmd.current_dir(&spec.working_dir);
        }
        cmd.spawn().map_err(|err| {
            format!(
                "Failed to spawn detached game process '{}': {err}",
                spec.executable
            )
        })
    }
}

#[cfg(windows)]
pub fn terminate_process_by_pid(pid: u32) -> Result<(), String> {
    use windows_sys::Win32::Foundation::CloseHandle;
    use windows_sys::Win32::System::Threading::{OpenProcess, TerminateProcess, PROCESS_TERMINATE};

    // Safety: Opening and terminating the tracked child process handle by PID, then closing handle.
    let handle = unsafe { OpenProcess(PROCESS_TERMINATE, 0, pid) };
    if handle.is_null() {
        let err = std::io::Error::last_os_error();
        return Err(format!("OpenProcess failed for pid {pid}: {err}"));
    }
    let ok = unsafe { TerminateProcess(handle, 1) };
    let err = if ok == 0 {
        Some(std::io::Error::last_os_error())
    } else {
        None
    };
    unsafe {
        CloseHandle(handle);
    }
    match err {
        None => Ok(()),
        Some(e) => Err(format!("TerminateProcess failed for pid {pid}: {e}")),
    }
}

#[cfg(not(windows))]
pub fn terminate_process_by_pid(pid: u32) -> Result<(), String> {
    let status = Command::new("kill")
        .args(["-TERM", &pid.to_string()])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map_err(|e| format!("Failed to invoke kill for pid {pid}: {e}"))?;
    if status.success() {
        return Ok(());
    }
    let fallback = Command::new("kill")
        .args(["-KILL", &pid.to_string()])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map_err(|e| format!("Failed to invoke kill -KILL for pid {pid}: {e}"))?;
    if fallback.success() {
        Ok(())
    } else {
        Err(format!("kill exited with non-zero status for pid {pid}"))
    }
}

#[cfg(all(test, windows))]
fn is_process_alive(pid: u32) -> bool {
    use windows_sys::Win32::Foundation::CloseHandle;
    use windows_sys::Win32::System::Threading::{
        GetExitCodeProcess, OpenProcess, PROCESS_QUERY_LIMITED_INFORMATION,
    };

    const STILL_ACTIVE: u32 = 259;

    let handle = unsafe { OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid) };
    if handle.is_null() {
        return false;
    }
    let mut exit_code: u32 = 0;
    let ok = unsafe { GetExitCodeProcess(handle, &mut exit_code) };
    unsafe {
        CloseHandle(handle);
    }
    ok != 0 && exit_code == STILL_ACTIVE
}

#[cfg(all(test, not(windows)))]
fn is_process_alive(pid: u32) -> bool {
    Command::new("kill")
        .args(["-0", &pid.to_string()])
        .stdin(Stdio::null())
        .stdout(Stdio::null())
        .stderr(Stdio::null())
        .status()
        .map(|s| s.success())
        .unwrap_or(false)
}

/// Formats the current wall-clock UTC timestamp as ISO-8601 (`YYYY-MM-DDTHH:MM:SSZ`)
/// using zero external crates.
pub fn utc_now_iso8601() -> String {
    let secs = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs();
    format_unix_secs_iso8601(secs)
}

fn format_unix_secs_iso8601(secs: u64) -> String {
    let days = (secs / 86_400) as i64;
    let rem = secs % 86_400;
    let hour = rem / 3_600;
    let minute = (rem % 3_600) / 60;
    let second = rem % 60;

    // Howard Hinnant civil_from_days algorithm (exact proleptic Gregorian calendar)
    let z = days + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = (z - era * 146_097) as u64;
    let yoe = (doe - doe / 1_460 + doe / 36_524 - doe / 146_096) / 365;
    let y = (yoe as i64) + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let day = doy - (153 * mp + 2) / 5 + 1;
    let month = if mp < 10 { mp + 3 } else { mp - 9 };
    let year = if month <= 2 { y + 1 } else { y };

    format!("{year:04}-{month:02}-{day:02}T{hour:02}:{minute:02}:{second:02}Z")
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::path::PathBuf;
    use std::sync::mpsc;
    use std::time::Duration;

    fn test_temp_dir(label: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join(format!("chiffon-game-test-{label}-{}-{nanos}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        dir
    }

    fn short_exit_spec(dir: &Path, stage_id: &str, exit_code: i32) -> LaunchSpec {
        let log_file = dir.join("logs").join(format!("{stage_id}.log"));
        let mut env = HashMap::new();
        env.insert("CHIFFON_LAUNCHER_MANAGED".to_string(), "1".to_string());

        #[cfg(windows)]
        {
            LaunchSpec {
                stage_id: stage_id.to_string(),
                version_id: "1.21.1".to_string(),
                executable: "cmd.exe".to_string(),
                args: vec![
                    "/C".to_string(),
                    format!("echo managed=%CHIFFON_LAUNCHER_MANAGED% & exit /B {exit_code}"),
                ],
                env,
                working_dir: dir.to_string_lossy().to_string(),
                log_file: log_file.to_string_lossy().to_string(),
            }
        }

        #[cfg(not(windows))]
        {
            LaunchSpec {
                stage_id: stage_id.to_string(),
                version_id: "1.21.1".to_string(),
                executable: "sh".to_string(),
                args: vec![
                    "-c".to_string(),
                    format!("echo managed=$CHIFFON_LAUNCHER_MANAGED; exit {exit_code}"),
                ],
                env,
                working_dir: dir.to_string_lossy().to_string(),
                log_file: log_file.to_string_lossy().to_string(),
            }
        }
    }

    fn long_lived_spec(dir: &Path, stage_id: &str) -> LaunchSpec {
        let log_file = dir.join("logs").join(format!("{stage_id}.log"));
        let mut env = HashMap::new();
        env.insert("CHIFFON_LAUNCHER_MANAGED".to_string(), "1".to_string());

        #[cfg(windows)]
        {
            // PowerShell Start-Sleep requires neither an interactive console nor network/ICMP sockets.
            LaunchSpec {
                stage_id: stage_id.to_string(),
                version_id: "1.21.1".to_string(),
                executable: "powershell.exe".to_string(),
                args: vec![
                    "-NoProfile".to_string(),
                    "-NonInteractive".to_string(),
                    "-Command".to_string(),
                    "Start-Sleep -Seconds 15".to_string(),
                ],
                env,
                working_dir: dir.to_string_lossy().to_string(),
                log_file: log_file.to_string_lossy().to_string(),
            }
        }

        #[cfg(not(windows))]
        {
            LaunchSpec {
                stage_id: stage_id.to_string(),
                version_id: "1.21.1".to_string(),
                executable: "sleep".to_string(),
                args: vec!["15".to_string()],
                env,
                working_dir: dir.to_string_lossy().to_string(),
                log_file: log_file.to_string_lossy().to_string(),
            }
        }
    }

    #[test]
    fn iso8601_formatter_produces_expected_utc_strings() {
        assert_eq!(format_unix_secs_iso8601(0), "1970-01-01T00:00:00Z");
        assert_eq!(format_unix_secs_iso8601(1_700_000_000), "2023-11-14T22:13:20Z");
    }

    #[test]
    fn spawn_detached_redirects_logs_and_reports_clean_and_crashed_exits() {
        let dir = test_temp_dir("exit-callbacks");
        let mgr = GameProcessManager::new();

        // 1. Clean exit (code 0) -> crashed == false
        let (tx_ok, rx_ok) = mpsc::channel();
        let spec_ok = short_exit_spec(&dir, "stage-ok", 0);
        let summary_ok = mgr
            .spawn_and_track(
                &spec_ok,
                Some(Arc::new(move |evt| {
                    let _ = tx_ok.send(evt);
                })),
            )
            .expect("spawn_and_track for clean exit should succeed");
        assert!(summary_ok.pid > 0);
        assert_eq!(summary_ok.state, "RUNNING");

        let evt_ok = rx_ok
            .recv_timeout(Duration::from_secs(10))
            .expect("expected clean exit callback");
        assert_eq!(evt_ok.stage_id, "stage-ok");
        assert_eq!(evt_ok.state, "EXITED");
        assert_eq!(evt_ok.exit_code, Some(0));
        assert!(!evt_ok.crashed);

        let log_content = fs::read_to_string(&spec_ok.log_file).expect("log file should exist");
        assert!(
            log_content.contains("managed=1"),
            "expected CHIFFON_LAUNCHER_MANAGED=1 in redirected stdout log, got: {log_content:?}"
        );

        // 2. Non-zero exit (code 7) without terminate -> crashed == true
        let (tx_crash, rx_crash) = mpsc::channel();
        let spec_crash = short_exit_spec(&dir, "stage-crash", 7);
        mgr.spawn_and_track(
            &spec_crash,
            Some(Arc::new(move |evt| {
                let _ = tx_crash.send(evt);
            })),
        )
        .expect("spawn_and_track for non-zero exit should succeed");

        let evt_crash = rx_crash
            .recv_timeout(Duration::from_secs(10))
            .expect("expected crash exit callback");
        assert_eq!(evt_crash.stage_id, "stage-crash");
        assert_eq!(evt_crash.state, "EXITED");
        assert_eq!(evt_crash.exit_code, Some(7));
        assert!(evt_crash.crashed);

        assert!(mgr.list_running().is_empty());
        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn list_running_and_terminate_marks_not_crashed() {
        let dir = test_temp_dir("terminate");
        let mgr = GameProcessManager::new();
        let (tx, rx) = mpsc::channel();

        let spec = long_lived_spec(&dir, "stage-long");
        let summary = mgr
            .spawn_and_track(
                &spec,
                Some(Arc::new(move |evt| {
                    let _ = tx.send(evt);
                })),
            )
            .expect("spawn_and_track should succeed");

        // Duplicate spawn for same stage rejected with GAME_ALREADY_RUNNING
        let dup_err = mgr
            .spawn_and_track(&spec, None)
            .expect_err("duplicate launch must fail");
        assert_eq!(dup_err.code, "GAME_ALREADY_RUNNING");

        // list_running reflects the running game
        let running = mgr.list_running();
        assert_eq!(running.len(), 1);
        assert_eq!(running[0].stage_id, "stage-long");
        assert_eq!(running[0].pid, summary.pid);
        assert!(mgr.sync_running_payload_if_non_empty().is_some());

        // Terminate explicitly -> exit callback reports crashed == false
        let term = mgr
            .terminate("stage-long")
            .expect("terminate should succeed");
        assert!(term.terminated);
        assert_eq!(term.pid, summary.pid);

        let evt = rx
            .recv_timeout(Duration::from_secs(10))
            .expect("expected exit callback after terminate");
        assert_eq!(evt.stage_id, "stage-long");
        assert_eq!(evt.state, "EXITED");
        assert!(!evt.crashed, "user-terminated game must not be flagged as crashed");
        assert!(mgr.list_running().is_empty());
        assert!(mgr.sync_running_payload_if_non_empty().is_none());

        // Terminating non-running stage returns GAME_NOT_RUNNING
        let not_running = mgr
            .terminate("stage-long")
            .expect_err("terminating already exited stage must fail");
        assert_eq!(not_running.code, "GAME_NOT_RUNNING");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn drop_does_not_kill_detached_child_process() {
        let dir = test_temp_dir("drop-survives");
        let spec = long_lived_spec(&dir, "stage-survive");

        let pid = {
            let mgr = GameProcessManager::new();
            let summary = mgr
                .spawn_and_track(&spec, None)
                .expect("spawn_and_track should succeed");
            summary.pid
            // `mgr` is dropped right here!
        };

        // Give OS a brief moment; detached child MUST still be alive after GameProcessManager::drop
        thread::sleep(Duration::from_millis(250));
        let alive_after_drop = is_process_alive(pid);

        // Always clean up test child process before asserting so no orphan remains on failure
        let _ = terminate_process_by_pid(pid);
        thread::sleep(Duration::from_millis(150));
        let _ = fs::remove_dir_all(&dir);

        assert!(
            alive_after_drop,
            "Detached child process (pid={pid}) must survive GameProcessManager::drop"
        );
    }
}
