export type PlatformOs = "windows" | "macos" | "other";

export interface PlatformInfo {
  os: PlatformOs;
}

export interface LegalTexts {
  third_party_notices: string;
  privacy_policy: string;
}

export type LifecycleState =
  | "STOPPED"
  | "STARTING"
  | "READY"
  | "RESTARTING"
  | "CRASHED";

export interface LifecycleSnapshot {
  state: LifecycleState;
  pid: number | null;
  restart_count: number;
  max_restarts: number;
  data_dir: string | null;
  data_dir_mode: string | null;
  last_error: string | null;
  active_task_count: number;
}

export interface RpcError {
  code: string;
  message: string;
  retryable: boolean;
  details?: Record<string, unknown> | null;
}

export interface SystemInfoResponse {
  name: string;
  version: string;
  protocol: string;
  hmcl_headless: boolean;
  data_dir: string;
  data_dir_mode: string;
  cache_dir: string;
  cache_repository_initialized: boolean;
  chiffon_core_present: boolean;
  chiffon_core_version: string | null;
  max_concurrent_syncs: number;
  max_queued_syncs: number;
  per_task_download_concurrency: number;
}

export type StageState =
  | "IDLE"
  | "SYNCING"
  | "LAUNCHING"
  | "RUNNING"
  | "ERROR"
  | string;

export interface StageSummary {
  stage_id: string;
  type: string;
  state: StageState;
  last_error: RpcError | null;
  stage_revision: number | null;
  stage_theme_color: string | null;
  display_name: string;
  pack_id: string;
  release_url: string;
  stage_url: string | null;
  public_key: string;
  public_key_fingerprint: string;
  mc_version: string | null;
  loader: string | null;
  loader_version: string | null;
  last_known_version: string | null;
  last_synced_version: string | null;
  added_at: string;
  updated_at: string;
}

export type StageRecord = StageSummary;

export interface StageAsset {
  url: string;
  sha256: string;
  format: "png" | "jpg" | "webp" | string;
  width: number;
  height: number;
  size_bytes: number;
  local_path: string;
}

export interface StageAnnouncement {
  id: string;
  title: string;
  body_markdown: string;
  date: string | null;
  pinned: boolean;
}

export type StageLinkIcon =
  | "website"
  | "discord"
  | "qq"
  | "github"
  | "wiki"
  | "bilibili"
  | "forum"
  | "other";

export interface StageLink {
  label: string;
  url: string;
  icon: StageLinkIcon | string;
}

export interface StagePresentation {
  theme_color: string | null;
  logo: StageAsset | null;
  backgrounds: StageAsset[];
  background_interval_ms: number;
  announcements: StageAnnouncement[];
  links: StageLink[];
}

export type StageRefreshPolicy = "conditional" | "force" | "cache_only";

export type StageRefreshStatus =
  | "UPDATED"
  | "NOT_MODIFIED"
  | "NOT_FOUND"
  | "STALE_OFFLINE";

export type AnnouncementsSource = "STAGE" | "RELEASE_CHANGELOG" | "NONE";

export interface StageRefreshResult {
  stage_id: string;
  status: StageRefreshStatus;
  stale: boolean;
  refresh_error: RpcError | null;
  stage_url: string;
  revision: number | null;
  manifest_sha256: string | null;
  etag: string | null;
  fetched_at: string | null;
  display_name: string;
  title?: string | null;
  subtitle?: string | null;
  updated_at: string | null;
  server_address: string | null;
  status_url: string | null;
  quick_play_address: string | null;
  announcements_source: AnnouncementsSource;
  presentation: StagePresentation;
}

export type ServerStatusState = "ONLINE" | "OFFLINE" | "NOT_CONFIGURED";

export type ServerStatusOfflineReason =
  | "TIMEOUT"
  | "CONNECTION_REFUSED"
  | "DNS_FAILED"
  | "RESPONSE_TOO_LARGE"
  | "INVALID_RESPONSE"
  | "NETWORK_ERROR"
  | string;

export interface ServerStatusResult {
  stage_id: string;
  status: ServerStatusState;
  address: string | null;
  resolved_host: string | null;
  resolved_port: number | null;
  srv_resolved: boolean;
  online_players: number | null;
  max_players: number | null;
  version_name: string | null;
  protocol_version: number | null;
  motd_plain: string | null;
  latency_ms: number | null;
  reason: ServerStatusOfflineReason | null;
  checked_at: string;
  cached: boolean;
}

export type TaskStatus = "QUEUED" | "RUNNING" | "CANCELLING" | string;
export type TaskPhase =
  | "QUEUED"
  | "PREPARING"
  | "WAITING_SHARED_RESOURCE"
  | "DOWNLOADING"
  | "VERIFYING"
  | "COMMITTING"
  | string;

export interface TaskSummary {
  task_id: string;
  type: string;
  stage_id: string | null;
  status: TaskStatus;
  phase: TaskPhase;
  cancellable: boolean;
  queue_position: number | null;
  queued_at?: string | null;
  started_at: string | null;
  completed: number;
  total: number;
  bytes_done: number;
  bytes_total: number | null;
  speed_bps?: number;
  eta_seconds?: number | null;
  current_item?: string | null;
  sequence?: number;
}

export type ActiveTask = TaskSummary;

export interface RunningGameSummary {
  stage_id: string;
  version_id: string;
  pid: number;
  state: string;
  started_at: string;
  log_file: string;
}

export interface GameStateChangedEvent {
  stage_id: string;
  version_id: string | null;
  state: "LAUNCHING" | "RUNNING" | "EXITED" | "FAILED" | string;
  pid: number | null;
  exit_code: number | null;
  crashed: boolean;
  log_file: string | null;
  timestamp: string;
}

export interface GameTerminateResult {
  stage_id: string;
  pid: number;
  terminated: boolean;
}

export interface AccountSummary {
  uuid: string;
  username: string;
  last_login_at: string;
}

export interface DeviceCodePrompt {
  user_code: string;
  verification_uri: string;
  expires_in: number;
  message: string | null;
}

export interface AuthStatus {
  configured: boolean;
  logged_in: boolean;
  login_in_progress: boolean;
  login_mode: "pkce" | "device_code" | string | null;
  active_account: AccountSummary | null;
  device_code_prompt: DeviceCodePrompt | null;
  last_error: RpcError | null;
}

export interface RuntimeEnsureResponse {
  already_ready: boolean;
  task_id?: string | null;
  type?: string;
  stage_id?: string | null;
  major?: number;
  shared_key?: string;
  status?: TaskStatus;
  phase?: TaskPhase;
  cancellable?: boolean;
  started_at?: string | null;
}

export interface InstallEnsureResponse {
  already_installed: boolean;
  task_id?: string | null;
  type?: string;
  stage_id?: string | null;
  version_id?: string;
  mc_version?: string;
  loader?: string;
  loader_version?: string | null;
  shared_key?: string;
  status?: TaskStatus;
  phase?: TaskPhase;
  cancellable?: boolean;
  started_at?: string | null;
}

export interface SystemStateResponse {
  schema_version: number;
  data_dir: string;
  data_dir_mode: string;
  stages: StageSummary[];
  active_tasks: TaskSummary[];
  running_games?: RunningGameSummary[];
}

export interface SourceInspectResult {
  trust_status: "NEW" | "TRUSTED" | "KEY_ROTATED" | string;
  existing_stage_id: string | null;
  previous_fingerprint: string | null;
  suggested_stage_id: string;
  release_url: string;
  stage_url: string | null;
  pack_id: string;
  display_name: string;
  version: string;
  channel: string;
  published: string;
  key_id: string;
  public_key: string;
  public_key_fingerprint: string;
  mc_version: string | null;
  loader: string | null;
  loader_version: string | null;
}

export interface SourceTrustResult {
  trust_status: "NEW" | "TRUSTED" | "KEY_ROTATED" | string;
  stage: StageSummary;
}

export interface SourceRemoveResult {
  removed: boolean;
  stage_id: string;
  deleted_instance_files: boolean;
  deleted_stage_cache: boolean;
}

export interface OptionalGroupInfo {
  id: string;
  name: string;
  description: string;
  default_enabled: boolean;
  enabled: boolean;
  answered: boolean;
  file_count: number;
  total_bytes: number;
  requires: string[];
  conflicts: string[];
}

export interface SyncPlanResult {
  stage_id: string;
  current_version: string | null;
  target_version: string;
  up_to_date: boolean;
  changelog: string | null;
  summary: {
    add_count: number;
    update_count: number;
    remove_count: number;
    download_count: number;
    download_bytes: number;
  };
  optional_groups: OptionalGroupInfo[];
  unanswered_optional_group_ids: string[];
  planned_at: string;
}

export interface SyncApplyResponse {
  task_id: string;
  type: string;
  stage_id: string;
  status: TaskStatus;
  phase: TaskPhase;
  cancellable: boolean;
  queue_position: number | null;
  queued_at: string;
  started_at: string | null;
}

export interface SyncCancelResponse {
  task_id: string;
  accepted: boolean;
  already_cancelling: boolean;
  status?: string;
  reason?: string;
  phase: TaskPhase;
}

export interface ProgressEventPayload {
  task_id: string;
  stage_id: string | null;
  sequence: number;
  status: TaskStatus;
  phase: TaskPhase;
  cancellable: boolean;
  completed: number;
  total: number;
  bytes_done: number;
  bytes_total: number | null;
  speed_bps: number;
  eta_seconds: number | null;
  current_item: string | null;
}

export interface TaskFinishedEventPayload {
  task_id: string;
  stage_id: string | null;
  type: string;
  status: "COMPLETED" | "CANCELLED" | "FAILED" | string;
  stage_state: StageState;
  finished_at: string;
  duration_ms: number;
  result: Record<string, unknown> | null;
  error: RpcError | null;
}

export interface CloseRequestedPayload {
  active_task_count: number;
}

export interface LogEntry {
  id: number;
  time: string;
  level: "info" | "event" | "error";
  summary: string;
  detail?: string;
}
