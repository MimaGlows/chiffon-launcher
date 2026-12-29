use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet, VecDeque};
use std::env;
use std::fs::{self, OpenOptions};
use std::io::{BufRead, BufReader, BufWriter, Write};
use std::path::{Path, PathBuf};
use std::process::{Child, ChildStdin, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant};
use tauri::{AppHandle, Emitter, Manager};
use tokio::sync::oneshot;

const SIDECAR_MAIN_CLASS: &str = "dev.chiffon.launcher.sidecar.SidecarMain";

pub const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
pub const DEFAULT_RPC_TIMEOUT: Duration = Duration::from_secs(60);
pub const STAGE_REFRESH_RPC_TIMEOUT: Duration = Duration::from_secs(120);
pub const STATUS_QUERY_RPC_TIMEOUT: Duration = Duration::from_secs(10);
pub const GRACEFUL_SHUTDOWN_WAIT: Duration = Duration::from_secs(4);
pub const STABLE_RESET_WINDOW: Duration = Duration::from_secs(60);
pub const MAX_AUTO_RESTARTS: u32 = 3;
pub const BACKOFF_DELAYS_MS: [u64; 3] = [500, 1500, 3000];
pub const STDERR_RING_CAPACITY: usize = 200;
pub const LOG_ROTATE_BYTES: u64 = 5 * 1024 * 1024;

pub const EVENT_PROGRESS: &str = "sidecar:progress";
pub const EVENT_TASK_FINISHED: &str = "sidecar:task-finished";
pub const EVENT_GAME_STATE_CHANGED: &str = "sidecar:game-state-changed";
pub const EVENT_LIFECYCLE: &str = "sidecar:lifecycle";
pub const EVENT_CLOSE_REQUESTED: &str = "app:close-requested";

/// Frontend RPC whitelist. `system.shutdown`, `launch.prepare`, `launch.reportState`,
/// `launch.syncRunning`, and all `auth.*` methods (`auth.exchangeCode`, `auth.deviceCode.start`,
/// `auth.deviceCode.poll`, `auth.refresh`) are strictly forbidden from the frontend.
pub const ALLOWED_FRONTEND_RPC_METHODS: &[&str] = &[
    "system.ping",
    "system.info",
    "system.getState",
    "source.inspect",
    "source.trust",
    "source.refreshStage",
    "source.list",
    "source.remove",
    "sync.plan",
    "sync.apply",
    "sync.cancel",
    "sync.setOptionalSelections",
    "runtime.detectJava",
    "runtime.setCustomJava",
    "runtime.ensureJava",
    "install.ensure",
    "task.cancel",
    "status.queryServer",
];

pub fn is_allowed_frontend_rpc_method(method: &str) -> bool {
    ALLOWED_FRONTEND_RPC_METHODS.contains(&method)
}

pub fn rpc_timeout_for_method(method: &str) -> Duration {
    match method {
        "source.refreshStage" => STAGE_REFRESH_RPC_TIMEOUT,
        "status.queryServer" => STATUS_QUERY_RPC_TIMEOUT,
        _ => DEFAULT_RPC_TIMEOUT,
    }
}

/// Computes exponential backoff delay for 1-based auto-restart attempt (1..=3).
/// Returns `None` once the retry cap is exceeded.
pub fn compute_backoff_ms(attempt: u32) -> Option<u64> {
    if attempt == 0 {
        return None;
    }
    BACKOFF_DELAYS_MS.get((attempt - 1) as usize).copied()
}

/// Returns whether a previously ready sidecar remained healthy long enough to reset retry counters.
pub fn should_reset_restart_count(ready_since: Option<Instant>, now: Instant) -> bool {
    match ready_since {
        Some(ts) => now.saturating_duration_since(ts) >= STABLE_RESET_WINDOW,
        None => false,
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "SCREAMING_SNAKE_CASE")]
pub enum LifecycleState {
    Stopped,
    Starting,
    Ready,
    Restarting,
    Crashed,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct LifecycleSnapshot {
    pub state: LifecycleState,
    pub pid: Option<u32>,
    pub restart_count: u32,
    pub max_restarts: u32,
    pub data_dir: Option<String>,
    pub data_dir_mode: Option<String>,
    pub last_error: Option<String>,
    pub active_task_count: usize,
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct SidecarError {
    pub code: String,
    pub message: String,
    pub retryable: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub details: Option<Value>,
}

impl SidecarError {
    pub fn crashed(message: impl Into<String>) -> Self {
        Self {
            code: "SIDECAR_CRASHED".to_string(),
            message: message.into(),
            retryable: true,
            details: None,
        }
    }

    pub fn not_ready(message: impl Into<String>) -> Self {
        Self {
            code: "SIDECAR_NOT_READY".to_string(),
            message: message.into(),
            retryable: true,
            details: None,
        }
    }

    pub fn method_not_allowed(method: &str) -> Self {
        Self {
            code: "METHOD_NOT_ALLOWED".to_string(),
            message: format!("RPC method '{method}' is not permitted from frontend"),
            retryable: false,
            details: Some(json!({ "method": method })),
        }
    }

    pub fn timeout(message: impl Into<String>) -> Self {
        Self {
            code: "RPC_TIMEOUT".to_string(),
            message: message.into(),
            retryable: true,
            details: None,
        }
    }

    pub fn io(message: impl Into<String>, retryable: bool) -> Self {
        Self {
            code: "SIDECAR_IO_ERROR".to_string(),
            message: message.into(),
            retryable,
            details: None,
        }
    }

    pub fn from_rpc_error_value(err: &Value) -> Self {
        let message = err
            .get("message")
            .and_then(Value::as_str)
            .unwrap_or("Sidecar returned JSON-RPC error")
            .to_string();
        let data = err.get("data");
        let code = data
            .and_then(|d| d.get("code"))
            .and_then(Value::as_str)
            .unwrap_or("RPC_ERROR")
            .to_string();
        let retryable = data
            .and_then(|d| d.get("retryable"))
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let details = data.and_then(|d| d.get("details")).cloned();
        Self {
            code,
            message,
            retryable,
            details,
        }
    }
}

#[derive(Debug, PartialEq)]
pub enum NdjsonMessage {
    Response {
        id: u64,
        result: Result<Value, SidecarError>,
    },
    Notification {
        method: String,
        params: Value,
    },
    Malformed(String),
}

pub fn parse_ndjson_line(line: &str) -> NdjsonMessage {
    let trimmed = line.trim();
    let parsed: Value = match serde_json::from_str(trimmed) {
        Ok(v) => v,
        Err(e) => return NdjsonMessage::Malformed(format!("Invalid JSON: {e}")),
    };
    let Some(obj) = parsed.as_object() else {
        return NdjsonMessage::Malformed("NDJSON line is not a JSON object".to_string());
    };

    if let Some(id_val) = obj.get("id") {
        let parsed_id = id_val
            .as_u64()
            .or_else(|| id_val.as_str().and_then(|s| s.parse::<u64>().ok()));
        let Some(id) = parsed_id else {
            return NdjsonMessage::Malformed(format!("Unsupported JSON-RPC id: {id_val}"));
        };
        if let Some(err_val) = obj.get("error").filter(|v| !v.is_null()) {
            return NdjsonMessage::Response {
                id,
                result: Err(SidecarError::from_rpc_error_value(err_val)),
            };
        }
        let result = obj.get("result").cloned().unwrap_or(Value::Null);
        return NdjsonMessage::Response {
            id,
            result: Ok(result),
        };
    }

    if let Some(method) = obj.get("method").and_then(Value::as_str) {
        let params = obj.get("params").cloned().unwrap_or_else(|| json!({}));
        return NdjsonMessage::Notification {
            method: method.to_string(),
            params,
        };
    }

    NdjsonMessage::Malformed("NDJSON object missing both 'id' and 'method'".to_string())
}

pub struct PendingRequest {
    pub method: String,
    pub tx: oneshot::Sender<Result<Value, SidecarError>>,
}

pub fn fail_all_pending(
    pending: &Mutex<HashMap<u64, PendingRequest>>,
    error: SidecarError,
) -> usize {
    let drained: Vec<PendingRequest> = {
        let mut map = pending.lock().unwrap_or_else(|e| e.into_inner());
        map.drain().map(|(_, req)| req).collect()
    };
    let count = drained.len();
    for req in drained {
        let _ = req.tx.send(Err(error.clone()));
    }
    count
}

#[derive(Default)]
struct ActiveTaskTracker {
    active: HashSet<String>,
    recently_finished: HashSet<String>,
}

impl ActiveTaskTracker {
    fn on_apply_accepted(&mut self, task_id: &str) {
        if self.recently_finished.remove(task_id) {
            return;
        }
        self.active.insert(task_id.to_string());
    }

    fn apply_rpc_result(&mut self, method: &str, result: &Value) {
        match method {
            "sync.apply" => {
                if let Some(task_id) = result
                    .get("task_id")
                    .and_then(Value::as_str)
                    .filter(|id| !id.is_empty())
                {
                    self.on_apply_accepted(task_id);
                }
            }
            "runtime.ensureJava" => {
                let already_ready = result
                    .get("already_ready")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                if !already_ready {
                    if let Some(task_id) = result
                        .get("task_id")
                        .and_then(Value::as_str)
                        .filter(|id| !id.is_empty())
                    {
                        self.on_apply_accepted(task_id);
                    }
                }
            }
            "install.ensure" => {
                let already_installed = result
                    .get("already_installed")
                    .and_then(Value::as_bool)
                    .unwrap_or(false);
                if !already_installed {
                    if let Some(task_id) = result
                        .get("task_id")
                        .and_then(Value::as_str)
                        .filter(|id| !id.is_empty())
                    {
                        self.on_apply_accepted(task_id);
                    }
                }
            }
            "system.getState" => {
                if let Some(tasks) = result.get("active_tasks").and_then(Value::as_array) {
                    self.sync_from_state(tasks);
                }
            }
            _ => {}
        }
    }

    fn on_progress(&mut self, task_id: &str) {
        if !self.recently_finished.contains(task_id) {
            self.active.insert(task_id.to_string());
        }
    }

    fn on_task_finished(&mut self, task_id: &str) {
        self.active.remove(task_id);
        if self.recently_finished.len() >= 256 {
            self.recently_finished.clear();
        }
        self.recently_finished.insert(task_id.to_string());
    }

    fn sync_from_state(&mut self, active_tasks: &[Value]) {
        self.active.clear();
        self.recently_finished.clear();
        for task in active_tasks {
            if let Some(id) = task.get("task_id").and_then(Value::as_str) {
                self.active.insert(id.to_string());
            }
        }
    }

    fn clear(&mut self) {
        self.active.clear();
        self.recently_finished.clear();
    }

    fn count(&self) -> usize {
        self.active.len()
    }
}

struct LogStoreInner {
    recent: VecDeque<String>,
    log_path: Option<PathBuf>,
}

struct LogStore {
    inner: Mutex<LogStoreInner>,
}

impl LogStore {
    fn new() -> Self {
        Self {
            inner: Mutex::new(LogStoreInner {
                recent: VecDeque::with_capacity(STDERR_RING_CAPACITY),
                log_path: None,
            }),
        }
    }

    fn push_line(&self, line: String) {
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        if guard.recent.len() >= STDERR_RING_CAPACITY {
            guard.recent.pop_front();
        }
        guard.recent.push_back(line.clone());
        if let Some(path) = guard.log_path.clone() {
            let _ = append_rotated_log_line(&path, &line, LOG_ROTATE_BYTES);
        }
    }

    /// Configures `<data_dir>/logs/sidecar.log` strictly AFTER handshake `system.info` supplies `data_dir`.
    fn configure_data_dir(&self, data_dir: &Path) {
        let log_dir = data_dir.join("logs");
        if fs::create_dir_all(&log_dir).is_err() {
            return;
        }
        let log_path = log_dir.join("sidecar.log");
        let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        let first_bind = guard.log_path.as_deref() != Some(log_path.as_path());
        guard.log_path = Some(log_path.clone());
        if first_bind {
            for line in &guard.recent {
                let _ = append_rotated_log_line(&log_path, line, LOG_ROTATE_BYTES);
            }
        }
    }

    fn recent_lines(&self) -> Vec<String> {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.recent.iter().cloned().collect()
    }
}

fn append_rotated_log_line(log_path: &Path, line: &str, max_bytes: u64) -> std::io::Result<()> {
    if let Ok(meta) = fs::metadata(log_path) {
        if meta.len() >= max_bytes {
            let rotated = log_path.with_file_name("sidecar.log.1");
            let _ = fs::remove_file(&rotated);
            let _ = fs::rename(log_path, &rotated);
        }
    }
    let mut file = OpenOptions::new()
        .create(true)
        .append(true)
        .open(log_path)?;
    writeln!(file, "{line}")?;
    Ok(())
}

#[cfg(windows)]
pub mod orphan_guard {
    use std::mem::size_of;
    use std::os::windows::io::AsRawHandle;
    use std::process::Child;
    use std::ptr;
    use windows_sys::Win32::Foundation::{CloseHandle, HANDLE};
    use windows_sys::Win32::System::JobObjects::{
        AssignProcessToJobObject, CreateJobObjectW, JobObjectExtendedLimitInformation,
        SetInformationJobObject, JOBOBJECT_EXTENDED_LIMIT_INFORMATION,
        JOB_OBJECT_LIMIT_BREAKAWAY_OK, JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE,
    };

    pub struct JobObjectGuard {
        handle: HANDLE,
    }

    // Safety: Windows Job Object handles are kernel handles safe to send/share across threads.
    unsafe impl Send for JobObjectGuard {}
    unsafe impl Sync for JobObjectGuard {}

    impl JobObjectGuard {
        pub fn new() -> Result<Self, String> {
            // Safety: Calling Win32 CreateJobObjectW with null security attributes & unnamed job.
            let handle = unsafe { CreateJobObjectW(ptr::null(), ptr::null()) };
            if handle.is_null() {
                return Err(format!(
                    "CreateJobObjectW failed: {}",
                    std::io::Error::last_os_error()
                ));
            }

            let mut info: JOBOBJECT_EXTENDED_LIMIT_INFORMATION = unsafe { std::mem::zeroed() };
            info.BasicLimitInformation.LimitFlags =
                JOB_OBJECT_LIMIT_KILL_ON_JOB_CLOSE | JOB_OBJECT_LIMIT_BREAKAWAY_OK;

            let ok = unsafe {
                SetInformationJobObject(
                    handle,
                    JobObjectExtendedLimitInformation,
                    &info as *const _ as *const _,
                    size_of::<JOBOBJECT_EXTENDED_LIMIT_INFORMATION>() as u32,
                )
            };
            if ok == 0 {
                let err = std::io::Error::last_os_error();
                unsafe {
                    CloseHandle(handle);
                }
                return Err(format!("SetInformationJobObject failed: {err}"));
            }

            Ok(Self { handle })
        }

        pub fn assign_process(&self, child: &Child) -> Result<(), String> {
            let proc_handle = child.as_raw_handle() as HANDLE;
            let ok = unsafe { AssignProcessToJobObject(self.handle, proc_handle) };
            if ok == 0 {
                return Err(format!(
                    "AssignProcessToJobObject failed: {}",
                    std::io::Error::last_os_error()
                ));
            }
            Ok(())
        }
    }

    impl Drop for JobObjectGuard {
        fn drop(&mut self) {
            if !self.handle.is_null() {
                unsafe {
                    CloseHandle(self.handle);
                }
                self.handle = ptr::null_mut();
            }
        }
    }
}

#[cfg(not(windows))]
pub mod orphan_guard {
    use std::process::Child;

    pub struct JobObjectGuard;

    impl JobObjectGuard {
        pub fn new() -> Result<Self, String> {
            Ok(Self)
        }

        pub fn assign_process(&self, _child: &Child) -> Result<(), String> {
            Ok(())
        }
    }
}

struct RunningProcess {
    generation: u64,
    pid: u32,
    stdin: Arc<Mutex<Option<BufWriter<ChildStdin>>>>,
    child: Arc<Mutex<Option<Child>>>,
    _job_guard: Option<orphan_guard::JobObjectGuard>,
    intentional_stop: Arc<AtomicBool>,
}

struct SupervisorInner {
    state: LifecycleState,
    restart_count: u32,
    ready_since: Option<Instant>,
    data_dir: Option<String>,
    data_dir_mode: Option<String>,
    last_error: Option<String>,
    process: Option<RunningProcess>,
    active_tasks: ActiveTaskTracker,
}

pub type ReadySyncPayloadProvider = Arc<dyn Fn() -> Option<Value> + Send + Sync>;
pub type DataDirReadyCallback = Arc<dyn Fn(&Path) + Send + Sync>;

pub struct SidecarSupervisor {
    app: AppHandle,
    inner: Mutex<SupervisorInner>,
    pending: Arc<Mutex<HashMap<u64, PendingRequest>>>,
    logs: Arc<LogStore>,
    ready_sync_provider: Mutex<Option<ReadySyncPayloadProvider>>,
    data_dir_ready_callback: Mutex<Option<DataDirReadyCallback>>,
    next_request_id: AtomicU64,
    next_generation: AtomicU64,
    restart_epoch: AtomicU64,
    shutting_down: AtomicBool,
    close_confirmed: AtomicBool,
    lifecycle_op_lock: Mutex<()>,
}

impl SidecarSupervisor {
    pub fn new(app: AppHandle) -> Arc<Self> {
        Arc::new(Self {
            app,
            inner: Mutex::new(SupervisorInner {
                state: LifecycleState::Stopped,
                restart_count: 0,
                ready_since: None,
                data_dir: None,
                data_dir_mode: None,
                last_error: None,
                process: None,
                active_tasks: ActiveTaskTracker::default(),
            }),
            pending: Arc::new(Mutex::new(HashMap::new())),
            logs: Arc::new(LogStore::new()),
            ready_sync_provider: Mutex::new(None),
            data_dir_ready_callback: Mutex::new(None),
            next_request_id: AtomicU64::new(1),
            next_generation: AtomicU64::new(1),
            restart_epoch: AtomicU64::new(0),
            shutting_down: AtomicBool::new(false),
            close_confirmed: AtomicBool::new(false),
            lifecycle_op_lock: Mutex::new(()),
        })
    }

    pub fn set_ready_sync_provider(&self, provider: ReadySyncPayloadProvider) {
        let mut guard = self
            .ready_sync_provider
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        *guard = Some(provider);
    }

    pub fn set_data_dir_ready_callback(&self, callback: DataDirReadyCallback) {
        let mut guard = self
            .data_dir_ready_callback
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        *guard = Some(callback);
    }

    pub fn push_log_line(&self, line: String) {
        self.logs.push_line(line);
    }

    pub fn start_in_background(self: &Arc<Self>) {
        let sup = Arc::clone(self);
        thread::Builder::new()
            .name("chiffon-sidecar-boot".to_string())
            .spawn(move || {
                sup.boot_with_retries(false);
            })
            .ok();
    }

    pub fn lifecycle_snapshot(&self) -> LifecycleSnapshot {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        Self::snapshot_from_inner(&guard)
    }

    pub fn recent_logs(&self) -> Vec<String> {
        self.logs.recent_lines()
    }

    pub fn active_task_count(&self) -> usize {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.active_tasks.count()
    }

    pub fn is_close_confirmed(&self) -> bool {
        self.close_confirmed.load(Ordering::SeqCst)
    }

    pub fn mark_close_confirmed(&self) {
        self.close_confirmed.store(true, Ordering::SeqCst);
    }

    pub async fn call_frontend_rpc(
        self: &Arc<Self>,
        method: &str,
        params: Option<Value>,
    ) -> Result<Value, SidecarError> {
        if !is_allowed_frontend_rpc_method(method) {
            return Err(SidecarError::method_not_allowed(method));
        }
        self.call_internal_rpc(method, params.unwrap_or_else(|| json!({})))
            .await
    }

    /// Internal Rust-only RPC entry point bypassing the frontend method whitelist
    /// (used for `launch.prepare`, `launch.reportState`, and `launch.syncRunning`).
    pub async fn call_internal_rpc(
        self: &Arc<Self>,
        method: &str,
        params: Value,
    ) -> Result<Value, SidecarError> {
        {
            let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if guard.state != LifecycleState::Ready {
                return Err(SidecarError::not_ready(format!(
                    "Sidecar is currently in state {:?}",
                    guard.state
                )));
            }
        }
        let timeout = rpc_timeout_for_method(method);
        self.send_rpc(method, params, timeout).await
    }

    pub fn restart_blocking(self: &Arc<Self>) -> Result<LifecycleSnapshot, SidecarError> {
        if self.shutting_down.load(Ordering::SeqCst) {
            return Err(SidecarError::not_ready("Application is shutting down"));
        }
        self.restart_epoch.fetch_add(1, Ordering::SeqCst);
        let _op_guard = self
            .lifecycle_op_lock
            .lock()
            .unwrap_or_else(|e| e.into_inner());

        self.stop_current_process_gracefully(LifecycleState::Restarting);
        {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.restart_count = 0;
            guard.ready_since = None;
            guard.last_error = None;
            guard.active_tasks.clear();
        }
        self.emit_lifecycle();

        match self.spawn_and_handshake() {
            Ok(()) => Ok(self.lifecycle_snapshot()),
            Err(err) => {
                {
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    guard.state = LifecycleState::Crashed;
                    guard.last_error = Some(err.clone());
                    guard.active_tasks.clear();
                }
                self.emit_lifecycle();
                Err(SidecarError::crashed(err))
            }
        }
    }

    pub fn shutdown_graceful(&self) {
        self.shutting_down.store(true, Ordering::SeqCst);
        let _op_guard = self
            .lifecycle_op_lock
            .lock()
            .unwrap_or_else(|e| e.into_inner());
        self.stop_current_process_gracefully(LifecycleState::Stopped);
    }

    fn boot_with_retries(self: &Arc<Self>, is_restart_after_crash: bool) {
        let my_epoch = self.restart_epoch.load(Ordering::SeqCst);
        let _op_guard = self
            .lifecycle_op_lock
            .lock()
            .unwrap_or_else(|e| e.into_inner());

        if self.shutting_down.load(Ordering::SeqCst)
            || self.restart_epoch.load(Ordering::SeqCst) != my_epoch
        {
            return;
        }

        if !is_restart_after_crash {
            {
                let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                guard.state = LifecycleState::Starting;
                guard.last_error = None;
            }
            self.emit_lifecycle();
            match self.spawn_and_handshake() {
                Ok(()) => return,
                Err(err) => {
                    self.logs
                        .push_line(format!("[supervisor] Initial sidecar start failed: {err}"));
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    guard.last_error = Some(err);
                }
            }
        }

        loop {
            if self.shutting_down.load(Ordering::SeqCst)
                || self.restart_epoch.load(Ordering::SeqCst) != my_epoch
            {
                return;
            }
            let next_attempt = {
                let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                guard.restart_count = guard.restart_count.saturating_add(1);
                guard.restart_count
            };

            let Some(delay_ms) = compute_backoff_ms(next_attempt) else {
                {
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    guard.state = LifecycleState::Crashed;
                    guard.restart_count = MAX_AUTO_RESTARTS;
                    guard.ready_since = None;
                    guard.active_tasks.clear();
                }
                self.emit_lifecycle();
                return;
            };

            {
                let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                guard.state = LifecycleState::Restarting;
                guard.ready_since = None;
                guard.active_tasks.clear();
            }
            self.emit_lifecycle();
            self.logs.push_line(format!(
                "[supervisor] Scheduling sidecar restart attempt {next_attempt}/{MAX_AUTO_RESTARTS} in {delay_ms}ms"
            ));

            // Sleep in small increments so shutdown or manual restart cancels backoff promptly.
            let deadline = Instant::now() + Duration::from_millis(delay_ms);
            while Instant::now() < deadline {
                if self.shutting_down.load(Ordering::SeqCst)
                    || self.restart_epoch.load(Ordering::SeqCst) != my_epoch
                {
                    return;
                }
                thread::sleep(Duration::from_millis(50));
            }

            if self.shutting_down.load(Ordering::SeqCst)
                || self.restart_epoch.load(Ordering::SeqCst) != my_epoch
            {
                return;
            }

            match self.spawn_and_handshake() {
                Ok(()) => return,
                Err(err) => {
                    self.logs.push_line(format!(
                        "[supervisor] Restart attempt {next_attempt}/{MAX_AUTO_RESTARTS} failed: {err}"
                    ));
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    guard.last_error = Some(err);
                }
            }
        }
    }

    fn spawn_and_handshake(self: &Arc<Self>) -> Result<(), String> {
        let java_bin = resolve_java_executable();
        let lib_dir = resolve_sidecar_lib_dir()?;
        let classpath = lib_dir.join("*");

        let job_guard = orphan_guard::JobObjectGuard::new()?;

        let mut cmd = Command::new(&java_bin);
        cmd.arg("-Dhmcl.headless=true")
            .arg("-cp")
            .arg(&classpath)
            .arg(SIDECAR_MAIN_CLASS)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            use windows_sys::Win32::System::Threading::CREATE_NO_WINDOW;
            cmd.creation_flags(CREATE_NO_WINDOW);
        }

        let mut child = cmd.spawn().map_err(|e| {
            format!(
                "Failed to spawn Java sidecar ({}): {e}",
                java_bin.display()
            )
        })?;

        if let Err(e) = job_guard.assign_process(&child) {
            let _ = child.kill();
            let _ = child.wait();
            return Err(format!("Failed to attach sidecar to OS orphan guard: {e}"));
        }

        let pid = child.id();
        let stdin = child
            .stdin
            .take()
            .ok_or_else(|| "Failed to acquire sidecar stdin".to_string())?;
        let stdout = child
            .stdout
            .take()
            .ok_or_else(|| "Failed to acquire sidecar stdout".to_string())?;
        let stderr = child
            .stderr
            .take()
            .ok_or_else(|| "Failed to acquire sidecar stderr".to_string())?;

        let generation = self.next_generation.fetch_add(1, Ordering::SeqCst);
        let intentional_stop = Arc::new(AtomicBool::new(false));
        let stdin_arc = Arc::new(Mutex::new(Some(BufWriter::new(stdin))));
        let child_arc = Arc::new(Mutex::new(Some(child)));

        {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.process = Some(RunningProcess {
                generation,
                pid,
                stdin: Arc::clone(&stdin_arc),
                child: Arc::clone(&child_arc),
                _job_guard: Some(job_guard),
                intentional_stop: Arc::clone(&intentional_stop),
            });
            guard.active_tasks.clear();
        }

        // Dedicated stderr reader thread
        {
            let logs = Arc::clone(&self.logs);
            thread::Builder::new()
                .name(format!("chiffon-sidecar-stderr-{generation}"))
                .spawn(move || {
                    let reader = BufReader::new(stderr);
                    for line_res in reader.lines() {
                        match line_res {
                            Ok(line) => logs.push_line(line),
                            Err(_) => break,
                        }
                    }
                })
                .ok();
        }

        // Dedicated stdout NDJSON reader thread
        {
            let sup = Arc::clone(self);
            let intentional = Arc::clone(&intentional_stop);
            thread::Builder::new()
                .name(format!("chiffon-sidecar-stdout-{generation}"))
                .spawn(move || {
                    sup.stdout_reader_loop(generation, stdout, intentional);
                })
                .ok();
        }

        // Handshake: send `system.info` with 10s timeout
        let handshake_res = tauri::async_runtime::block_on(self.send_rpc(
            "system.info",
            json!({}),
            HANDSHAKE_TIMEOUT,
        ));

        match handshake_res {
            Ok(info) => {
                let data_dir = info
                    .get("data_dir")
                    .and_then(Value::as_str)
                    .map(|s| s.to_string());
                let data_dir_mode = info
                    .get("data_dir_mode")
                    .and_then(Value::as_str)
                    .map(|s| s.to_string());

                if let Some(ref dir) = data_dir {
                    let data_path = Path::new(dir);
                    self.logs.configure_data_dir(data_path);
                    self.configure_stage_asset_scope(data_path);
                    let cb = self
                        .data_dir_ready_callback
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .clone();
                    if let Some(callback) = cb {
                        callback(data_path);
                    }
                }

                // Replay any detached running games into the newly booted sidecar BEFORE advertising READY
                let sync_payload = {
                    let provider = self
                        .ready_sync_provider
                        .lock()
                        .unwrap_or_else(|e| e.into_inner())
                        .clone();
                    provider.and_then(|f| f())
                };
                if let Some(payload) = sync_payload {
                    if let Err(err) = tauri::async_runtime::block_on(self.send_rpc(
                        "launch.syncRunning",
                        payload,
                        HANDSHAKE_TIMEOUT,
                    )) {
                        self.logs.push_line(format!(
                            "[supervisor] Failed to replay running games via launch.syncRunning: [{}] {}",
                            err.code, err.message
                        ));
                    }
                }

                {
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    guard.state = LifecycleState::Ready;
                    guard.ready_since = Some(Instant::now());
                    guard.data_dir = data_dir;
                    guard.data_dir_mode = data_dir_mode;
                    guard.last_error = None;
                }
                self.emit_lifecycle();

                // Schedule 60s stability timer to clear restart_count once healthy continuously
                let sup_timer = Arc::clone(self);
                thread::Builder::new()
                    .name(format!("chiffon-sidecar-stable-{generation}"))
                    .spawn(move || {
                        let deadline = Instant::now() + STABLE_RESET_WINDOW;
                        while Instant::now() < deadline {
                            if sup_timer.shutting_down.load(Ordering::SeqCst) {
                                return;
                            }
                            let still_same = {
                                let guard =
                                    sup_timer.inner.lock().unwrap_or_else(|e| e.into_inner());
                                guard.state == LifecycleState::Ready
                                    && guard
                                        .process
                                        .as_ref()
                                        .map(|p| p.generation == generation)
                                        .unwrap_or(false)
                            };
                            if !still_same {
                                return;
                            }
                            thread::sleep(Duration::from_millis(500));
                        }
                        let mut changed = false;
                        {
                            let mut guard =
                                sup_timer.inner.lock().unwrap_or_else(|e| e.into_inner());
                            let same_ready = guard.state == LifecycleState::Ready
                                && guard
                                    .process
                                    .as_ref()
                                    .map(|p| p.generation == generation)
                                    .unwrap_or(false);
                            if same_ready && guard.restart_count > 0 {
                                guard.restart_count = 0;
                                changed = true;
                            }
                        }
                        if changed {
                            sup_timer.emit_lifecycle();
                        }
                    })
                    .ok();

                Ok(())
            }
            Err(err) => {
                // Tear down the failed child process cleanly without triggering recursive crash restart
                intentional_stop.store(true, Ordering::SeqCst);
                self.terminate_process_handle(stdin_arc, child_arc);
                {
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    if guard
                        .process
                        .as_ref()
                        .map(|p| p.generation == generation)
                        .unwrap_or(false)
                    {
                        guard.process = None;
                    }
                }
                Err(format!(
                    "Sidecar handshake (system.info) failed: [{}] {}",
                    err.code, err.message
                ))
            }
        }
    }

    async fn send_rpc(
        &self,
        method: &str,
        params: Value,
        timeout: Duration,
    ) -> Result<Value, SidecarError> {
        let req_id = self.next_request_id.fetch_add(1, Ordering::SeqCst);
        let stdin_arc = {
            let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            match guard.process.as_ref() {
                Some(p) => Arc::clone(&p.stdin),
                None => {
                    return Err(SidecarError::not_ready("Sidecar process is not running"));
                }
            }
        };

        let (tx, rx) = oneshot::channel();
        {
            let mut map = self.pending.lock().unwrap_or_else(|e| e.into_inner());
            map.insert(
                req_id,
                PendingRequest {
                    method: method.to_string(),
                    tx,
                },
            );
        }

        let payload = json!({
            "jsonrpc": "2.0",
            "id": req_id,
            "method": method,
            "params": params
        });
        let serialized = match serde_json::to_string(&payload) {
            Ok(s) => s,
            Err(e) => {
                let mut map = self.pending.lock().unwrap_or_else(|e| e.into_inner());
                map.remove(&req_id);
                return Err(SidecarError::io(
                    format!("Failed to serialize RPC request: {e}"),
                    false,
                ));
            }
        };

        let write_result = {
            let mut stdin_guard = stdin_arc.lock().unwrap_or_else(|e| e.into_inner());
            match stdin_guard.as_mut() {
                Some(writer) => writeln!(writer, "{serialized}").and_then(|_| writer.flush()),
                None => Err(std::io::Error::new(
                    std::io::ErrorKind::BrokenPipe,
                    "Sidecar stdin is closed",
                )),
            }
        };

        if let Err(e) = write_result {
            let mut map = self.pending.lock().unwrap_or_else(|e| e.into_inner());
            map.remove(&req_id);
            return Err(SidecarError::crashed(format!(
                "Failed writing RPC '{method}' to sidecar stdin: {e}"
            )));
        }

        match tokio::time::timeout(timeout, rx).await {
            Ok(Ok(result)) => result,
            Ok(Err(_)) => Err(SidecarError::crashed(
                "Sidecar connection dropped while awaiting RPC response",
            )),
            Err(_) => {
                let mut map = self.pending.lock().unwrap_or_else(|e| e.into_inner());
                map.remove(&req_id);
                Err(SidecarError::timeout(format!(
                    "RPC '{method}' timed out after {}ms",
                    timeout.as_millis()
                )))
            }
        }
    }

    fn stdout_reader_loop(
        self: Arc<Self>,
        generation: u64,
        stdout: std::process::ChildStdout,
        intentional_stop: Arc<AtomicBool>,
    ) {
        let reader = BufReader::new(stdout);
        for line_res in reader.lines() {
            let line = match line_res {
                Ok(l) => l,
                Err(e) => {
                    self.logs
                        .push_line(format!("[supervisor] stdout read error: {e}"));
                    break;
                }
            };
            if line.trim().is_empty() {
                continue;
            }
            match parse_ndjson_line(&line) {
                NdjsonMessage::Response { id, result } => {
                    let pending_req = {
                        let mut map = self.pending.lock().unwrap_or_else(|e| e.into_inner());
                        map.remove(&id)
                    };
                    if let Some(req) = pending_req {
                        if let Ok(ref ok_val) = result {
                            self.update_active_tasks_from_rpc_result(&req.method, ok_val);
                        }
                        let _ = req.tx.send(result);
                    }
                }
                NdjsonMessage::Notification { method, params } => {
                    self.handle_notification(&method, params);
                }
                NdjsonMessage::Malformed(reason) => {
                    self.logs
                        .push_line(format!("[supervisor] Ignoring malformed NDJSON: {reason}"));
                }
            }
        }

        // EOF reached on stdout
        let was_intentional =
            intentional_stop.load(Ordering::SeqCst) || self.shutting_down.load(Ordering::SeqCst);

        // Check whether this reader belongs to the currently active generation
        let is_current_generation = {
            let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard
                .process
                .as_ref()
                .map(|p| p.generation == generation)
                .unwrap_or(false)
        };

        if !is_current_generation {
            return;
        }

        // Fail every pending request immediately with SIDECAR_CRASHED (retryable=true)
        fail_all_pending(
            &self.pending,
            SidecarError::crashed("Java sidecar exited unexpectedly (stdout EOF)"),
        );

        if was_intentional {
            return;
        }

        // Reap crashed child and clear active process + tasks
        let exit_detail = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            let was_ready_since = guard.ready_since;
            if should_reset_restart_count(was_ready_since, Instant::now()) {
                guard.restart_count = 0;
            }
            guard.ready_since = None;
            guard.active_tasks.clear();
            let detail = if let Some(proc) = guard.process.take() {
                if let Some(mut ch) = proc.child.lock().unwrap_or_else(|e| e.into_inner()).take() {
                    match ch.wait() {
                        Ok(status) => format!("Sidecar exited unexpectedly ({status})"),
                        Err(e) => format!("Sidecar exited unexpectedly (wait error: {e})"),
                    }
                } else {
                    "Sidecar exited unexpectedly (stdout EOF)".to_string()
                }
            } else {
                "Sidecar exited unexpectedly (stdout EOF)".to_string()
            };
            guard.last_error = Some(detail.clone());
            detail
        };

        self.logs
            .push_line(format!("[supervisor] {exit_detail}"));

        // Kick off auto-restart loop on a fresh supervisor thread
        let sup = Arc::clone(&self);
        thread::Builder::new()
            .name(format!("chiffon-sidecar-restart-{generation}"))
            .spawn(move || {
                sup.boot_with_retries(true);
            })
            .ok();
    }

    fn update_active_tasks_from_rpc_result(&self, method: &str, result: &Value) {
        match method {
            "sync.apply" | "runtime.ensureJava" | "install.ensure" | "system.getState" => {
                let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                guard.active_tasks.apply_rpc_result(method, result);
            }
            _ => {}
        }
    }

    fn handle_notification(&self, method: &str, params: Value) {
        match method {
            "event.progress" => {
                if let Some(task_id) = params.get("task_id").and_then(Value::as_str) {
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    guard.active_tasks.on_progress(task_id);
                }
                let _ = self.app.emit(EVENT_PROGRESS, params);
            }
            "event.taskFinished" => {
                if let Some(task_id) = params.get("task_id").and_then(Value::as_str) {
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    guard.active_tasks.on_task_finished(task_id);
                }
                let _ = self.app.emit(EVENT_TASK_FINISHED, params);
            }
            "event.gameStateChanged" => {
                let _ = self.app.emit(EVENT_GAME_STATE_CHANGED, params);
            }
            other => {
                self.logs
                    .push_line(format!("[supervisor] Unhandled notification: {other}"));
            }
        }
    }

    fn stop_current_process_gracefully(&self, target_state: LifecycleState) {
        let proc_opt = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.state = target_state;
            guard.ready_since = None;
            guard.active_tasks.clear();
            guard.process.take()
        };
        self.emit_lifecycle();

        if let Some(proc) = proc_opt {
            proc.intentional_stop.store(true, Ordering::SeqCst);

            // Send system.shutdown and close stdin (also triggers EOF fallback)
            {
                let req_id = self.next_request_id.fetch_add(1, Ordering::SeqCst);
                let shutdown_req = json!({
                    "jsonrpc": "2.0",
                    "id": req_id,
                    "method": "system.shutdown",
                    "params": {}
                });
                let mut stdin_guard = proc.stdin.lock().unwrap_or_else(|e| e.into_inner());
                if let Some(mut writer) = stdin_guard.take() {
                    let _ = writeln!(writer, "{shutdown_req}");
                    let _ = writer.flush();
                    // Dropping `writer` closes the stdin pipe -> EOF
                }
            }

            fail_all_pending(
                &self.pending,
                SidecarError::crashed("Sidecar is shutting down or restarting"),
            );

            // Wait up to 4 seconds (exceeds Java sidecar's 3s graceful drain window)
            if let Some(mut child) = proc.child.lock().unwrap_or_else(|e| e.into_inner()).take() {
                let deadline = Instant::now() + GRACEFUL_SHUTDOWN_WAIT;
                let mut exited = false;
                while Instant::now() < deadline {
                    match child.try_wait() {
                        Ok(Some(_)) => {
                            exited = true;
                            break;
                        }
                        Ok(None) => thread::sleep(Duration::from_millis(50)),
                        Err(_) => {
                            exited = true;
                            break;
                        }
                    }
                }
                if !exited {
                    let _ = child.kill();
                    let _ = child.wait();
                }
            }
            // `_job_guard` drops here with `proc`, closing the Job Object handle cleanly
        } else {
            fail_all_pending(
                &self.pending,
                SidecarError::crashed("Sidecar stopped"),
            );
        }
    }

    fn terminate_process_handle(
        &self,
        stdin_arc: Arc<Mutex<Option<BufWriter<ChildStdin>>>>,
        child_arc: Arc<Mutex<Option<Child>>>,
    ) {
        {
            let mut stdin_guard = stdin_arc.lock().unwrap_or_else(|e| e.into_inner());
            let _ = stdin_guard.take();
        }
        if let Some(mut child) = child_arc.lock().unwrap_or_else(|e| e.into_inner()).take() {
            let _ = child.kill();
            let _ = child.wait();
        }
    }

    fn emit_lifecycle(&self) {
        let snap = self.lifecycle_snapshot();
        let _ = self.app.emit(EVENT_LIFECYCLE, snap);
    }

    fn configure_stage_asset_scope(&self, data_dir: &Path) {
        match normalize_stage_cache_dir(data_dir) {
            Ok(stages_dir) => {
                if let Err(err) = self
                    .app
                    .asset_protocol_scope()
                    .allow_directory(&stages_dir, true)
                {
                    self.logs.push_line(format!(
                        "[supervisor] Failed to allow assetProtocol scope for '{}': {err}",
                        stages_dir.display()
                    ));
                }
            }
            Err(err) => {
                self.logs.push_line(format!("[supervisor] {err}"));
            }
        }
    }

    fn snapshot_from_inner(guard: &SupervisorInner) -> LifecycleSnapshot {
        LifecycleSnapshot {
            state: guard.state,
            pid: guard.process.as_ref().map(|p| p.pid),
            restart_count: guard.restart_count,
            max_restarts: MAX_AUTO_RESTARTS,
            data_dir: guard.data_dir.clone(),
            data_dir_mode: guard.data_dir_mode.clone(),
            last_error: guard.last_error.clone(),
            active_task_count: guard.active_tasks.count(),
        }
    }
}

impl Drop for SidecarSupervisor {
    fn drop(&mut self) {
        self.shutdown_graceful();
    }
}

/// Strips the Windows extended-length verbatim path prefix (`\\?\` or `\\?\UNC\`)
/// so `asset_protocol_scope().allow_directory(...)` matches normal paths passed to
/// frontend `convertFileSrc(...)`.
pub fn strip_windows_verbatim_prefix_str(raw: &str) -> String {
    if let Some(rest) = raw.strip_prefix(r"\\?\") {
        if rest.len() >= 4 && rest[..4].eq_ignore_ascii_case(r"UNC\") {
            return format!(r"\\{}", &rest[4..]);
        }
        return rest.to_string();
    }
    raw.to_string()
}

/// Ensures `<data_dir>/cache/stages` exists and returns a normalized directory path
/// safe for registering with Tauri's `assetProtocol` scope on Windows and macOS.
pub fn normalize_stage_cache_dir(data_dir: &Path) -> Result<PathBuf, String> {
    let stages_dir = data_dir.join("cache").join("stages");
    fs::create_dir_all(&stages_dir).map_err(|e| {
        format!(
            "Failed to ensure stage cache directory '{}': {e}",
            stages_dir.display()
        )
    })?;
    let resolved = fs::canonicalize(&stages_dir).unwrap_or(stages_dir);
    Ok(PathBuf::from(strip_windows_verbatim_prefix_str(
        &resolved.to_string_lossy(),
    )))
}

pub fn resolve_java_executable() -> PathBuf {
    if let Ok(explicit) = env::var("CHIFFON_JAVA_BIN") {
        if !explicit.trim().is_empty() {
            return PathBuf::from(explicit);
        }
    }
    if let Ok(java_home) = env::var("JAVA_HOME") {
        if !java_home.trim().is_empty() {
            let bin = if cfg!(windows) {
                "bin/java.exe"
            } else {
                "bin/java"
            };
            let candidate = PathBuf::from(java_home).join(bin);
            if candidate.is_file() {
                return candidate;
            }
        }
    }
    PathBuf::from(if cfg!(windows) { "java.exe" } else { "java" })
}

pub fn resolve_sidecar_lib_dir() -> Result<PathBuf, String> {
    if let Ok(explicit) = env::var("CHIFFON_SIDECAR_LIB_DIR") {
        let dir = PathBuf::from(explicit);
        if dir.is_dir() {
            return Ok(dir);
        }
        return Err(format!(
            "CHIFFON_SIDECAR_LIB_DIR does not exist: {}",
            dir.display()
        ));
    }

    // Default development path: <repo>/sidecar/build/install/chiffon-sidecar/lib
    let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let dev_lib = manifest_dir
        .join("..")
        .join("..")
        .join("sidecar")
        .join("build")
        .join("install")
        .join("chiffon-sidecar")
        .join("lib");

    if dev_lib.is_dir() {
        return Ok(dev_lib);
    }

    // Fallback relative to current executable for portable/packaged runs
    if let Ok(exe) = env::current_exe() {
        if let Some(exe_dir) = exe.parent() {
            let bundled = exe_dir.join("sidecar").join("lib");
            if bundled.is_dir() {
                return Ok(bundled);
            }
        }
    }

    Err(format!(
        "Sidecar distribution lib directory not found at {}. Build sidecar first (`./gradlew installDist`) or set CHIFFON_SIDECAR_LIB_DIR.",
        dev_lib.display()
    ))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn backoff_schedule_and_stability_reset() {
        assert_eq!(compute_backoff_ms(0), None);
        assert_eq!(compute_backoff_ms(1), Some(500));
        assert_eq!(compute_backoff_ms(2), Some(1500));
        assert_eq!(compute_backoff_ms(3), Some(3000));
        assert_eq!(compute_backoff_ms(4), None);

        let base = Instant::now();
        assert!(!should_reset_restart_count(None, base));
        assert!(!should_reset_restart_count(
            Some(base),
            base + Duration::from_secs(59)
        ));
        assert!(should_reset_restart_count(
            Some(base),
            base + Duration::from_secs(60)
        ));
    }

    #[test]
    fn rpc_method_whitelist_blocks_shutdown_and_unknown_methods() {
        for allowed in [
            "system.ping",
            "system.info",
            "system.getState",
            "source.inspect",
            "source.trust",
            "source.refreshStage",
            "source.list",
            "source.remove",
            "sync.plan",
            "sync.apply",
            "sync.cancel",
            "sync.setOptionalSelections",
            "runtime.detectJava",
            "runtime.setCustomJava",
            "runtime.ensureJava",
            "install.ensure",
            "task.cancel",
            "status.queryServer",
        ] {
            assert!(
                is_allowed_frontend_rpc_method(allowed),
                "expected {allowed} to be allowed"
            );
        }

        assert_eq!(
            rpc_timeout_for_method("source.refreshStage"),
            Duration::from_secs(120)
        );
        assert_eq!(
            rpc_timeout_for_method("status.queryServer"),
            Duration::from_secs(10)
        );
        assert_eq!(
            rpc_timeout_for_method("system.ping"),
            Duration::from_secs(60)
        );

        for denied in [
            "system.shutdown",
            "auth.login",
            "auth.exchangeCode",
            "auth.deviceCode.start",
            "auth.deviceCode.poll",
            "auth.refresh",
            "launch.start",
            "launch.prepare",
            "launch.reportState",
            "launch.syncRunning",
            "runtime.install",
            "",
            "system.ping ",
        ] {
            assert!(
                !is_allowed_frontend_rpc_method(denied),
                "expected {denied} to be rejected"
            );
        }
    }

    #[test]
    fn ndjson_parser_splits_responses_errors_and_notifications() {
        let ok_line = r#"{"jsonrpc":"2.0","id":42,"result":{"pong":true}}"#;
        assert_eq!(
            parse_ndjson_line(ok_line),
            NdjsonMessage::Response {
                id: 42,
                result: Ok(json!({ "pong": true })),
            }
        );

        let err_line = r#"{"jsonrpc":"2.0","id":7,"error":{"code":-32051,"message":"Stage busy","data":{"code":"STAGE_BUSY","retryable":true,"details":{"stage_id":"smp"}}}}"#;
        assert_eq!(
            parse_ndjson_line(err_line),
            NdjsonMessage::Response {
                id: 7,
                result: Err(SidecarError {
                    code: "STAGE_BUSY".to_string(),
                    message: "Stage busy".to_string(),
                    retryable: true,
                    details: Some(json!({ "stage_id": "smp" })),
                }),
            }
        );

        let notif_line = r#"{"jsonrpc":"2.0","method":"event.progress","params":{"task_id":"sync-1","phase":"DOWNLOADING"}}"#;
        assert_eq!(
            parse_ndjson_line(notif_line),
            NdjsonMessage::Notification {
                method: "event.progress".to_string(),
                params: json!({ "task_id": "sync-1", "phase": "DOWNLOADING" }),
            }
        );

        match parse_ndjson_line("{not valid json") {
            NdjsonMessage::Malformed(_) => {}
            other => panic!("expected Malformed, got {other:?}"),
        }
    }

    #[test]
    fn fail_all_pending_delivers_sidecar_crashed_to_every_waiter() {
        let pending = Mutex::new(HashMap::new());
        let (tx1, mut rx1) = oneshot::channel();
        let (tx2, mut rx2) = oneshot::channel();
        {
            let mut map = pending.lock().unwrap();
            map.insert(
                1,
                PendingRequest {
                    method: "sync.plan".to_string(),
                    tx: tx1,
                },
            );
            map.insert(
                2,
                PendingRequest {
                    method: "system.ping".to_string(),
                    tx: tx2,
                },
            );
        }

        let failed = fail_all_pending(&pending, SidecarError::crashed("stdout EOF"));
        assert_eq!(failed, 2);
        assert!(pending.lock().unwrap().is_empty());

        let r1 = rx1.try_recv().unwrap().unwrap_err();
        let r2 = rx2.try_recv().unwrap().unwrap_err();
        assert_eq!(r1.code, "SIDECAR_CRASHED");
        assert!(r1.retryable);
        assert_eq!(r2.code, "SIDECAR_CRASHED");
        assert!(r2.retryable);
    }

    #[test]
    fn active_task_tracker_handles_fast_finish_reordering_and_state_sync() {
        let mut tracker = ActiveTaskTracker::default();
        // Task finishes before sync.apply response arrives
        tracker.on_task_finished("sync-fast");
        tracker.on_apply_accepted("sync-fast");
        assert_eq!(tracker.count(), 0);

        // Normal order
        tracker.on_apply_accepted("sync-1");
        tracker.on_apply_accepted("sync-2");
        assert_eq!(tracker.count(), 2);
        tracker.on_task_finished("sync-1");
        assert_eq!(tracker.count(), 1);

        // Authoritative sync from system.getState
        tracker.sync_from_state(&[json!({"task_id": "sync-a"}), json!({"task_id": "sync-b"})]);
        assert_eq!(tracker.count(), 2);
        tracker.clear();
        assert_eq!(tracker.count(), 0);
    }

    #[test]
    fn active_task_tracker_tracks_runtime_and_install_ensure_tasks() {
        let mut tracker = ActiveTaskTracker::default();

        // already_ready == true / already_installed == true must NOT increment count
        tracker.apply_rpc_result(
            "runtime.ensureJava",
            &json!({ "already_ready": true, "task_id": null }),
        );
        tracker.apply_rpc_result(
            "install.ensure",
            &json!({ "already_installed": true, "task_id": null }),
        );
        assert_eq!(tracker.count(), 0);

        // Async runtime.ensureJava & install.ensure tasks increment count
        tracker.apply_rpc_result(
            "runtime.ensureJava",
            &json!({ "already_ready": false, "task_id": "runtime-1" }),
        );
        tracker.apply_rpc_result(
            "install.ensure",
            &json!({ "already_installed": false, "task_id": "install-1" }),
        );
        tracker.apply_rpc_result("sync.apply", &json!({ "task_id": "sync-1" }));
        assert_eq!(tracker.count(), 3);

        // Fast finish reordering for runtime task
        tracker.on_task_finished("runtime-fast");
        tracker.apply_rpc_result(
            "runtime.ensureJava",
            &json!({ "already_ready": false, "task_id": "runtime-fast" }),
        );
        assert_eq!(tracker.count(), 3);

        // Finishing runtime & install decrements count
        tracker.on_task_finished("runtime-1");
        assert_eq!(tracker.count(), 2);
        tracker.on_task_finished("install-1");
        assert_eq!(tracker.count(), 1);

        // system.getState replaces active tasks across sync/runtime/install
        tracker.apply_rpc_result(
            "system.getState",
            &json!({
                "active_tasks": [
                    { "task_id": "runtime-2", "type": "runtime" },
                    { "task_id": "install-2", "type": "install" }
                ]
            }),
        );
        assert_eq!(tracker.count(), 2);

        // Restart / clear resets active_task_count to 0
        tracker.clear();
        assert_eq!(tracker.count(), 0);
    }

    #[test]
    fn log_store_caps_ring_buffer_and_rotates_file() {
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join(format!("chiffon-log-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();
        let log_path = dir.join("sidecar.log");

        // Trigger rotation with small limit (64 bytes)
        append_rotated_log_line(&log_path, &"a".repeat(80), 64).unwrap();
        append_rotated_log_line(&log_path, "after-rotate", 64).unwrap();
        assert!(dir.join("sidecar.log.1").is_file());
        let active_content = fs::read_to_string(&log_path).unwrap();
        assert!(active_content.contains("after-rotate"));

        // Ring buffer cap
        let store = LogStore::new();
        for i in 0..250 {
            store.push_line(format!("line-{i}"));
        }
        let lines = store.recent_lines();
        assert_eq!(lines.len(), STDERR_RING_CAPACITY);
        assert_eq!(lines.first().unwrap(), "line-50");
        assert_eq!(lines.last().unwrap(), "line-249");

        let _ = fs::remove_dir_all(&dir);
    }

    #[test]
    fn strip_windows_verbatim_prefix_handles_drive_and_unc_paths() {
        assert_eq!(
            strip_windows_verbatim_prefix_str(r"\\?\C:\Users\Player\Chiffon\data\cache\stages"),
            r"C:\Users\Player\Chiffon\data\cache\stages"
        );
        assert_eq!(
            strip_windows_verbatim_prefix_str(r"\\?\UNC\fileserver\share\data\cache\stages"),
            r"\\fileserver\share\data\cache\stages"
        );
        assert_eq!(
            strip_windows_verbatim_prefix_str(r"\\?\unc\fileserver\share\stages"),
            r"\\fileserver\share\stages"
        );
        assert_eq!(
            strip_windows_verbatim_prefix_str(r"C:\Users\Player\data\cache\stages"),
            r"C:\Users\Player\data\cache\stages"
        );
        assert_eq!(
            strip_windows_verbatim_prefix_str(
                "/Users/player/Library/Application Support/ChiffonLauncher/cache/stages"
            ),
            "/Users/player/Library/Application Support/ChiffonLauncher/cache/stages"
        );
    }

    #[test]
    fn normalize_stage_cache_dir_creates_dir_and_strips_verbatim_prefix() {
        let base = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join(format!("chiffon-stage-scope-test-{}", std::process::id()));
        let _ = fs::remove_dir_all(&base);

        let normalized = normalize_stage_cache_dir(&base)
            .expect("normalize_stage_cache_dir should create cache/stages");
        assert!(normalized.is_dir(), "cache/stages directory must exist");
        assert!(
            !normalized.to_string_lossy().starts_with(r"\\?\"),
            "normalized path must not retain Windows verbatim prefix: {}",
            normalized.display()
        );
        assert_eq!(
            normalized.file_name().and_then(|s| s.to_str()),
            Some("stages")
        );

        let _ = fs::remove_dir_all(&base);
    }

    #[cfg(windows)]
    #[test]
    fn windows_job_object_create_and_drop() {
        let guard = orphan_guard::JobObjectGuard::new()
            .expect("Windows Job Object with KILL_ON_JOB_CLOSE | BREAKAWAY_OK must succeed");
        drop(guard);
    }
}
