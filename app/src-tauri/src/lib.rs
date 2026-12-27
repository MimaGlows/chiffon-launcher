mod sidecar;

use serde_json::{json, Value};
use sidecar::{
    LifecycleSnapshot, SidecarError, SidecarSupervisor, EVENT_CLOSE_REQUESTED,
};
use std::sync::Arc;
use tauri::{Emitter, Manager, RunEvent, State, WebviewWindow, WindowEvent};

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
        .setup(|app| {
            let supervisor = SidecarSupervisor::new(app.handle().clone());
            supervisor.start_in_background();
            app.manage(supervisor);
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
            sidecar_call,
            sidecar_get_lifecycle,
            sidecar_get_recent_logs,
            sidecar_restart,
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
