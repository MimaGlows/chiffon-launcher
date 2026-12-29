use crate::sidecar::SidecarError;
use std::path::Path;

#[allow(dead_code)]
pub const MACOS_KEYCHAIN_SERVICE: &str = "dev.chiffon.launcher.msa";

pub fn vault_error(message: impl Into<String>) -> SidecarError {
    SidecarError {
        code: "AUTH_VAULT_ERROR".to_string(),
        message: message.into(),
        retryable: false,
        details: None,
    }
}

/// Validates and canonicalizes a dashed 36-character UUID (lowercase hex)
/// before using it as a credential filename or keychain account key.
pub fn normalize_uuid(raw: &str) -> Result<String, SidecarError> {
    let trimmed = raw.trim();
    if trimmed.len() != 36 {
        return Err(vault_error("Invalid account UUID format for credential vault"));
    }
    let bytes = trimmed.as_bytes();
    for (idx, &b) in bytes.iter().enumerate() {
        let is_hyphen = matches!(idx, 8 | 13 | 18 | 23);
        if is_hyphen {
            if b != b'-' {
                return Err(vault_error("Invalid account UUID format for credential vault"));
            }
        } else if !b.is_ascii_hexdigit() {
            return Err(vault_error("Invalid account UUID format for credential vault"));
        }
    }
    Ok(trimmed.to_ascii_lowercase())
}

#[cfg(windows)]
mod platform {
    use super::{normalize_uuid, vault_error};
    use crate::sidecar::SidecarError;
    use std::fs;
    use std::io::Write;
    use std::path::{Path, PathBuf};
    use std::ptr;
    use std::time::{SystemTime, UNIX_EPOCH};
    use windows_sys::Win32::Foundation::LocalFree;
    use windows_sys::Win32::Security::Cryptography::{
        CryptProtectData, CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
    };

    struct LocalFreeGuard(*mut u8);

    impl Drop for LocalFreeGuard {
        fn drop(&mut self) {
            if !self.0.is_null() {
                unsafe {
                    LocalFree(self.0 as _);
                }
                self.0 = ptr::null_mut();
            }
        }
    }

    pub fn dpapi_protect(plaintext: &[u8]) -> Result<Vec<u8>, String> {
        let mut input_buf = plaintext.to_vec();
        let in_blob = CRYPT_INTEGER_BLOB {
            cbData: u32::try_from(input_buf.len())
                .map_err(|_| "Secret payload exceeds DPAPI maximum size".to_string())?,
            pbData: if input_buf.is_empty() {
                ptr::null_mut()
            } else {
                input_buf.as_mut_ptr()
            },
        };
        let mut out_blob = CRYPT_INTEGER_BLOB {
            cbData: 0,
            pbData: ptr::null_mut(),
        };

        // Per-user DPAPI encryption with UI strictly forbidden (never LOCAL_MACHINE).
        let ok = unsafe {
            CryptProtectData(
                &in_blob,
                ptr::null(),
                ptr::null(),
                ptr::null_mut(),
                ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out_blob,
            )
        };
        if ok == 0 {
            return Err(format!(
                "Windows DPAPI CryptProtectData failed: {}",
                std::io::Error::last_os_error()
            ));
        }

        let _guard = LocalFreeGuard(out_blob.pbData);
        if out_blob.pbData.is_null() || out_blob.cbData == 0 {
            return Err("Windows DPAPI CryptProtectData returned empty ciphertext".to_string());
        }
        let slice = unsafe { std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize) };
        Ok(slice.to_vec())
    }

    pub fn dpapi_unprotect(ciphertext: &[u8]) -> Result<Vec<u8>, String> {
        if ciphertext.is_empty() {
            return Err("Encrypted DPAPI blob is empty".to_string());
        }
        let mut input_buf = ciphertext.to_vec();
        let in_blob = CRYPT_INTEGER_BLOB {
            cbData: u32::try_from(input_buf.len())
                .map_err(|_| "Encrypted DPAPI blob exceeds maximum size".to_string())?,
            pbData: input_buf.as_mut_ptr(),
        };
        let mut out_blob = CRYPT_INTEGER_BLOB {
            cbData: 0,
            pbData: ptr::null_mut(),
        };

        let ok = unsafe {
            CryptUnprotectData(
                &in_blob,
                ptr::null_mut(),
                ptr::null(),
                ptr::null_mut(),
                ptr::null(),
                CRYPTPROTECT_UI_FORBIDDEN,
                &mut out_blob,
            )
        };
        if ok == 0 {
            return Err(format!(
                "Windows DPAPI CryptUnprotectData failed: {}",
                std::io::Error::last_os_error()
            ));
        }

        let _guard = LocalFreeGuard(out_blob.pbData);
        if out_blob.pbData.is_null() {
            return Ok(Vec::new());
        }
        let slice = unsafe { std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize) };
        Ok(slice.to_vec())
    }

    fn credential_file_path(data_dir: &Path, normalized_uuid: &str) -> PathBuf {
        data_dir
            .join("credentials")
            .join(format!("msa-{normalized_uuid}.dpapi"))
    }

    pub fn store_refresh_token(
        data_dir: &Path,
        uuid: &str,
        refresh_token: &str,
    ) -> Result<(), SidecarError> {
        let normalized = normalize_uuid(uuid)?;
        let creds_dir = data_dir.join("credentials");
        fs::create_dir_all(&creds_dir).map_err(|e| {
            vault_error(format!(
                "Failed to create credentials directory '{}': {e}",
                creds_dir.display()
            ))
        })?;

        let encrypted = dpapi_protect(refresh_token.as_bytes()).map_err(vault_error)?;
        let target = credential_file_path(data_dir, &normalized);
        let nonce = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let tmp = creds_dir.join(format!(
            ".msa-{normalized}.{}.{nonce}.tmp",
            std::process::id()
        ));

        {
            let mut file = fs::File::create(&tmp).map_err(|e| {
                vault_error(format!("Failed to create temporary credential file: {e}"))
            })?;
            file.write_all(&encrypted)
                .and_then(|_| file.sync_all())
                .map_err(|e| {
                    let _ = fs::remove_file(&tmp);
                    vault_error(format!("Failed to write encrypted credential blob: {e}"))
                })?;
        }

        // Replace existing target atomically (remove prior file on Windows if rename refuses overwrite).
        if let Err(first_err) = fs::rename(&tmp, &target) {
            if target.exists() {
                let _ = fs::remove_file(&target);
            }
            if let Err(second_err) = fs::rename(&tmp, &target) {
                let _ = fs::remove_file(&tmp);
                return Err(vault_error(format!(
                    "Failed to persist DPAPI credential file: {first_err} / {second_err}"
                )));
            }
        }
        Ok(())
    }

    pub fn load_refresh_token(data_dir: &Path, uuid: &str) -> Result<Option<String>, SidecarError> {
        let normalized = normalize_uuid(uuid)?;
        let target = credential_file_path(data_dir, &normalized);
        let bytes = match fs::read(&target) {
            Ok(b) => b,
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            Err(e) => {
                return Err(vault_error(format!(
                    "Failed to read DPAPI credential file: {e}"
                )))
            }
        };
        let plaintext = dpapi_unprotect(&bytes).map_err(vault_error)?;
        let token = String::from_utf8(plaintext)
            .map_err(|_| vault_error("Decrypted DPAPI credential is not valid UTF-8"))?;
        if token.trim().is_empty() {
            return Ok(None);
        }
        Ok(Some(token))
    }

    pub fn delete_refresh_token(data_dir: &Path, uuid: &str) -> Result<(), SidecarError> {
        let normalized = normalize_uuid(uuid)?;
        let target = credential_file_path(data_dir, &normalized);
        match fs::remove_file(&target) {
            Ok(()) => Ok(()),
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
            Err(e) => Err(vault_error(format!(
                "Failed to remove DPAPI credential file: {e}"
            ))),
        }
    }
}

#[cfg(target_os = "macos")]
mod platform {
    use super::{normalize_uuid, vault_error, MACOS_KEYCHAIN_SERVICE};
    use crate::sidecar::SidecarError;
    use security_framework::passwords::{
        delete_generic_password, get_generic_password, set_generic_password,
    };
    use std::path::Path;

    const ERR_SEC_ITEM_NOT_FOUND: i32 = -25300;

    pub fn store_refresh_token(
        _data_dir: &Path,
        uuid: &str,
        refresh_token: &str,
    ) -> Result<(), SidecarError> {
        let normalized = normalize_uuid(uuid)?;
        set_generic_password(
            MACOS_KEYCHAIN_SERVICE,
            &normalized,
            refresh_token.as_bytes(),
        )
        .map_err(|e| vault_error(format!("macOS Keychain store failed: {e}")))
    }

    pub fn load_refresh_token(_data_dir: &Path, uuid: &str) -> Result<Option<String>, SidecarError> {
        let normalized = normalize_uuid(uuid)?;
        match get_generic_password(MACOS_KEYCHAIN_SERVICE, &normalized) {
            Ok(bytes) => {
                let token = String::from_utf8(bytes)
                    .map_err(|_| vault_error("macOS Keychain credential is not valid UTF-8"))?;
                if token.trim().is_empty() {
                    Ok(None)
                } else {
                    Ok(Some(token))
                }
            }
            Err(e) if e.code() == ERR_SEC_ITEM_NOT_FOUND => Ok(None),
            Err(e) => Err(vault_error(format!("macOS Keychain load failed: {e}"))),
        }
    }

    pub fn delete_refresh_token(_data_dir: &Path, uuid: &str) -> Result<(), SidecarError> {
        let normalized = normalize_uuid(uuid)?;
        match delete_generic_password(MACOS_KEYCHAIN_SERVICE, &normalized) {
            Ok(()) => Ok(()),
            Err(e) if e.code() == ERR_SEC_ITEM_NOT_FOUND => Ok(()),
            Err(e) => Err(vault_error(format!("macOS Keychain delete failed: {e}"))),
        }
    }
}

#[cfg(not(any(windows, target_os = "macos")))]
mod platform {
    use super::vault_error;
    use crate::sidecar::SidecarError;
    use std::path::Path;

    pub fn store_refresh_token(
        _data_dir: &Path,
        _uuid: &str,
        _refresh_token: &str,
    ) -> Result<(), SidecarError> {
        Err(vault_error(
            "OS credential vault is not supported on this platform",
        ))
    }

    pub fn load_refresh_token(
        _data_dir: &Path,
        _uuid: &str,
    ) -> Result<Option<String>, SidecarError> {
        Err(vault_error(
            "OS credential vault is not supported on this platform",
        ))
    }

    pub fn delete_refresh_token(_data_dir: &Path, _uuid: &str) -> Result<(), SidecarError> {
        Err(vault_error(
            "OS credential vault is not supported on this platform",
        ))
    }
}

pub fn store_refresh_token(
    data_dir: &Path,
    uuid: &str,
    refresh_token: &str,
) -> Result<(), SidecarError> {
    platform::store_refresh_token(data_dir, uuid, refresh_token)
}

pub fn load_refresh_token(data_dir: &Path, uuid: &str) -> Result<Option<String>, SidecarError> {
    platform::load_refresh_token(data_dir, uuid)
}

pub fn delete_refresh_token(data_dir: &Path, uuid: &str) -> Result<(), SidecarError> {
    platform::delete_refresh_token(data_dir, uuid)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn normalize_uuid_validates_strictly() {
        assert_eq!(
            normalize_uuid("069A79F4-44E9-4726-A5BE-FCA90E38AAF5").unwrap(),
            "069a79f4-44e9-4726-a5be-fca90e38aaf5"
        );
        for bad in [
            "",
            "../evil",
            "069a79f444e94726a5befca90e38aaf5",
            "069a79f4-44e9-4726-a5be-fca90e38aafg",
        ] {
            assert_eq!(normalize_uuid(bad).unwrap_err().code, "AUTH_VAULT_ERROR");
        }
    }

    #[cfg(windows)]
    #[test]
    fn windows_dpapi_roundtrip_stores_encrypted_and_deletes_cleanly() {
        use std::fs;
        use std::path::PathBuf;
        use std::time::{SystemTime, UNIX_EPOCH};

        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap_or_default()
            .as_nanos();
        let dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
            .join("target")
            .join(format!("chiffon-vault-test-{}-{nanos}", std::process::id()));
        let _ = fs::remove_dir_all(&dir);
        fs::create_dir_all(&dir).unwrap();

        let uuid = "069a79f4-44e9-4726-a5be-fca90e38aaf5";
        // Simulate realistic > 2560-byte Microsoft refresh token (exceeds Windows Credential Manager limit)
        let long_refresh_token = format!("M.C501_BAY.0.U.-{}", "x".repeat(3200));

        // Direct DPAPI protect/unprotect roundtrip
        let cipher = platform::dpapi_protect(long_refresh_token.as_bytes()).unwrap();
        assert_ne!(cipher, long_refresh_token.as_bytes());
        assert!(
            !String::from_utf8_lossy(&cipher).contains("M.C501_BAY"),
            "DPAPI ciphertext must not contain plaintext token"
        );
        let plain = platform::dpapi_unprotect(&cipher).unwrap();
        assert_eq!(plain, long_refresh_token.as_bytes());

        // File-backed vault roundtrip
        store_refresh_token(&dir, uuid, &long_refresh_token).unwrap();
        let dpapi_file = dir.join("credentials").join(format!("msa-{uuid}.dpapi"));
        assert!(dpapi_file.is_file());
        let raw_on_disk = fs::read(&dpapi_file).unwrap();
        assert!(!String::from_utf8_lossy(&raw_on_disk).contains("M.C501_BAY"));

        let loaded = load_refresh_token(&dir, uuid).unwrap();
        assert_eq!(loaded.as_deref(), Some(long_refresh_token.as_str()));

        // Overwrite with rotated token
        let rotated = "M.C501_BAY.0.U.-rotated-token-value";
        store_refresh_token(&dir, uuid, rotated).unwrap();
        assert_eq!(load_refresh_token(&dir, uuid).unwrap().as_deref(), Some(rotated));

        // Delete & idempotent re-delete
        delete_refresh_token(&dir, uuid).unwrap();
        assert_eq!(load_refresh_token(&dir, uuid).unwrap(), None);
        delete_refresh_token(&dir, uuid).unwrap();

        let _ = fs::remove_dir_all(&dir);
    }

    #[cfg(target_os = "macos")]
    #[test]
    fn macos_keychain_roundtrip_or_headless_graceful_check() {
        use std::path::Path;
        let uuid = "069a79f4-44e9-4726-a5be-fca90e38aaf5";
        let dummy_dir = Path::new("/tmp");
        let secret = "chiffon-test-refresh-token-value";

        // On headless macOS CI runners, the login keychain may be locked or unavailable.
        // Verify clean roundtrip when unlocked, or structured AUTH_VAULT_ERROR otherwise.
        match store_refresh_token(dummy_dir, uuid, secret) {
            Ok(()) => {
                let loaded = load_refresh_token(dummy_dir, uuid).unwrap();
                assert_eq!(loaded.as_deref(), Some(secret));
                delete_refresh_token(dummy_dir, uuid).unwrap();
                assert_eq!(load_refresh_token(dummy_dir, uuid).unwrap(), None);
            }
            Err(err) => {
                assert_eq!(err.code, "AUTH_VAULT_ERROR");
            }
        }
    }
}
