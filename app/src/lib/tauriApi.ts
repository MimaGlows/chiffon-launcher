import { convertFileSrc, invoke } from "@tauri-apps/api/core";
import type {
  AuthStatus,
  DeviceCodePrompt,
  GameTerminateResult,
  InstallEnsureResponse,
  LegalTexts,
  LifecycleSnapshot,
  PlatformInfo,
  RpcError,
  RunningGameSummary,
  RuntimeEnsureResponse,
  ServerStatusResult,
  SourceInspectResult,
  SourceRemoveResult,
  SourceTrustResult,
  StageRefreshPolicy,
  StageRefreshResult,
  SyncApplyResponse,
  SyncCancelResponse,
  SyncPlanResult,
  SystemInfoResponse,
  SystemStateResponse,
} from "../types/ipc";

export function normalizeRpcError(err: unknown): RpcError {
  if (err && typeof err === "object") {
    const obj = err as Record<string, unknown>;
    if (typeof obj.code === "string" && typeof obj.message === "string") {
      return {
        code: obj.code,
        message: obj.message,
        retryable: Boolean(obj.retryable),
        details:
          obj.details && typeof obj.details === "object"
            ? (obj.details as Record<string, unknown>)
            : null,
      };
    }
  }
  return {
    code: "CLIENT_ERROR",
    message: err instanceof Error ? err.message : String(err),
    retryable: false,
    details: null,
  };
}

export async function sidecarCall<T>(
  method: string,
  params: Record<string, unknown> = {},
): Promise<T> {
  return invoke<T>("sidecar_call", { method, params });
}

export async function getPlatformInfo(): Promise<PlatformInfo> {
  return invoke<PlatformInfo>("app_get_platform_info");
}

export async function openExternalUrl(url: string): Promise<void> {
  return invoke<void>("app_open_external_url", { url });
}

export async function getLegalTexts(): Promise<LegalTexts> {
  return invoke<LegalTexts>("app_get_legal_texts");
}

export async function getSidecarLifecycle(): Promise<LifecycleSnapshot> {
  return invoke<LifecycleSnapshot>("sidecar_get_lifecycle");
}

export async function getSidecarRecentLogs(): Promise<string[]> {
  return invoke<string[]>("sidecar_get_recent_logs");
}

export async function restartSidecarProcess(): Promise<LifecycleSnapshot> {
  return invoke<LifecycleSnapshot>("sidecar_restart");
}

export async function confirmAppClose(): Promise<void> {
  return invoke<void>("app_confirm_close");
}

export async function authGetStatus(): Promise<AuthStatus> {
  return invoke<AuthStatus>("auth_get_status");
}

export async function authLoginPkce(): Promise<AuthStatus> {
  return invoke<AuthStatus>("auth_login_pkce");
}

export async function authLoginDeviceCode(): Promise<DeviceCodePrompt> {
  return invoke<DeviceCodePrompt>("auth_login_device_code");
}

export async function authCancelLogin(): Promise<AuthStatus> {
  return invoke<AuthStatus>("auth_cancel_login");
}

export async function authLogout(): Promise<AuthStatus> {
  return invoke<AuthStatus>("auth_logout");
}

export async function gameLaunch(params: {
  stage_id: string;
  join_server?: boolean;
  quick_play_address?: string | null;
  min_memory_mb?: number;
  max_memory_mb?: number;
  width?: number;
  height?: number;
  fullscreen?: boolean;
}): Promise<RunningGameSummary> {
  return invoke<RunningGameSummary>("game_launch", { params });
}

export async function gameTerminate(
  stageId: string,
): Promise<GameTerminateResult> {
  return invoke<GameTerminateResult>("game_terminate", { stageId });
}

export async function gameListRunning(): Promise<RunningGameSummary[]> {
  return invoke<RunningGameSummary[]>("game_list_running");
}

/**
 * Converts a verified local cache path (`<data_dir>/cache/stages/...`) into a Tauri
 * `asset:` protocol URL. Strips any accidental Windows verbatim prefix defensively.
 */
export function toAssetSrc(localPath: string | null | undefined): string | null {
  if (!localPath || !localPath.trim()) {
    return null;
  }
  let normalized = localPath.trim();
  if (normalized.startsWith("\\\\?\\UNC\\") || normalized.startsWith("\\\\?\\unc\\")) {
    normalized = `\\\\${normalized.slice(8)}`;
  } else if (normalized.startsWith("\\\\?\\")) {
    normalized = normalized.slice(4);
  }
  return convertFileSrc(normalized);
}

export function rpcPing(): Promise<{ pong: boolean; timestamp: string }> {
  return sidecarCall<{ pong: boolean; timestamp: string }>("system.ping");
}

export function rpcSystemInfo(): Promise<SystemInfoResponse> {
  return sidecarCall<SystemInfoResponse>("system.info");
}

export function rpcGetState(): Promise<SystemStateResponse> {
  return sidecarCall<SystemStateResponse>("system.getState");
}

export function rpcInspectSource(params: {
  release_url: string;
  public_key: string;
  stage_url?: string;
}): Promise<SourceInspectResult> {
  const payload: Record<string, unknown> = {
    release_url: params.release_url,
    public_key: params.public_key,
  };
  if (params.stage_url && params.stage_url.trim().length > 0) {
    payload.stage_url = params.stage_url.trim();
  }
  return sidecarCall<SourceInspectResult>("source.inspect", payload);
}

export function rpcTrustSource(params: {
  release_url: string;
  public_key: string;
  expected_public_key_fingerprint: string;
  stage_url?: string | null;
  stage_id?: string;
  display_name?: string;
  allow_key_rotation: boolean;
}): Promise<SourceTrustResult> {
  const payload: Record<string, unknown> = {
    release_url: params.release_url,
    public_key: params.public_key,
    expected_public_key_fingerprint: params.expected_public_key_fingerprint,
    allow_key_rotation: params.allow_key_rotation,
  };
  if (params.stage_url !== undefined) {
    payload.stage_url = params.stage_url;
  }
  if (params.stage_id && params.stage_id.trim().length > 0) {
    payload.stage_id = params.stage_id.trim();
  }
  if (params.display_name && params.display_name.trim().length > 0) {
    payload.display_name = params.display_name.trim();
  }
  return sidecarCall<SourceTrustResult>("source.trust", payload);
}

export function rpcRefreshStage(params: {
  stage_id: string;
  policy: StageRefreshPolicy;
  timeout_ms?: number;
}): Promise<StageRefreshResult> {
  const payload: Record<string, unknown> = {
    stage_id: params.stage_id,
    policy: params.policy,
  };
  if (typeof params.timeout_ms === "number") {
    payload.timeout_ms = params.timeout_ms;
  }
  return sidecarCall<StageRefreshResult>("source.refreshStage", payload);
}

export function rpcRemoveStage(params: {
  stage_id: string;
  delete_instance_files: boolean;
  delete_stage_cache?: boolean;
}): Promise<SourceRemoveResult> {
  return sidecarCall<SourceRemoveResult>("source.remove", {
    stage_id: params.stage_id,
    delete_instance_files: params.delete_instance_files,
    delete_stage_cache: params.delete_stage_cache ?? true,
  });
}

export function rpcPlanSync(stageId: string): Promise<SyncPlanResult> {
  return sidecarCall<SyncPlanResult>("sync.plan", { stage_id: stageId });
}

export function rpcSetOptionalSelections(
  stageId: string,
  selections: Record<string, boolean>,
  replaceAll = true,
): Promise<{ enabled_groups: string[] }> {
  return sidecarCall<{ enabled_groups: string[] }>(
    "sync.setOptionalSelections",
    {
      stage_id: stageId,
      selections,
      replace_all: replaceAll,
    },
  );
}

export function rpcApplySync(
  stageId: string,
  expectedVersion?: string,
): Promise<SyncApplyResponse> {
  const params: Record<string, unknown> = {
    stage_id: stageId,
    allow_optional_prompt: false,
  };
  if (expectedVersion) {
    params.expected_version = expectedVersion;
  }
  return sidecarCall<SyncApplyResponse>("sync.apply", params);
}

export function rpcCancelSync(taskId: string): Promise<SyncCancelResponse> {
  return sidecarCall<SyncCancelResponse>("sync.cancel", { task_id: taskId });
}

export function rpcCancelTask(taskId: string): Promise<SyncCancelResponse> {
  return sidecarCall<SyncCancelResponse>("task.cancel", { task_id: taskId });
}

export function rpcEnsureJava(params: {
  stage_id?: string;
  mc_version?: string;
  major?: number;
  force?: boolean;
}): Promise<RuntimeEnsureResponse> {
  return sidecarCall<RuntimeEnsureResponse>("runtime.ensureJava", params);
}

export function rpcEnsureInstall(params: {
  stage_id?: string;
  mc_version?: string;
  loader?: string;
  loader_version?: string | null;
  force?: boolean;
}): Promise<InstallEnsureResponse> {
  return sidecarCall<InstallEnsureResponse>("install.ensure", params);
}

export function rpcQueryServer(params: {
  stage_id: string;
  force?: boolean;
  timeout_ms?: number;
}): Promise<ServerStatusResult> {
  const payload: Record<string, unknown> = {
    stage_id: params.stage_id,
    force: Boolean(params.force),
  };
  if (typeof params.timeout_ms === "number") {
    payload.timeout_ms = params.timeout_ms;
  }
  return sidecarCall<ServerStatusResult>("status.queryServer", payload);
}
