mod auth;
mod game;
mod sidecar;
mod vault;

use auth::{AuthManager, AuthStatus, DeviceCodePrompt};
use game::{GameProcessManager, GameTerminateResult, RunningGameSummary};
use serde::Serialize;
use serde_json::{json, Value};
use sidecar::{
    LifecycleSnapshot, SidecarError, SidecarSupervisor, EVENT_CLOSE_REQUESTED,
};
use std::sync::Arc;
use tauri::{AppHandle, Emitter, Manager, RunEvent, State, WebviewWindow, WindowEvent};
use tauri_plugin_opener::OpenerExt;
use url::Url;

const THIRD_PARTY_NOTICES_MD: &str = include_str!("../../../THIRD-PARTY-NOTICES.md");
const PRIVACY_POLICY_MD: &str = include_str!("../../../PRIVACY.md");
const MAX_EXTERNAL_URL_LEN: usize = 2048;

#[derive(Debug, Clone, Serialize)]
struct PlatformInfo {
    os: &'static str,
}

#[derive(Debug, Clone, Serialize)]
struct LegalTexts {
    third_party_notices: &'static str,
    privacy_policy: &'static str,
}

/// Validates an external URL strictly before forwarding to the OS browser.
/// Only `https://` URLs with a non-empty host, no `userinfo@`, no whitespace/control
/// characters, and byte length <= 2048 are accepted.
pub fn validate_external_url(raw: &str) -> Result<Url, String> {
    if raw.is_empty() {
        return Err("External URL must not be empty".to_string());
    }
    if raw.len() > MAX_EXTERNAL_URL_LEN {
        return Err(format!(
            "External URL exceeds maximum length of {MAX_EXTERNAL_URL_LEN} bytes"
        ));
    }
    if raw.chars().any(|c| c.is_whitespace() || c.is_control()) {
        return Err("External URL must not contain whitespace or control characters".to_string());
    }
    let parsed = Url::parse(raw).map_err(|e| format!("Invalid external URL: {e}"))?;
    if parsed.scheme() != "https" {
        return Err("External URL must use the https:// scheme".to_string());
    }
    if parsed.host_str().map(str::is_empty).unwrap_or(true) {
        return Err("External URL must include a non-empty host".to_string());
    }
    if !parsed.username().is_empty() || parsed.password().is_some() {
        return Err("External URL must not contain userinfo".to_string());
    }
    if let Some((_, after_scheme)) = raw.split_once("://") {
        let authority = after_scheme
            .split(['/', '?', '#'])
            .next()
            .unwrap_or("");
        if authority.contains('@') {
            return Err("External URL must not contain userinfo".to_string());
        }
    }
    Ok(parsed)
}

/// Returns whether a top-level webview navigation targets the app's own origin.
pub fn is_allowed_navigation_url(url: &Url, dev_url: Option<&Url>) -> bool {
    match url.scheme() {
        "tauri" => url.host_str() == Some("localhost"),
        "http" | "https" if url.host_str() == Some("tauri.localhost") => true,
        _ => {
            if let Some(dev) = dev_url {
                url.scheme() == dev.scheme()
                    && url.host_str() == dev.host_str()
                    && url.port_or_known_default() == dev.port_or_known_default()
            } else {
                false
            }
        }
    }
}

fn navigation_guard_plugin<R: tauri::Runtime>() -> tauri::plugin::TauriPlugin<R> {
    tauri::plugin::Builder::new("navigation-guard")
        .on_navigation(|webview, url| {
            let dev_url = if cfg!(debug_assertions) {
                webview.app_handle().config().build.dev_url.as_ref()
            } else {
                None
            };
            is_allowed_navigation_url(url, dev_url)
        })
        .build()
}

#[tauri::command]
fn app_get_platform_info() -> PlatformInfo {
    #[cfg(target_os = "windows")]
    let os = "windows";
    #[cfg(target_os = "macos")]
    let os = "macos";
    #[cfg(not(any(target_os = "windows", target_os = "macos")))]
    let os = "other";
    PlatformInfo { os }
}

#[tauri::command]
fn app_open_external_url(url: String, app: AppHandle) -> Result<(), String> {
    let validated = validate_external_url(&url)?;
    app.opener()
        .open_url(validated.as_str(), None::<&str>)
        .map_err(|e| format!("Failed to open external URL: {e}"))
}

#[tauri::command]
fn app_get_legal_texts() -> LegalTexts {
    LegalTexts {
        third_party_notices: THIRD_PARTY_NOTICES_MD,
        privacy_policy: PRIVACY_POLICY_MD,
    }
}

#[tauri::command]
async fn sidecar_call(
    method: String,
    params: Option<Value>,
    supervisor: State<'_, Arc<SidecarSupervisor>>,
) -> Result<Value, SidecarError> {
    supervisor.call_frontend_rpc(&method, params).await
}

#[tauri::command]
fn sidecar_get_lifecycle(supervisor: State<'_, Arc<SidecarSupervisor>>) -> LifecycleSnapshot {
    supervisor.lifecycle_snapshot()
}

#[tauri::command]
fn sidecar_get_recent_logs(supervisor: State<'_, Arc<SidecarSupervisor>>) -> Vec<String> {
    supervisor.recent_logs()
}

#[tauri::command]
async fn sidecar_restart(
    supervisor: State<'_, Arc<SidecarSupervisor>>,
) -> Result<LifecycleSnapshot, SidecarError> {
    let sup = Arc::clone(&*supervisor);
    tauri::async_runtime::spawn_blocking(move || sup.restart_blocking())
        .await
        .map_err(|e| SidecarError::crashed(format!("Restart task failed: {e}")))?
}

#[tauri::command]
fn auth_get_status(auth: State<'_, Arc<AuthManager>>) -> AuthStatus {
    auth.get_status()
}

#[tauri::command]
async fn auth_login_pkce(
    app: AppHandle,
    supervisor: State<'_, Arc<SidecarSupervisor>>,
    auth: State<'_, Arc<AuthManager>>,
) -> Result<AuthStatus, SidecarError> {
    auth.login_pkce(&app, &supervisor).await
}

#[tauri::command]
async fn auth_login_device_code(
    app: AppHandle,
    supervisor: State<'_, Arc<SidecarSupervisor>>,
    auth: State<'_, Arc<AuthManager>>,
) -> Result<DeviceCodePrompt, SidecarError> {
    auth.login_device_code(&app, &supervisor).await
}

#[tauri::command]
fn auth_cancel_login(
    app: AppHandle,
    auth: State<'_, Arc<AuthManager>>,
) -> AuthStatus {
    auth.cancel_login(&app)
}

#[tauri::command]
fn auth_logout(
    app: AppHandle,
    auth: State<'_, Arc<AuthManager>>,
) -> Result<AuthStatus, SidecarError> {
    auth.logout(&app)
}

#[tauri::command]
async fn game_launch(
    params: Value,
    app: AppHandle,
    supervisor: State<'_, Arc<SidecarSupervisor>>,
    games: State<'_, Arc<GameProcessManager>>,
    auth: State<'_, Arc<AuthManager>>,
) -> Result<RunningGameSummary, SidecarError> {
    games
        .launch_with_sidecar(&app, &supervisor, &auth, params)
        .await
}

#[tauri::command]
fn game_terminate(
    stage_id: String,
    games: State<'_, Arc<GameProcessManager>>,
) -> Result<GameTerminateResult, SidecarError> {
    games.terminate(&stage_id)
}

#[tauri::command]
fn game_list_running(games: State<'_, Arc<GameProcessManager>>) -> Vec<RunningGameSummary> {
    games.list_running()
}

#[tauri::command]
async fn app_confirm_close(
    window: WebviewWindow,
    supervisor: State<'_, Arc<SidecarSupervisor>>,
) -> Result<(), String> {
    supervisor.mark_close_confirmed();
    let sup = Arc::clone(&*supervisor);
    tauri::async_runtime::spawn_blocking(move || {
        sup.shutdown_graceful();
    })
    .await
    .map_err(|e| format!("Graceful shutdown task failed: {e}"))?;
    window
        .destroy()
        .map_err(|e| format!("Failed to destroy window: {e}"))
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_opener::init())
        .plugin(navigation_guard_plugin())
        .setup(|app| {
            let supervisor = SidecarSupervisor::new(app.handle().clone());
            let auth = AuthManager::new();
            let sup_for_warn = Arc::clone(&supervisor);
            let games = GameProcessManager::with_warn_logger(Arc::new(move |msg| {
                eprintln!("{msg}");
                sup_for_warn.push_log_line(msg);
            }));
            let games_for_sync = Arc::clone(&games);
            supervisor.set_ready_sync_provider(Arc::new(move || {
                games_for_sync.sync_running_payload_if_non_empty()
            }));
            let auth_for_dir = Arc::clone(&auth);
            let app_for_auth = app.handle().clone();
            supervisor.set_data_dir_ready_callback(Arc::new(move |data_dir| {
                auth_for_dir.configure_data_dir(&app_for_auth, data_dir);
            }));
            supervisor.start_in_background();
            app.manage(supervisor);
            app.manage(games);
            app.manage(auth);

            if let Some(window) = app.get_webview_window("main") {
                #[cfg(windows)]
                window.set_decorations(false)?;
                window.show()?;
            }
            Ok(())
        })
        .on_window_event(|window, event| {
            if let WindowEvent::CloseRequested { api, .. } = event {
                let supervisor = window.state::<Arc<SidecarSupervisor>>();
                let active_count = supervisor.active_task_count();
                if active_count > 0 && !supervisor.is_close_confirmed() {
                    api.prevent_close();
                    let _ = window.emit(
                        EVENT_CLOSE_REQUESTED,
                        json!({ "active_task_count": active_count }),
                    );
                }
            }
        })
        .invoke_handler(tauri::generate_handler![
            app_get_platform_info,
            app_open_external_url,
            app_get_legal_texts,
            sidecar_call,
            sidecar_get_lifecycle,
            sidecar_get_recent_logs,
            sidecar_restart,
            auth_get_status,
            auth_login_pkce,
            auth_login_device_code,
            auth_cancel_login,
            auth_logout,
            game_launch,
            game_terminate,
            game_list_running,
            app_confirm_close,
        ])
        .build(tauri::generate_context!())
        .expect("error while building Chiffon Launcher");

    app.run(|app_handle, event| {
        if let RunEvent::Exit = event {
            if let Some(supervisor) = app_handle.try_state::<Arc<SidecarSupervisor>>() {
                supervisor.shutdown_graceful();
            }
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn external_url_allows_valid_https_urls() {
        for ok in [
            "https://example.com",
            "https://wiki.example.com/guide/start?lang=zh#top",
            "https://github.com/MimaGlows/chiffon-launcher",
            "https://example.com:8443/path",
        ] {
            let parsed = validate_external_url(ok)
                .unwrap_or_else(|e| panic!("expected {ok} to be allowed, got: {e}"));
            assert_eq!(parsed.scheme(), "https");
        }
    }

    #[test]
    fn external_url_rejects_disallowed_schemes_userinfo_whitespace_and_overlong() {
        let too_long = format!("https://example.com/{}", "a".repeat(MAX_EXTERNAL_URL_LEN));
        let invalid_cases = [
            "",
            "http://example.com",
            "http://127.0.0.1:8080",
            "javascript:alert(1)",
            "file:///C:/Windows/win.ini",
            "file:///etc/passwd",
            "data:text/html,<script>alert(1)</script>",
            "mailto:test@example.com",
            "https://user@example.com/path",
            "https://user:pass@example.com/path",
            "https://@example.com/path",
            "https://example.com/has space",
            " https://example.com",
            "https://example.com\n",
            "https://example.com/\rfoo",
            "https://example.com/\tfoo",
            "https://example.com/\0foo",
            "https://",
            "not a url",
            too_long.as_str(),
        ];

        for bad in invalid_cases {
            assert!(
                validate_external_url(bad).is_err(),
                "expected invalid external URL to be rejected: {bad:?}"
            );
        }
    }

    #[test]
    fn navigation_guard_permits_only_app_origins_and_dev_url() {
        let dev = Url::parse("http://localhost:1420").unwrap();

        assert!(is_allowed_navigation_url(
            &Url::parse("tauri://localhost/index.html").unwrap(),
            None
        ));
        assert!(is_allowed_navigation_url(
            &Url::parse("http://tauri.localhost/").unwrap(),
            None
        ));
        assert!(is_allowed_navigation_url(
            &Url::parse("https://tauri.localhost/settings").unwrap(),
            None
        ));
        assert!(is_allowed_navigation_url(
            &Url::parse("http://localhost:1420/index.html").unwrap(),
            Some(&dev)
        ));

        // Disallowed in release (no dev_url)
        assert!(!is_allowed_navigation_url(
            &Url::parse("http://localhost:1420/").unwrap(),
            None
        ));
        // Wrong port even in dev
        assert!(!is_allowed_navigation_url(
            &Url::parse("http://localhost:3000/").unwrap(),
            Some(&dev)
        ));
        // External sites and dangerous schemes always blocked
        for blocked in [
            "https://example.com/",
            "http://example.com/",
            "file:///C:/Windows/System32/cmd.exe",
            "javascript:alert(1)",
            "data:text/html,hi",
            "tauri://evil.example/",
        ] {
            let parsed = Url::parse(blocked).unwrap();
            assert!(
                !is_allowed_navigation_url(&parsed, Some(&dev)),
                "expected navigation to {blocked} to be blocked"
            );
        }
    }

    #[test]
    fn legal_texts_are_embedded_at_compile_time() {
        let texts = app_get_legal_texts();
        assert!(texts.third_party_notices.contains("HMCLCore"));
        assert!(texts.third_party_notices.contains("GPL-3.0"));
        assert!(texts.privacy_policy.contains("Privacy Policy"));
    }
}
