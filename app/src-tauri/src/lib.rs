use serde_json::{json, Value};
use std::env;
use std::io::{BufRead, BufReader, Write};
use std::path::PathBuf;
use std::process::{Command, Stdio};

const SIDECAR_MAIN_CLASS: &str = "dev.chiffon.launcher.sidecar.SidecarMain";

fn resolve_java_executable() -> PathBuf {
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

fn resolve_sidecar_lib_dir() -> Result<PathBuf, String> {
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

    Err(format!(
        "Sidecar distribution lib directory not found at {}. Build sidecar first (`./gradlew installDist`) or set CHIFFON_SIDECAR_LIB_DIR.",
        dev_lib.display()
    ))
}

fn invoke_sidecar_once(method: &str) -> Result<Value, String> {
    let java_bin = resolve_java_executable();
    let lib_dir = resolve_sidecar_lib_dir()?;
    let classpath = lib_dir.join("*");

    let mut child = Command::new(&java_bin)
        .arg("-Dhmcl.headless=true")
        .arg("-cp")
        .arg(&classpath)
        .arg(SIDECAR_MAIN_CLASS)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::inherit())
        .spawn()
        .map_err(|e| format!("Failed to spawn Java sidecar ({}): {e}", java_bin.display()))?;

    {
        let stdin = child
            .stdin
            .as_mut()
            .ok_or_else(|| "Failed to open sidecar stdin".to_string())?;
        let req = json!({
            "jsonrpc": "2.0",
            "id": "scaffold-1",
            "method": method,
            "params": {}
        });
        let shutdown = json!({
            "jsonrpc": "2.0",
            "id": "scaffold-2",
            "method": "system.shutdown",
            "params": {}
        });
        writeln!(stdin, "{req}").map_err(|e| format!("Failed writing RPC request: {e}"))?;
        writeln!(stdin, "{shutdown}")
            .map_err(|e| format!("Failed writing shutdown request: {e}"))?;
        stdin
            .flush()
            .map_err(|e| format!("Failed flushing sidecar stdin: {e}"))?;
    }

    let stdout = child
        .stdout
        .take()
        .ok_or_else(|| "Failed to open sidecar stdout".to_string())?;
    let mut reader = BufReader::new(stdout);
    let mut first_line = String::new();
    let bytes = reader
        .read_line(&mut first_line)
        .map_err(|e| format!("Failed reading sidecar stdout: {e}"))?;

    let status = child
        .wait()
        .map_err(|e| format!("Failed waiting for sidecar exit: {e}"))?;

    if bytes == 0 {
        return Err(format!(
            "Sidecar closed stdout without replying (exit status: {status})"
        ));
    }

    let envelope: Value = serde_json::from_str(first_line.trim())
        .map_err(|e| format!("Invalid JSON-RPC response from sidecar: {e}"))?;

    if let Some(err) = envelope.get("error") {
        return Err(format!("Sidecar returned JSON-RPC error: {err}"));
    }

    envelope
        .get("result")
        .cloned()
        .ok_or_else(|| "JSON-RPC response missing 'result' field".to_string())
}

#[tauri::command]
fn ping_sidecar() -> Result<Value, String> {
    invoke_sidecar_once("system.ping")
}

#[tauri::command]
fn get_sidecar_info() -> Result<Value, String> {
    invoke_sidecar_once("system.info")
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    tauri::Builder::default()
        .invoke_handler(tauri::generate_handler![ping_sidecar, get_sidecar_info])
        .run(tauri::generate_context!())
        .expect("error while running Chiffon Launcher");
}
