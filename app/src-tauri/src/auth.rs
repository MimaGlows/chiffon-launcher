use crate::game::utc_now_iso8601;
use crate::sidecar::{SidecarError, SidecarSupervisor};
use crate::vault;
use base64::{engine::general_purpose::URL_SAFE_NO_PAD, Engine};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use sha2::{Digest, Sha256};
use std::collections::HashMap;
use std::env;
use std::fs;
use std::io::{Read, Write};
use std::net::TcpListener;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex};
use std::thread;
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};
use tauri::{AppHandle, Emitter};
use tauri_plugin_opener::OpenerExt;
use url::Url;

pub const EVENT_AUTH_STATE_CHANGED: &str = "auth:state-changed";

const MSA_AUTHORIZE_ENDPOINT: &str =
    "https://login.microsoftonline.com/consumers/oauth2/v2.0/authorize";
const MSA_SCOPE: &str = "XboxLive.signin offline_access";
const PKCE_CALLBACK_TIMEOUT: Duration = Duration::from_secs(300);
const MC_TOKEN_REFRESH_MARGIN_SECS: u64 = 300;
const ACCOUNTS_SCHEMA_VERSION: u32 = 1;
const MAX_CALLBACK_HTTP_BYTES: usize = 8192;

const STATIC_SUCCESS_HTML: &str = concat!(
    "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">",
    "<title>Chiffon Launcher</title>",
    "<style>body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;",
    "background:#090c11;color:#e4e4e7;display:flex;align-items:center;justify-content:center;",
    "min-height:100vh;margin:0}.card{background:#111622;border:1px solid #272c3a;",
    "border-radius:12px;padding:28px 32px;max-width:420px;text-align:center}",
    "h1{font-size:18px;margin:0 0 10px;color:#fff}p{font-size:13px;color:#a1a1aa;margin:0}</style>",
    "</head><body><div class=\"card\"><h1>登录授权已收到</h1>",
    "<p>您可以安全关闭此浏览器标签页，返回 Chiffon Launcher。</p></div></body></html>"
);

const STATIC_ERROR_HTML: &str = concat!(
    "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">",
    "<title>Chiffon Launcher</title>",
    "<style>body{font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',sans-serif;",
    "background:#090c11;color:#e4e4e7;display:flex;align-items:center;justify-content:center;",
    "min-height:100vh;margin:0}.card{background:#111622;border:1px solid #3f2228;",
    "border-radius:12px;padding:28px 32px;max-width:420px;text-align:center}",
    "h1{font-size:18px;margin:0 0 10px;color:#fca5a5}p{font-size:13px;color:#a1a1aa;margin:0}</style>",
    "</head><body><div class=\"card\"><h1>授权未能完成</h1>",
    "<p>请关闭此页面并返回 Chiffon Launcher 查看详细提示。</p></div></body></html>"
);

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct AccountSummary {
    pub uuid: String,
    pub username: String,
    pub last_login_at: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct DeviceCodePrompt {
    pub user_code: String,
    pub verification_uri: String,
    pub expires_in: u64,
    pub message: Option<String>,
}

/// Sanitized authentication state exposed to the WebView frontend.
/// Strictly contains ZERO access tokens, refresh tokens, or device codes.
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct AuthStatus {
    pub configured: bool,
    pub logged_in: bool,
    pub login_in_progress: bool,
    pub login_mode: Option<String>,
    pub active_account: Option<AccountSummary>,
    pub device_code_prompt: Option<DeviceCodePrompt>,
    pub last_error: Option<SidecarError>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
struct AccountsFile {
    schema_version: u32,
    active_uuid: Option<String>,
    accounts: Vec<AccountSummary>,
}

impl Default for AccountsFile {
    fn default() -> Self {
        Self {
            schema_version: ACCOUNTS_SCHEMA_VERSION,
            active_uuid: None,
            accounts: Vec::new(),
        }
    }
}

/// In-memory only Minecraft access token cache (never serialized or written to disk).
#[derive(Debug, Clone)]
struct CachedMcToken {
    access_token: String,
    expires_at_unix: u64,
}

/// Internal auth payload assembled exclusively inside Rust for `launch.prepare`.
/// Intentionally does NOT implement `Serialize`.
#[derive(Debug, Clone)]
pub struct LaunchMsaAuth {
    pub uuid: String,
    pub username: String,
    pub access_token: String,
}

struct AuthInner {
    data_dir: Option<PathBuf>,
    accounts_file: AccountsFile,
    token_cache: HashMap<String, CachedMcToken>,
    active_login_cancel: Option<Arc<AtomicBool>>,
    login_mode: Option<String>,
    device_code_prompt: Option<DeviceCodePrompt>,
    last_error: Option<SidecarError>,
}

impl Default for AuthInner {
    fn default() -> Self {
        Self {
            data_dir: None,
            accounts_file: AccountsFile::default(),
            token_cache: HashMap::new(),
            active_login_cancel: None,
            login_mode: None,
            device_code_prompt: None,
            last_error: None,
        }
    }
}

/// Manages Microsoft OAuth client ID resolution, non-sensitive account metadata (`accounts.json`),
/// OS credential vault persistence (`vault.rs`), in-memory Minecraft access token caching,
/// one-shot loopback PKCE callback listening, and Device Code fallback polling.
pub struct AuthManager {
    inner: Mutex<AuthInner>,
    refresh_lock: tokio::sync::Mutex<()>,
}

/// Validates standard canonical GUID format (`8-4-4-4-12` hex characters).
pub fn is_valid_guid(raw: &str) -> bool {
    let trimmed = raw.trim();
    if trimmed.len() != 36 {
        return false;
    }
    trimmed.as_bytes().iter().enumerate().all(|(idx, &b)| {
        if matches!(idx, 8 | 13 | 18 | 23) {
            b == b'-'
        } else {
            b.is_ascii_hexdigit()
        }
    })
}

/// Resolves Microsoft OAuth Client ID with runtime env priority over compile-time `option_env!`.
/// Missing or malformed values do not error; they return `None` (`configured = false`).
pub fn resolve_client_id() -> Option<String> {
    resolve_client_id_from(
        env::var("CHIFFON_MSA_CLIENT_ID").ok().as_deref(),
        option_env!("CHIFFON_MSA_CLIENT_ID"),
    )
}

pub fn resolve_client_id_from(
    runtime_env: Option<&str>,
    compile_time_env: Option<&str>,
) -> Option<String> {
    if let Some(raw) = runtime_env.map(str::trim).filter(|s| !s.is_empty()) {
        if is_valid_guid(raw) {
            return Some(raw.to_string());
        }
        return None;
    }
    if let Some(raw) = compile_time_env.map(str::trim).filter(|s| !s.is_empty()) {
        if is_valid_guid(raw) {
            return Some(raw.to_string());
        }
    }
    None
}

/// Computes RFC 7636 PKCE S256 code_challenge = BASE64URL-ENCODE(SHA256(ASCII(code_verifier))).
pub fn compute_pkce_s256_challenge(code_verifier: &str) -> String {
    let digest = Sha256::digest(code_verifier.as_bytes());
    URL_SAFE_NO_PAD.encode(digest)
}

fn generate_random_base64url(num_bytes: usize) -> Result<String, SidecarError> {
    let mut buf = vec![0u8; num_bytes];
    getrandom::fill(&mut buf).map_err(|e| SidecarError {
        code: "AUTH_PROVIDER_ERROR".to_string(),
        message: format!("OS CSPRNG failed while generating OAuth PKCE parameters: {e}"),
        retryable: false,
        details: None,
    })?;
    Ok(URL_SAFE_NO_PAD.encode(&buf))
}

fn constant_time_eq(a: &str, b: &str) -> bool {
    let ab = a.as_bytes();
    let bb = b.as_bytes();
    if ab.len() != bb.len() {
        return false;
    }
    let mut diff: u8 = 0;
    for (&x, &y) in ab.iter().zip(bb.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

fn unix_now_secs() -> u64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

fn auth_err(code: &str, message: impl Into<String>, retryable: bool) -> SidecarError {
    SidecarError {
        code: code.to_string(),
        message: message.into(),
        retryable,
        details: None,
    }
}

#[derive(Debug, PartialEq, Eq)]
pub enum LoopbackCallbackOutcome {
    Code(String),
    Cancelled,
    Timeout,
    StateMismatch,
    OAuthError { error: String },
}

/// Runs a one-shot loopback HTTP callback listener on an already-bound `127.0.0.1:<port>` listener.
///
/// - Ignores `/favicon.ico` and non-`/callback` requests (responding 404 and continuing).
/// - Validates `state` in constant time; rejects mismatch with `StateMismatch`.
/// - Always serves purely static HTML (never reflects any query parameters or user input).
/// - Supports cancellation via `cancel_flag` and bounded timeout.
pub fn wait_for_loopback_callback(
    listener: TcpListener,
    expected_state: &str,
    timeout: Duration,
    cancel_flag: &AtomicBool,
) -> Result<LoopbackCallbackOutcome, String> {
    listener
        .set_nonblocking(true)
        .map_err(|e| format!("Failed to configure loopback listener nonblocking: {e}"))?;

    let deadline = Instant::now() + timeout;
    while Instant::now() < deadline {
        if cancel_flag.load(Ordering::SeqCst) {
            return Ok(LoopbackCallbackOutcome::Cancelled);
        }

        match listener.accept() {
            Ok((mut stream, _addr)) => {
                let _ = stream.set_nonblocking(false);
                let _ = stream.set_read_timeout(Some(Duration::from_secs(2)));
                let _ = stream.set_write_timeout(Some(Duration::from_secs(2)));

                let request_line = read_http_request_line(&mut stream);
                let Some(target) = extract_http_target(request_line.as_deref()) else {
                    write_static_http_response(&mut stream, "400 Bad Request", STATIC_ERROR_HTML);
                    continue;
                };

                let parsed = match Url::parse(&format!("http://127.0.0.1{target}")) {
                    Ok(u) => u,
                    Err(_) => {
                        write_static_http_response(
                            &mut stream,
                            "400 Bad Request",
                            STATIC_ERROR_HTML,
                        );
                        continue;
                    }
                };

                let path = parsed.path();
                if path == "/favicon.ico" {
                    write_static_http_response(
                        &mut stream,
                        "404 Not Found",
                        "<!DOCTYPE html><html><body>Not Found</body></html>",
                    );
                    continue;
                }
                if path != "/callback" {
                    write_static_http_response(
                        &mut stream,
                        "404 Not Found",
                        "<!DOCTYPE html><html><body>Not Found</body></html>",
                    );
                    continue;
                }

                let mut query_state: Option<String> = None;
                let mut query_code: Option<String> = None;
                let mut query_error: Option<String> = None;
                for (k, v) in parsed.query_pairs() {
                    match k.as_ref() {
                        "state" => query_state = Some(v.into_owned()),
                        "code" => query_code = Some(v.into_owned()),
                        "error" => query_error = Some(v.into_owned()),
                        _ => {}
                    }
                }

                let state_ok = query_state
                    .as_deref()
                    .map(|s| constant_time_eq(s, expected_state))
                    .unwrap_or(false);
                if !state_ok {
                    write_static_http_response(
                        &mut stream,
                        "400 Bad Request",
                        STATIC_ERROR_HTML,
                    );
                    return Ok(LoopbackCallbackOutcome::StateMismatch);
                }

                if let Some(err_code) = query_error.filter(|s| !s.trim().is_empty()) {
                    write_static_http_response(&mut stream, "200 OK", STATIC_ERROR_HTML);
                    if err_code == "access_denied" {
                        return Ok(LoopbackCallbackOutcome::Cancelled);
                    }
                    return Ok(LoopbackCallbackOutcome::OAuthError { error: err_code });
                }

                if let Some(code) = query_code.filter(|s| !s.trim().is_empty()) {
                    write_static_http_response(&mut stream, "200 OK", STATIC_SUCCESS_HTML);
                    return Ok(LoopbackCallbackOutcome::Code(code));
                }

                write_static_http_response(&mut stream, "400 Bad Request", STATIC_ERROR_HTML);
                return Ok(LoopbackCallbackOutcome::OAuthError {
                    error: "missing_code".to_string(),
                });
            }
            Err(e) if e.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(40));
            }
            Err(e) => {
                return Err(format!("Loopback callback accept failed: {e}"));
            }
        }
    }

    Ok(LoopbackCallbackOutcome::Timeout)
}

fn read_http_request_line(stream: &mut impl Read) -> Option<String> {
    let mut buf = Vec::with_capacity(512);
    let mut chunk = [0u8; 512];
    while buf.len() < MAX_CALLBACK_HTTP_BYTES {
        match stream.read(&mut chunk) {
            Ok(0) => break,
            Ok(n) => {
                buf.extend_from_slice(&chunk[..n]);
                if buf.windows(2).any(|w| w == b"\r\n") || buf.contains(&b'\n') {
                    break;
                }
            }
            Err(_) => break,
        }
    }
    let text = String::from_utf8_lossy(&buf);
    text.lines().next().map(|l| l.trim().to_string())
}

fn extract_http_target(request_line: Option<&str>) -> Option<&str> {
    let line = request_line?;
    let mut parts = line.split_whitespace();
    let method = parts.next()?;
    let target = parts.next()?;
    if method != "GET" || !target.starts_with('/') {
        return None;
    }
    Some(target)
}

fn write_static_http_response(stream: &mut impl Write, status: &str, body: &str) {
    let resp = format!(
        "HTTP/1.1 {status}\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: {}\r\nCache-Control: no-store\r\nX-Content-Type-Options: nosniff\r\nConnection: close\r\n\r\n{body}",
        body.len()
    );
    let _ = stream.write_all(resp.as_bytes());
    let _ = stream.flush();
}

struct ParsedSession {
    uuid: String,
    username: String,
    mc_access_token: String,
    mc_expires_in: u64,
    refresh_token: String,
}

fn parse_sidecar_auth_session(val: &Value) -> Result<ParsedSession, SidecarError> {
    let uuid = val
        .get("uuid")
        .and_then(Value::as_str)
        .ok_or_else(|| auth_err("AUTH_PROVIDER_ERROR", "Auth response missing 'uuid'", false))?;
    let normalized_uuid = vault::normalize_uuid(uuid)?;
    let username = val
        .get("username")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| auth_err("AUTH_PROVIDER_ERROR", "Auth response missing 'username'", false))?
        .to_string();
    let mc_access_token = val
        .get("mc_access_token")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            auth_err(
                "AUTH_PROVIDER_ERROR",
                "Auth response missing 'mc_access_token'",
                false,
            )
        })?
        .to_string();
    let mc_expires_in = val
        .get("mc_expires_in")
        .and_then(Value::as_u64)
        .filter(|&v| v > 0)
        .unwrap_or(86_400);
    let refresh_token = val
        .get("refresh_token")
        .and_then(Value::as_str)
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .ok_or_else(|| {
            auth_err(
                "AUTH_PROVIDER_ERROR",
                "Auth response missing 'refresh_token'",
                false,
            )
        })?
        .to_string();

    Ok(ParsedSession {
        uuid: normalized_uuid,
        username,
        mc_access_token,
        mc_expires_in,
        refresh_token,
    })
}

fn load_accounts_file(data_dir: &Path) -> AccountsFile {
    let path = data_dir.join("accounts.json");
    let raw = match fs::read_to_string(&path) {
        Ok(s) => s,
        Err(_) => return AccountsFile::default(),
    };
    match serde_json::from_str::<AccountsFile>(&raw) {
        Ok(parsed) if parsed.schema_version == ACCOUNTS_SCHEMA_VERSION => parsed,
        _ => AccountsFile::default(),
    }
}

fn save_accounts_file_atomic(data_dir: &Path, accounts: &AccountsFile) -> Result<(), SidecarError> {
    fs::create_dir_all(data_dir).map_err(|e| {
        auth_err(
            "IO_ERROR",
            format!("Failed to ensure data directory for accounts.json: {e}"),
            false,
        )
    })?;
    let serialized = serde_json::to_string_pretty(accounts).map_err(|e| {
        auth_err(
            "IO_ERROR",
            format!("Failed to serialize accounts.json: {e}"),
            false,
        )
    })?;

    let target = data_dir.join("accounts.json");
    let nonce = SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .unwrap_or_default()
        .as_nanos();
    let tmp = data_dir.join(format!(".accounts.{}.{nonce}.tmp", std::process::id()));

    {
        let mut f = fs::File::create(&tmp).map_err(|e| {
            auth_err(
                "IO_ERROR",
                format!("Failed to create temporary accounts.json: {e}"),
                false,
            )
        })?;
        f.write_all(serialized.as_bytes())
            .and_then(|_| f.sync_all())
            .map_err(|e| {
                let _ = fs::remove_file(&tmp);
                auth_err(
                    "IO_ERROR",
                    format!("Failed to write temporary accounts.json: {e}"),
                    false,
                )
            })?;
    }

    if let Err(first_err) = fs::rename(&tmp, &target) {
        if target.exists() {
            let _ = fs::remove_file(&target);
        }
        if let Err(second_err) = fs::rename(&tmp, &target) {
            let _ = fs::remove_file(&tmp);
            return Err(auth_err(
                "IO_ERROR",
                format!("Failed to atomically replace accounts.json: {first_err} / {second_err}"),
                false,
            ));
        }
    }
    Ok(())
}

impl AuthManager {
    pub fn new() -> Arc<Self> {
        Arc::new(Self {
            inner: Mutex::new(AuthInner::default()),
            refresh_lock: tokio::sync::Mutex::new(()),
        })
    }

    /// Configures `<data_dir>` after the sidecar handshake supplies it, loading only
    /// non-sensitive metadata from `<data_dir>/accounts.json` with zero network traffic.
    pub fn configure_data_dir(&self, app: &AppHandle, data_dir: &Path) {
        let loaded = load_accounts_file(data_dir);
        let status = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            let dir_changed = guard.data_dir.as_deref() != Some(data_dir);
            guard.data_dir = Some(data_dir.to_path_buf());
            if dir_changed || guard.accounts_file.accounts.is_empty() {
                guard.accounts_file = loaded;
            }
            Self::status_from_inner(&guard)
        };
        let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status);
    }

    pub fn get_status(&self) -> AuthStatus {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        Self::status_from_inner(&guard)
    }

    /// Interactive Microsoft OAuth 2.0 Authorization Code + PKCE (`S256`) login over
    /// a one-shot `127.0.0.1:0` loopback callback listener.
    pub async fn login_pkce(
        self: &Arc<Self>,
        app: &AppHandle,
        supervisor: &Arc<SidecarSupervisor>,
    ) -> Result<AuthStatus, SidecarError> {
        let client_id = self.require_client_id()?;
        let data_dir = self.require_data_dir()?;

        let state = generate_random_base64url(32)?;
        let code_verifier = generate_random_base64url(48)?;
        let code_challenge = compute_pkce_s256_challenge(&code_verifier);

        let listener = TcpListener::bind("127.0.0.1:0").map_err(|e| {
            auth_err(
                "AUTH_PROVIDER_ERROR",
                format!("Failed to bind local loopback callback port: {e}"),
                true,
            )
        })?;
        let port = listener
            .local_addr()
            .map_err(|e| {
                auth_err(
                    "AUTH_PROVIDER_ERROR",
                    format!("Failed to inspect loopback listener address: {e}"),
                    false,
                )
            })?
            .port();
        let redirect_uri = format!("http://127.0.0.1:{port}/callback");

        let mut authorize_url = Url::parse(MSA_AUTHORIZE_ENDPOINT).map_err(|e| {
            auth_err(
                "AUTH_PROVIDER_ERROR",
                format!("Invalid MSA authorize URL: {e}"),
                false,
            )
        })?;
        authorize_url
            .query_pairs_mut()
            .append_pair("client_id", &client_id)
            .append_pair("response_type", "code")
            .append_pair("redirect_uri", &redirect_uri)
            .append_pair("response_mode", "query")
            .append_pair("scope", MSA_SCOPE)
            .append_pair("state", &state)
            .append_pair("code_challenge", &code_challenge)
            .append_pair("code_challenge_method", "S256")
            .append_pair("prompt", "select_account");

        let cancel_flag = self.begin_login(app, "pkce", None)?;

        if let Err(e) = app
            .opener()
            .open_url(authorize_url.as_str(), None::<&str>)
        {
            let err = auth_err(
                "AUTH_PROVIDER_ERROR",
                format!("Failed to open system browser for Microsoft sign-in: {e}"),
                false,
            );
            self.finish_login_failure(app, err.clone());
            return Err(err);
        }

        let expected_state = state.clone();
        let cancel_for_wait = Arc::clone(&cancel_flag);
        let wait_res = tauri::async_runtime::spawn_blocking(move || {
            wait_for_loopback_callback(
                listener,
                &expected_state,
                PKCE_CALLBACK_TIMEOUT,
                &cancel_for_wait,
            )
        })
        .await
        .map_err(|e| {
            auth_err(
                "AUTH_PROVIDER_ERROR",
                format!("Loopback listener task failed: {e}"),
                true,
            )
        });

        let code = match wait_res {
            Ok(Ok(LoopbackCallbackOutcome::Code(c))) => c,
            Ok(Ok(LoopbackCallbackOutcome::Cancelled)) => {
                let err = auth_err("AUTH_CANCELLED", "Microsoft sign-in was cancelled", false);
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
            Ok(Ok(LoopbackCallbackOutcome::Timeout)) => {
                let err = auth_err(
                    "AUTH_TIMEOUT",
                    "Microsoft sign-in timed out after 5 minutes waiting for browser callback",
                    true,
                );
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
            Ok(Ok(LoopbackCallbackOutcome::StateMismatch)) => {
                let err = auth_err(
                    "AUTH_STATE_MISMATCH",
                    "OAuth callback state did not match; login aborted for security",
                    false,
                );
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
            Ok(Ok(LoopbackCallbackOutcome::OAuthError { error })) => {
                let err = auth_err(
                    "AUTH_PROVIDER_ERROR",
                    format!("Microsoft sign-in returned OAuth error '{error}'"),
                    false,
                );
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
            Ok(Err(msg)) => {
                let err = auth_err("AUTH_PROVIDER_ERROR", msg, true);
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
            Err(err) => {
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
        };

        if cancel_flag.load(Ordering::SeqCst) {
            let err = auth_err("AUTH_CANCELLED", "Microsoft sign-in was cancelled", false);
            self.finish_login_failure(app, err.clone());
            return Err(err);
        }

        let rpc_res = supervisor
            .call_internal_rpc(
                "auth.exchangeCode",
                json!({
                    "client_id": client_id,
                    "code": code,
                    "redirect_uri": redirect_uri,
                    "code_verifier": code_verifier,
                }),
            )
            .await;

        let raw_session = match rpc_res {
            Ok(val) => val,
            Err(err) => {
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
        };

        let parsed = match parse_sidecar_auth_session(&raw_session) {
            Ok(s) => s,
            Err(err) => {
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
        };

        if let Err(err) = self.commit_authenticated_session(app, &data_dir, parsed) {
            self.finish_login_failure(app, err.clone());
            return Err(err);
        }

        Ok(self.get_status())
    }

    /// Starts Microsoft OAuth 2.0 Device Code fallback login.
    /// Keeps `device_code` strictly in Rust memory, returns `{ user_code, verification_uri, expires_in, message }`
    /// to the frontend, and spawns a background polling loop that pushes `auth:state-changed` on completion.
    pub async fn login_device_code(
        self: &Arc<Self>,
        app: &AppHandle,
        supervisor: &Arc<SidecarSupervisor>,
    ) -> Result<DeviceCodePrompt, SidecarError> {
        let client_id = self.require_client_id()?;
        let data_dir = self.require_data_dir()?;

        let cancel_flag = self.begin_login(app, "device_code", None)?;

        let started = match supervisor
            .call_internal_rpc("auth.deviceCode.start", json!({ "client_id": client_id }))
            .await
        {
            Ok(val) => val,
            Err(err) => {
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
        };

        let device_code = started
            .get("device_code")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .ok_or_else(|| {
                auth_err(
                    "AUTH_PROVIDER_ERROR",
                    "Device code start response missing 'device_code'",
                    false,
                )
            });
        let device_code = match device_code {
            Ok(v) => v.to_string(),
            Err(err) => {
                self.finish_login_failure(app, err.clone());
                return Err(err);
            }
        };

        let user_code = started
            .get("user_code")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let verification_uri = started
            .get("verification_uri")
            .and_then(Value::as_str)
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .map(str::to_string);
        let (Some(user_code), Some(verification_uri)) = (user_code, verification_uri) else {
            let err = auth_err(
                "AUTH_PROVIDER_ERROR",
                "Device code start response missing 'user_code' or 'verification_uri'",
                false,
            );
            self.finish_login_failure(app, err.clone());
            return Err(err);
        };

        let expires_in = started
            .get("expires_in")
            .and_then(Value::as_u64)
            .filter(|&v| v > 0)
            .unwrap_or(900);
        let initial_interval = started
            .get("interval")
            .and_then(Value::as_u64)
            .filter(|&v| v > 0)
            .unwrap_or(5);
        let message = started
            .get("message")
            .and_then(Value::as_str)
            .map(str::to_string);

        let prompt = DeviceCodePrompt {
            user_code,
            verification_uri,
            expires_in,
            message,
        };

        {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.device_code_prompt = Some(prompt.clone());
            let status = Self::status_from_inner(&guard);
            drop(guard);
            let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status);
        }

        // Background device-code polling loop
        let auth_mgr = Arc::clone(self);
        let sup = Arc::clone(supervisor);
        let app_handle = app.clone();
        tauri::async_runtime::spawn(async move {
            let deadline = Instant::now() + Duration::from_secs(expires_in);
            let mut interval_secs = initial_interval;

            loop {
                if cancel_flag.load(Ordering::SeqCst) {
                    auth_mgr.finish_login_cancelled(&app_handle);
                    return;
                }
                if Instant::now() >= deadline {
                    auth_mgr.finish_login_failure(
                        &app_handle,
                        auth_err(
                            "AUTH_TIMEOUT",
                            "Device code login expired before authorization completed",
                            true,
                        ),
                    );
                    return;
                }

                // Interruptible sleep in 100ms increments
                let sleep_until =
                    (Instant::now() + Duration::from_secs(interval_secs)).min(deadline);
                while Instant::now() < sleep_until {
                    if cancel_flag.load(Ordering::SeqCst) {
                        auth_mgr.finish_login_cancelled(&app_handle);
                        return;
                    }
                    tokio::time::sleep(Duration::from_millis(100)).await;
                }

                if cancel_flag.load(Ordering::SeqCst) {
                    auth_mgr.finish_login_cancelled(&app_handle);
                    return;
                }

                let poll_res = sup
                    .call_internal_rpc(
                        "auth.deviceCode.poll",
                        json!({
                            "client_id": client_id,
                            "device_code": device_code,
                        }),
                    )
                    .await;

                match poll_res {
                    Ok(val) => {
                        let status_str = val
                            .get("status")
                            .and_then(Value::as_str)
                            .unwrap_or("UNKNOWN");
                        match status_str {
                            "PENDING" => continue,
                            "SLOW_DOWN" => {
                                interval_secs = interval_secs.saturating_add(5);
                                continue;
                            }
                            "EXPIRED" => {
                                auth_mgr.finish_login_failure(
                                    &app_handle,
                                    auth_err(
                                        "AUTH_TIMEOUT",
                                        "Device code expired before sign-in completed",
                                        true,
                                    ),
                                );
                                return;
                            }
                            "DECLINED" => {
                                auth_mgr.finish_login_failure(
                                    &app_handle,
                                    auth_err(
                                        "AUTH_CANCELLED",
                                        "Microsoft sign-in request was declined",
                                        false,
                                    ),
                                );
                                return;
                            }
                            "SUCCESS" => {
                                let Some(acct_val) = val.get("account") else {
                                    auth_mgr.finish_login_failure(
                                        &app_handle,
                                        auth_err(
                                            "AUTH_PROVIDER_ERROR",
                                            "Device code SUCCESS response missing 'account'",
                                            false,
                                        ),
                                    );
                                    return;
                                };
                                match parse_sidecar_auth_session(acct_val) {
                                    Ok(session) => {
                                        if let Err(err) = auth_mgr.commit_authenticated_session(
                                            &app_handle,
                                            &data_dir,
                                            session,
                                        ) {
                                            auth_mgr.finish_login_failure(&app_handle, err);
                                        }
                                    }
                                    Err(err) => auth_mgr.finish_login_failure(&app_handle, err),
                                }
                                return;
                            }
                            other => {
                                auth_mgr.finish_login_failure(
                                    &app_handle,
                                    auth_err(
                                        "AUTH_PROVIDER_ERROR",
                                        format!("Unexpected device code poll status '{other}'"),
                                        false,
                                    ),
                                );
                                return;
                            }
                        }
                    }
                    Err(err) => {
                        auth_mgr.finish_login_failure(&app_handle, err);
                        return;
                    }
                }
            }
        });

        Ok(prompt)
    }

    /// Cancels any active PKCE or Device Code login flow.
    pub fn cancel_login(&self, app: &AppHandle) -> AuthStatus {
        let status = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(flag) = guard.active_login_cancel.take() {
                flag.store(true, Ordering::SeqCst);
            }
            guard.login_mode = None;
            guard.device_code_prompt = None;
            Self::status_from_inner(&guard)
        };
        let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status.clone());
        status
    }

    /// Logs out the current Microsoft account: deletes refresh token from OS vault,
    /// clears in-memory Minecraft access token, and updates `<data_dir>/accounts.json`.
    pub fn logout(&self, app: &AppHandle) -> Result<AuthStatus, SidecarError> {
        let (data_dir, active_uuid) = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(flag) = guard.active_login_cancel.take() {
                flag.store(true, Ordering::SeqCst);
            }
            guard.login_mode = None;
            guard.device_code_prompt = None;
            guard.last_error = None;
            let active = guard.accounts_file.active_uuid.clone();
            (guard.data_dir.clone(), active)
        };

        if let (Some(dir), Some(uuid)) = (data_dir.as_ref(), active_uuid.as_deref()) {
            vault::delete_refresh_token(dir, uuid)?;
        }

        let status = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(uuid) = active_uuid.as_deref() {
                guard.token_cache.remove(uuid);
                guard.accounts_file.accounts.retain(|a| a.uuid != uuid);
            }
            guard.accounts_file.active_uuid = None;
            if let Some(dir) = guard.data_dir.clone() {
                save_accounts_file_atomic(&dir, &guard.accounts_file)?;
            }
            Self::status_from_inner(&guard)
        };

        let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status.clone());
        Ok(status)
    }

    /// Resolves valid `mode: "msa"` launch credentials for `game_launch`.
    /// Uses cached in-memory `mc_access_token` when > 5 minutes remain; otherwise
    /// silently refreshes via OS vault `refresh_token` + internal `auth.refresh`,
    /// saving any rotated `refresh_token` back to the OS vault.
    pub async fn resolve_launch_auth(
        &self,
        app: &AppHandle,
        supervisor: &Arc<SidecarSupervisor>,
    ) -> Result<LaunchMsaAuth, SidecarError> {
        let _refresh_guard = self.refresh_lock.lock().await;

        let (data_dir, account, cached) = {
            let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            let Some(active_uuid) = guard.accounts_file.active_uuid.as_deref() else {
                return Err(auth_err(
                    "AUTH_NOT_LOGGED_IN",
                    "Please sign in with a Microsoft account before launching the game",
                    false,
                ));
            };
            let Some(acct) = guard
                .accounts_file
                .accounts
                .iter()
                .find(|a| a.uuid == active_uuid)
                .cloned()
            else {
                return Err(auth_err(
                    "AUTH_NOT_LOGGED_IN",
                    "Active Microsoft account metadata not found; please sign in again",
                    false,
                ));
            };
            let cached = guard.token_cache.get(&acct.uuid).cloned();
            (guard.data_dir.clone(), acct, cached)
        };

        let now = unix_now_secs();
        if let Some(token) = cached {
            if token.expires_at_unix > now.saturating_add(MC_TOKEN_REFRESH_MARGIN_SECS) {
                return Ok(LaunchMsaAuth {
                    uuid: account.uuid,
                    username: account.username,
                    access_token: token.access_token,
                });
            }
        }

        let data_dir = data_dir.ok_or_else(|| {
            SidecarError::not_ready("Sidecar data directory is not yet initialized")
        })?;
        let client_id = self.require_client_id()?;

        let refresh_token = vault::load_refresh_token(&data_dir, &account.uuid)?.ok_or_else(|| {
            let err = auth_err(
                "AUTH_TOKEN_REFRESH_FAILED",
                "Saved Microsoft credential not found in OS vault; please sign in again",
                false,
            );
            self.record_error(app, err.clone());
            err
        })?;

        let raw_refreshed = match supervisor
            .call_internal_rpc(
                "auth.refresh",
                json!({
                    "client_id": client_id,
                    "refresh_token": refresh_token,
                }),
            )
            .await
        {
            Ok(v) => v,
            Err(err) => {
                if err.code == "AUTH_TOKEN_REFRESH_FAILED" {
                    let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
                    guard.token_cache.remove(&account.uuid);
                    guard.last_error = Some(err.clone());
                    let status = Self::status_from_inner(&guard);
                    drop(guard);
                    let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status);
                } else {
                    self.record_error(app, err.clone());
                }
                return Err(err);
            }
        };

        let parsed = parse_sidecar_auth_session(&raw_refreshed)?;
        let out = LaunchMsaAuth {
            uuid: parsed.uuid.clone(),
            username: parsed.username.clone(),
            access_token: parsed.mc_access_token.clone(),
        };
        self.commit_authenticated_session(app, &data_dir, parsed)?;
        Ok(out)
    }

    fn require_client_id(&self) -> Result<String, SidecarError> {
        resolve_client_id().ok_or_else(|| {
            auth_err(
                "AUTH_NOT_CONFIGURED",
                "Microsoft OAuth Client ID (CHIFFON_MSA_CLIENT_ID) is not configured in this build",
                false,
            )
        })
    }

    fn require_data_dir(&self) -> Result<PathBuf, SidecarError> {
        let guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
        guard.data_dir.clone().ok_or_else(|| {
            SidecarError::not_ready("Sidecar data directory is not yet initialized")
        })
    }

    fn begin_login(
        &self,
        app: &AppHandle,
        mode: &str,
        prompt: Option<DeviceCodePrompt>,
    ) -> Result<Arc<AtomicBool>, SidecarError> {
        let flag = Arc::new(AtomicBool::new(false));
        let status = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            if guard.active_login_cancel.is_some() {
                return Err(auth_err(
                    "AUTH_IN_PROGRESS",
                    "A Microsoft sign-in flow is already in progress",
                    false,
                ));
            }
            guard.active_login_cancel = Some(Arc::clone(&flag));
            guard.login_mode = Some(mode.to_string());
            guard.device_code_prompt = prompt;
            guard.last_error = None;
            Self::status_from_inner(&guard)
        };
        let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status);
        Ok(flag)
    }

    fn finish_login_failure(&self, app: &AppHandle, err: SidecarError) {
        let status = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.active_login_cancel = None;
            guard.login_mode = None;
            guard.device_code_prompt = None;
            guard.last_error = Some(err);
            Self::status_from_inner(&guard)
        };
        let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status);
    }

    fn finish_login_cancelled(&self, app: &AppHandle) {
        let status = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.active_login_cancel = None;
            guard.login_mode = None;
            guard.device_code_prompt = None;
            Self::status_from_inner(&guard)
        };
        let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status);
    }

    fn record_error(&self, app: &AppHandle, err: SidecarError) {
        let status = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.last_error = Some(err);
            Self::status_from_inner(&guard)
        };
        let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status);
    }

    fn commit_authenticated_session(
        &self,
        app: &AppHandle,
        data_dir: &Path,
        session: ParsedSession,
    ) -> Result<(), SidecarError> {
        // Persist refresh_token strictly in OS vault first before touching accounts.json
        vault::store_refresh_token(data_dir, &session.uuid, &session.refresh_token)?;

        let expires_at_unix = unix_now_secs().saturating_add(session.mc_expires_in);
        let summary = AccountSummary {
            uuid: session.uuid.clone(),
            username: session.username,
            last_login_at: utc_now_iso8601(),
        };

        let status = {
            let mut guard = self.inner.lock().unwrap_or_else(|e| e.into_inner());
            guard.accounts_file.active_uuid = Some(summary.uuid.clone());
            if let Some(existing) = guard
                .accounts_file
                .accounts
                .iter_mut()
                .find(|a| a.uuid == summary.uuid)
            {
                *existing = summary;
            } else {
                guard.accounts_file.accounts.push(summary);
            }
            save_accounts_file_atomic(data_dir, &guard.accounts_file)?;

            guard.token_cache.insert(
                session.uuid,
                CachedMcToken {
                    access_token: session.mc_access_token,
                    expires_at_unix,
                },
            );
            guard.active_login_cancel = None;
            guard.login_mode = None;
            guard.device_code_prompt = None;
            guard.last_error = None;
            Self::status_from_inner(&guard)
        };

        let _ = app.emit(EVENT_AUTH_STATE_CHANGED, status);
        Ok(())
    }

    fn status_from_inner(guard: &AuthInner) -> AuthStatus {
        let active_account = guard.accounts_file.active_uuid.as_deref().and_then(|id| {
            guard
                .accounts_file
                .accounts
                .iter()
                .find(|a| a.uuid == id)
                .cloned()
        });
        AuthStatus {
            configured: resolve_client_id().is_some(),
            logged_in: active_account.is_some(),
            login_in_progress: guard.active_login_cancel.is_some(),
            login_mode: guard.login_mode.clone(),
            active_account,
            device_code_prompt: guard.device_code_prompt.clone(),
            last_error: guard.last_error.clone(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::net::TcpStream;

    #[test]
    fn pkce_s256_matches_rfc7636_test_vector() {
        // RFC 7636 Appendix B test vector
        let verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
        let expected_challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
        assert_eq!(compute_pkce_s256_challenge(verifier), expected_challenge);
    }

    #[test]
    fn client_id_guid_validation_and_env_precedence() {
        let valid_runtime = "11111111-2222-4333-8444-555555555555";
        let valid_compile = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee";

        assert!(is_valid_guid(valid_runtime));
        assert!(!is_valid_guid("not-a-guid"));
        assert!(!is_valid_guid("11111111222243338444555555555555"));
        assert!(!is_valid_guid(""));

        // Runtime env wins over compile-time env
        assert_eq!(
            resolve_client_id_from(Some(valid_runtime), Some(valid_compile)).as_deref(),
            Some(valid_runtime)
        );
        // Empty runtime falls back to compile-time
        assert_eq!(
            resolve_client_id_from(Some("   "), Some(valid_compile)).as_deref(),
            Some(valid_compile)
        );
        // Invalid runtime does not silently fall back
        assert_eq!(
            resolve_client_id_from(Some("bad-guid"), Some(valid_compile)),
            None
        );
        // Both absent -> None (configured: false)
        assert_eq!(resolve_client_id_from(None, None), None);
    }

    fn send_http_get(port: u16, path_and_query: &str) -> String {
        let mut stream = TcpStream::connect(("127.0.0.1", port)).unwrap();
        let req = format!("GET {path_and_query} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nConnection: close\r\n\r\n");
        stream.write_all(req.as_bytes()).unwrap();
        let mut resp = String::new();
        let _ = stream.read_to_string(&mut resp);
        resp
    }

    #[test]
    fn loopback_listener_ignores_favicon_receives_code_and_returns_static_html() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let cancel = Arc::new(AtomicBool::new(false));
        let cancel_clone = Arc::clone(&cancel);

        let handle = thread::spawn(move || {
            wait_for_loopback_callback(
                listener,
                "expected-state-xyz",
                Duration::from_secs(5),
                &cancel_clone,
            )
        });

        // 1. Browser requests /favicon.ico -> ignored (404), listener stays alive
        let fav_resp = send_http_get(port, "/favicon.ico");
        assert!(fav_resp.starts_with("HTTP/1.1 404"));

        // 2. Valid callback with XSS-like extra query param that must NEVER be reflected
        let cb_resp = send_http_get(
            port,
            "/callback?code=my-auth-code-123&state=expected-state-xyz&evil=%3Cscript%3Ealert(1)%3C/script%3E",
        );
        assert!(cb_resp.starts_with("HTTP/1.1 200 OK"));
        assert!(!cb_resp.contains("my-auth-code-123"));
        assert!(!cb_resp.contains("expected-state-xyz"));
        assert!(!cb_resp.contains("<script>"));

        let outcome = handle.join().unwrap().unwrap();
        assert_eq!(
            outcome,
            LoopbackCallbackOutcome::Code("my-auth-code-123".to_string())
        );
    }

    #[test]
    fn loopback_listener_rejects_state_mismatch_without_reflecting_params() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let port = listener.local_addr().unwrap().port();
        let cancel = Arc::new(AtomicBool::new(false));
        let cancel_clone = Arc::clone(&cancel);

        let handle = thread::spawn(move || {
            wait_for_loopback_callback(
                listener,
                "real-state-abc",
                Duration::from_secs(5),
                &cancel_clone,
            )
        });

        let cb_resp = send_http_get(
            port,
            "/callback?code=stolen-code&state=wrong-state-%3Cimg%3E",
        );
        assert!(cb_resp.starts_with("HTTP/1.1 400 Bad Request"));
        assert!(!cb_resp.contains("stolen-code"));
        assert!(!cb_resp.contains("wrong-state"));
        assert!(!cb_resp.contains("<img>"));

        let outcome = handle.join().unwrap().unwrap();
        assert_eq!(outcome, LoopbackCallbackOutcome::StateMismatch);
    }

    #[test]
    fn loopback_listener_stops_promptly_when_cancelled() {
        let listener = TcpListener::bind("127.0.0.1:0").unwrap();
        let cancel = Arc::new(AtomicBool::new(false));
        let cancel_clone = Arc::clone(&cancel);

        let start = Instant::now();
        let handle = thread::spawn(move || {
            wait_for_loopback_callback(
                listener,
                "some-state",
                Duration::from_secs(30),
                &cancel_clone,
            )
        });

        thread::sleep(Duration::from_millis(80));
        cancel.store(true, Ordering::SeqCst);

        let outcome = handle.join().unwrap().unwrap();
        assert_eq!(outcome, LoopbackCallbackOutcome::Cancelled);
        assert!(start.elapsed() < Duration::from_secs(2));
    }

    #[test]
    fn accounts_file_persists_only_non_sensitive_metadata() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join(format!("chiffon-accounts-test-{}-{nanos}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let file = AccountsFile {
            schema_version: ACCOUNTS_SCHEMA_VERSION,
            active_uuid: Some("069a79f4-44e9-4726-a5be-fca90e38aaf5".to_string()),
            accounts: vec![AccountSummary {
                uuid: "069a79f4-44e9-4726-a5be-fca90e38aaf5".to_string(),
                username: "Steve".to_string(),
                last_login_at: "2026-12-29T10:00:00Z".to_string(),
            }],
        };
        save_accounts_file_atomic(&dir, &file).unwrap();

        let raw = fs::read_to_string(dir.join("accounts.json")).unwrap();
        assert!(!raw.contains("access_token"));
        assert!(!raw.contains("refresh_token"));

        let loaded = load_accounts_file(&dir);
        assert_eq!(loaded.active_uuid, file.active_uuid);
        assert_eq!(loaded.accounts, file.accounts);

        let _ = fs::remove_dir_all(&dir);
    }
}
