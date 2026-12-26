import { useEffect, useState } from "react";
import {
  useSidecarStore,
  type ActiveTask,
  type LifecycleState,
  type StageRecord,
  type SyncPlanResult,
} from "./store/sidecarStore";

function formatBytes(bytes: number | null | undefined): string {
  if (bytes == null || bytes < 0) return "--";
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) {
    return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
  }
  return `${(bytes / (1024 * 1024 * 1024)).toFixed(2)} GB`;
}

function formatSpeed(bps: number | undefined): string {
  if (!bps || bps <= 0) return "--";
  return `${formatBytes(bps)}/s`;
}

function formatEta(seconds: number | null | undefined): string {
  if (seconds == null || seconds < 0) return "--";
  if (seconds < 60) return `${seconds}s`;
  const m = Math.floor(seconds / 60);
  const s = seconds % 60;
  return `${m}m${s}s`;
}

function lifecycleBadgeClass(state: LifecycleState | undefined): string {
  switch (state) {
    case "READY":
      return "border-emerald-500/40 bg-emerald-500/15 text-emerald-300";
    case "STARTING":
    case "RESTARTING":
      return "border-amber-500/40 bg-amber-500/15 text-amber-300";
    case "CRASHED":
      return "border-red-500/40 bg-red-500/15 text-red-300";
    default:
      return "border-zinc-700 bg-zinc-800 text-zinc-300";
  }
}

function stageBadgeClass(state: string): string {
  switch (state) {
    case "SYNCING":
      return "border-sky-500/40 bg-sky-500/15 text-sky-300";
    case "ERROR":
      return "border-red-500/40 bg-red-500/15 text-red-300";
    default:
      return "border-emerald-500/30 bg-emerald-500/10 text-emerald-300";
  }
}

function taskBadgeClass(status: string): string {
  switch (status) {
    case "QUEUED":
      return "border-amber-500/40 bg-amber-500/15 text-amber-300";
    case "CANCELLING":
      return "border-orange-500/40 bg-orange-500/15 text-orange-300";
    default:
      return "border-sky-500/40 bg-sky-500/15 text-sky-300";
  }
}

function StageCard({
  stage,
  plan,
}: {
  stage: StageRecord;
  plan: SyncPlanResult | undefined;
}) {
  const busy = useSidecarStore((s) => s.busy);
  const planStage = useSidecarStore((s) => s.planStage);
  const saveOptionalSelections = useSidecarStore(
    (s) => s.saveOptionalSelections,
  );
  const applyStage = useSidecarStore((s) => s.applyStage);
  const removeStage = useSidecarStore((s) => s.removeStage);

  const [deleteFiles, setDeleteFiles] = useState(false);
  const [groupDraft, setGroupDraft] = useState<Record<string, boolean>>({});

  useEffect(() => {
    if (!plan) return;
    const next: Record<string, boolean> = {};
    for (const g of plan.optional_groups) {
      next[g.id] = g.enabled;
    }
    setGroupDraft(next);
  }, [plan]);

  const isSyncing = stage.state === "SYNCING";
  const isPlanning = Boolean(busy[`plan:${stage.stage_id}`]);
  const isApplying = Boolean(busy[`apply:${stage.stage_id}`]);
  const isRemoving = Boolean(busy[`remove:${stage.stage_id}`]);
  const isSavingOpt = Boolean(busy[`opt:${stage.stage_id}`]);

  return (
    <div className="rounded-lg border border-zinc-800 bg-zinc-900/70 p-3 space-y-2.5">
      <div className="flex flex-wrap items-center gap-2">
        <span
          className={`rounded border px-1.5 py-0.5 text-[11px] font-medium ${stageBadgeClass(stage.state)}`}
        >
          {stage.state}
        </span>
        <span className="font-medium text-sm text-zinc-100">
          {stage.display_name}
        </span>
        <code className="rounded bg-zinc-950 px-1.5 py-0.5 text-xs text-zinc-400">
          {stage.stage_id}
        </code>
        <span className="text-xs text-zinc-400">
          已同步:{" "}
          <strong className="text-zinc-200">
            {stage.last_synced_version ?? "未同步"}
          </strong>
          {stage.last_known_version ? ` / 远端: ${stage.last_known_version}` : ""}
        </span>
        {(stage.mc_version || stage.loader) && (
          <span className="text-xs text-zinc-500">
            {[stage.mc_version, stage.loader, stage.loader_version]
              .filter(Boolean)
              .join(" · ")}
          </span>
        )}
      </div>

      <div className="text-[11px] text-zinc-500 break-all">
        {stage.release_url}
      </div>

      {stage.last_error && (
        <div className="rounded border border-red-500/35 bg-red-950/40 px-2.5 py-1.5 text-xs text-red-200">
          <span className="font-semibold">[{stage.last_error.code}]</span>{" "}
          {stage.last_error.message}
        </div>
      )}

      <div className="flex flex-wrap items-center gap-2">
        <button
          type="button"
          disabled={isPlanning}
          onClick={() => void planStage(stage.stage_id)}
          className="rounded border border-zinc-700 bg-zinc-800 px-2.5 py-1 text-xs text-zinc-100 hover:bg-zinc-700 disabled:opacity-50"
        >
          {isPlanning ? "演练中…" : "演练"}
        </button>
        <button
          type="button"
          disabled={isSyncing || isApplying}
          onClick={() => void applyStage(stage.stage_id)}
          className="rounded bg-sky-500 px-2.5 py-1 text-xs font-medium text-zinc-950 hover:bg-sky-400 disabled:opacity-50"
        >
          {isApplying ? "提交中…" : "同步"}
        </button>
        <div className="ml-auto flex items-center gap-2">
          <label className="flex items-center gap-1 text-xs text-zinc-400 select-none">
            <input
              type="checkbox"
              checked={deleteFiles}
              onChange={(e) => setDeleteFiles(e.target.checked)}
              className="accent-red-500"
            />
            删除实例文件
          </label>
          <button
            type="button"
            disabled={isSyncing || isRemoving}
            onClick={() => void removeStage(stage.stage_id, deleteFiles)}
            className="rounded border border-red-500/40 bg-red-950/40 px-2.5 py-1 text-xs text-red-200 hover:bg-red-900/50 disabled:opacity-50"
          >
            {isRemoving ? "移除中…" : "移除"}
          </button>
        </div>
      </div>

      {plan && (
        <div className="rounded border border-zinc-800 bg-zinc-950/80 p-2.5 space-y-2 text-xs">
          <div className="flex flex-wrap items-center justify-between gap-2">
            <div className="text-zinc-300">
              演练结果:{" "}
              <strong>
                {plan.current_version ?? "全新"} → {plan.target_version}
              </strong>
              {plan.up_to_date ? (
                <span className="ml-2 text-emerald-400">已是最新</span>
              ) : (
                <span className="ml-2 text-zinc-400">
                  +{plan.summary.add_count} / ~{plan.summary.update_count} / -
                  {plan.summary.remove_count} · 下载{" "}
                  {plan.summary.download_count} 项 (
                  {formatBytes(plan.summary.download_bytes)})
                </span>
              )}
            </div>
            <button
              type="button"
              disabled={isSyncing || isApplying}
              onClick={() => void applyStage(stage.stage_id, plan.target_version)}
              className="rounded border border-sky-500/40 bg-sky-500/15 px-2 py-0.5 text-sky-200 hover:bg-sky-500/25 disabled:opacity-50"
            >
              按 {plan.target_version} 同步
            </button>
          </div>

          {plan.changelog && (
            <p className="whitespace-pre-wrap rounded bg-zinc-900 px-2 py-1 text-[11px] text-zinc-300">
              {plan.changelog}
            </p>
          )}

          {plan.optional_groups.length > 0 && (
            <div className="space-y-1.5 pt-1 border-t border-zinc-800">
              <div className="flex items-center justify-between">
                <span className="text-zinc-400 font-medium">
                  可选包组 ({plan.optional_groups.length})
                </span>
                <button
                  type="button"
                  disabled={isSyncing || isSavingOpt}
                  onClick={() =>
                    void saveOptionalSelections(stage.stage_id, groupDraft)
                  }
                  className="rounded border border-emerald-500/40 bg-emerald-500/15 px-2 py-0.5 text-emerald-200 hover:bg-emerald-500/25 disabled:opacity-50"
                >
                  {isSavingOpt ? "保存中…" : "保存可选包"}
                </button>
              </div>
              <div className="grid grid-cols-1 sm:grid-cols-2 gap-1.5">
                {plan.optional_groups.map((g) => (
                  <label
                    key={g.id}
                    className="flex items-start gap-2 rounded border border-zinc-800 bg-zinc-900/60 px-2 py-1.5 cursor-pointer"
                  >
                    <input
                      type="checkbox"
                      checked={Boolean(groupDraft[g.id])}
                      onChange={(e) =>
                        setGroupDraft((prev) => ({
                          ...prev,
                          [g.id]: e.target.checked,
                        }))
                      }
                      className="mt-0.5 accent-sky-500"
                    />
                    <span className="leading-tight">
                      <span className="text-zinc-200 font-medium">
                        {g.name}
                      </span>{" "}
                      <code className="text-[10px] text-zinc-500">{g.id}</code>
                      <span className="block text-[11px] text-zinc-400">
                        {g.file_count} 文件 · {formatBytes(g.total_bytes)}
                        {!g.answered ? " · 未选择" : ""}
                      </span>
                    </span>
                  </label>
                ))}
              </div>
            </div>
          )}
        </div>
      )}
    </div>
  );
}

function TaskRow({ task }: { task: ActiveTask }) {
  const cancelTask = useSidecarStore((s) => s.cancelTask);
  const busy = useSidecarStore((s) => s.busy);
  const isCancellingReq = Boolean(busy[`cancel:${task.task_id}`]);

  const pct =
    task.bytes_total && task.bytes_total > 0
      ? Math.min(100, Math.round((task.bytes_done / task.bytes_total) * 100))
      : task.total > 0
        ? Math.min(100, Math.round((task.completed / task.total) * 100))
        : 0;

  return (
    <div className="rounded-lg border border-zinc-800 bg-zinc-900/70 p-2.5 space-y-1.5 text-xs">
      <div className="flex flex-wrap items-center gap-2">
        <span
          className={`rounded border px-1.5 py-0.5 text-[11px] font-medium ${taskBadgeClass(task.status)}`}
        >
          {task.status}
        </span>
        <span className="rounded border border-zinc-700 bg-zinc-800 px-1.5 py-0.5 text-[11px] text-zinc-300">
          {task.phase}
        </span>
        {task.queue_position != null && (
          <span className="rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-[11px] text-amber-200">
            队列 #{task.queue_position}
          </span>
        )}
        <strong className="text-zinc-100">{task.stage_id}</strong>
        <code className="text-[11px] text-zinc-500">{task.task_id}</code>
        <button
          type="button"
          disabled={!task.cancellable || isCancellingReq}
          onClick={() => void cancelTask(task.task_id)}
          className="ml-auto rounded border border-red-500/40 bg-red-950/40 px-2 py-0.5 text-xs text-red-200 hover:bg-red-900/50 disabled:opacity-40"
        >
          {isCancellingReq ? "取消中…" : "取消"}
        </button>
      </div>

      <div className="h-1.5 w-full overflow-hidden rounded bg-zinc-800">
        <div
          className={`h-full transition-all ${task.status === "QUEUED" ? "bg-amber-500/50" : "bg-sky-500"}`}
          style={{ width: `${task.status === "QUEUED" ? 0 : pct}%` }}
        />
      </div>

      <div className="flex flex-wrap items-center gap-3 text-[11px] text-zinc-400">
        <span>
          进度: {task.completed}/{task.total} ({pct}%)
        </span>
        <span>
          字节: {formatBytes(task.bytes_done)} / {formatBytes(task.bytes_total)}
        </span>
        <span>速率: {formatSpeed(task.speed_bps)}</span>
        <span>ETA: {formatEta(task.eta_seconds)}</span>
        {task.current_item && (
          <span className="truncate max-w-xs text-zinc-500">
            当前: {task.current_item}
          </span>
        )}
      </div>
    </div>
  );
}

export function App() {
  const lifecycle = useSidecarStore((s) => s.lifecycle);
  const stages = useSidecarStore((s) => s.stages);
  const activeTasks = useSidecarStore((s) => s.activeTasks);
  const plansByStage = useSidecarStore((s) => s.plansByStage);
  const inspectResult = useSidecarStore((s) => s.inspectResult);
  const stderrLogs = useSidecarStore((s) => s.stderrLogs);
  const stderrOpen = useSidecarStore((s) => s.stderrOpen);
  const closePrompt = useSidecarStore((s) => s.closePrompt);
  const eventLogs = useSidecarStore((s) => s.eventLogs);
  const busy = useSidecarStore((s) => s.busy);

  const initListeners = useSidecarStore((s) => s.initListeners);
  const refreshState = useSidecarStore((s) => s.refreshState);
  const ping = useSidecarStore((s) => s.ping);
  const restartSidecar = useSidecarStore((s) => s.restartSidecar);
  const fetchStderrLogs = useSidecarStore((s) => s.fetchStderrLogs);
  const setStderrOpen = useSidecarStore((s) => s.setStderrOpen);
  const inspectSource = useSidecarStore((s) => s.inspectSource);
  const trustSource = useSidecarStore((s) => s.trustSource);
  const clearInspectResult = useSidecarStore((s) => s.clearInspectResult);
  const clearLogs = useSidecarStore((s) => s.clearLogs);
  const confirmClose = useSidecarStore((s) => s.confirmClose);
  const dismissClosePrompt = useSidecarStore((s) => s.dismissClosePrompt);

  const [releaseUrl, setReleaseUrl] = useState("");
  const [publicKey, setPublicKey] = useState("");
  const [stageUrl, setStageUrl] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [stageIdInput, setStageIdInput] = useState("");
  const [confirmKeyRotation, setConfirmKeyRotation] = useState(false);

  useEffect(() => {
    let cleanup: (() => void) | undefined;
    let cancelled = false;
    void initListeners().then((fn) => {
      if (cancelled) {
        fn();
      } else {
        cleanup = fn;
      }
    });
    return () => {
      cancelled = true;
      cleanup?.();
    };
  }, [initListeners]);

  useEffect(() => {
    if (inspectResult) {
      setConfirmKeyRotation(false);
      setStageIdInput(
        inspectResult.existing_stage_id ?? inspectResult.suggested_stage_id,
      );
      if (!displayName.trim()) {
        setDisplayName(inspectResult.display_name);
      }
    }
  }, [inspectResult]);

  const isReady = lifecycle?.state === "READY";
  const needsRotationConfirm = inspectResult?.trust_status === "KEY_ROTATED";

  const handleToggleStderr = async () => {
    const next = !stderrOpen;
    setStderrOpen(next);
    if (next) {
      await fetchStderrLogs();
    }
  };

  const handleInspectSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    await inspectSource({
      release_url: releaseUrl.trim(),
      public_key: publicKey.trim(),
      stage_url: stageUrl.trim() || undefined,
    });
  };

  const handleConfirmTrust = async () => {
    if (!inspectResult) return;
    const ok = await trustSource({
      release_url: inspectResult.release_url,
      public_key: inspectResult.public_key,
      expected_public_key_fingerprint: inspectResult.public_key_fingerprint,
      stage_url: stageUrl.trim() || null,
      stage_id: stageIdInput.trim() || undefined,
      display_name: displayName.trim() || undefined,
      allow_key_rotation: confirmKeyRotation,
    });
    if (ok) {
      setReleaseUrl("");
      setPublicKey("");
      setStageUrl("");
      setDisplayName("");
      setStageIdInput("");
      setConfirmKeyRotation(false);
    }
  };

  return (
    <div className="min-h-screen bg-zinc-950 text-zinc-100 flex flex-col">
      {/* 关窗确认横幅 */}
      {closePrompt && (
        <div className="border-b border-amber-500/40 bg-amber-950/70 px-4 py-2.5 flex flex-wrap items-center gap-3 text-xs text-amber-100">
          <span className="font-medium">
            当前仍有 {closePrompt.activeTaskCount} 个在途同步任务。确认关闭将优雅停止侧车并退出窗口。
          </span>
          <div className="ml-auto flex items-center gap-2">
            <button
              type="button"
              onClick={dismissClosePrompt}
              className="rounded border border-amber-500/40 px-2.5 py-1 hover:bg-amber-900/50"
            >
              继续同步
            </button>
            <button
              type="button"
              disabled={Boolean(busy.close)}
              onClick={() => void confirmClose()}
              className="rounded bg-red-600 px-2.5 py-1 font-medium text-white hover:bg-red-500 disabled:opacity-50"
            >
              {busy.close ? "关闭中…" : "确认关闭"}
            </button>
          </div>
        </div>
      )}

      {/* 顶部状态栏 */}
      <header className="border-b border-zinc-800 bg-zinc-900/90 px-4 py-2.5 flex flex-wrap items-center gap-3">
        <div className="flex items-center gap-2">
          <span className="text-sm font-semibold tracking-tight">
            Chiffon Launcher · M1.4 联调调试台
          </span>
          <span
            className={`rounded border px-2 py-0.5 text-xs font-semibold ${lifecycleBadgeClass(lifecycle?.state)}`}
          >
            {lifecycle?.state ?? "INIT"}
          </span>
          {lifecycle?.pid && (
            <span className="text-xs text-zinc-500">PID {lifecycle.pid}</span>
          )}
          {lifecycle && lifecycle.restart_count > 0 && (
            <span className="text-xs text-amber-400">
              重启 {lifecycle.restart_count}/{lifecycle.max_restarts}
            </span>
          )}
        </div>

        <div className="text-xs text-zinc-400 truncate max-w-md">
          data_dir:{" "}
          <code className="text-zinc-200">{lifecycle?.data_dir ?? "--"}</code>
          {lifecycle?.data_dir_mode && (
            <span className="ml-1.5 rounded bg-zinc-800 px-1.5 py-0.5 text-[11px] text-zinc-300">
              {lifecycle.data_dir_mode}
            </span>
          )}
        </div>

        <div className="ml-auto flex flex-wrap items-center gap-2">
          <button
            type="button"
            disabled={!isReady || Boolean(busy.ping)}
            onClick={() => void ping()}
            className="rounded border border-zinc-700 bg-zinc-800 px-2.5 py-1 text-xs hover:bg-zinc-700 disabled:opacity-40"
          >
            Ping
          </button>
          <button
            type="button"
            disabled={!isReady || Boolean(busy.refreshState)}
            onClick={() => void refreshState()}
            className="rounded border border-zinc-700 bg-zinc-800 px-2.5 py-1 text-xs hover:bg-zinc-700 disabled:opacity-40"
          >
            刷新状态
          </button>
          <button
            type="button"
            disabled={Boolean(busy.restart)}
            onClick={() => void restartSidecar()}
            className="rounded border border-amber-500/40 bg-amber-500/10 px-2.5 py-1 text-xs text-amber-200 hover:bg-amber-500/20 disabled:opacity-40"
          >
            {busy.restart ? "重启中…" : "重启侧车"}
          </button>
          <button
            type="button"
            onClick={() => void handleToggleStderr()}
            className="rounded border border-zinc-700 bg-zinc-800 px-2.5 py-1 text-xs hover:bg-zinc-700"
          >
            {stderrOpen ? "收起 Stderr" : "Stderr 日志"}
          </button>
        </div>
      </header>

      {lifecycle?.last_error && (
        <div className="border-b border-red-500/30 bg-red-950/50 px-4 py-1.5 text-xs text-red-200">
          侧车异常: {lifecycle.last_error}
        </div>
      )}

      {/* Stderr 抽屉 */}
      {stderrOpen && (
        <section className="border-b border-zinc-800 bg-zinc-950 px-4 py-2.5 space-y-2">
          <div className="flex items-center justify-between">
            <h2 className="text-xs font-medium text-zinc-400">
              最近 Stderr 日志（最多 200 行，当前 {stderrLogs.length} 行）
            </h2>
            <button
              type="button"
              onClick={() => void fetchStderrLogs()}
              className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5 text-[11px] hover:bg-zinc-800"
            >
              刷新日志
            </button>
          </div>
          <pre className="max-h-48 overflow-y-auto rounded border border-zinc-800 bg-black/70 p-2 text-[11px] leading-relaxed text-zinc-300 font-mono whitespace-pre-wrap">
            {stderrLogs.length > 0 ? stderrLogs.join("\n") : "(暂无 stderr 输出)"}
          </pre>
        </section>
      )}

      {/* 主内容区 */}
      <main className="flex-1 p-4 space-y-4 max-w-6xl w-full mx-auto">
        {/* 源探测与信任表单 */}
        <section className="rounded-xl border border-zinc-800 bg-zinc-900/60 p-4 space-y-3">
          <h2 className="text-sm font-semibold text-zinc-200">
            源探测与信任 (source.inspect / source.trust)
          </h2>
          <form
            onSubmit={(e) => void handleInspectSubmit(e)}
            className="grid grid-cols-1 md:grid-cols-2 gap-2.5 text-xs"
          >
            <input
              type="text"
              required
              placeholder="release_url (https://... 或 http://127.0.0.1:...)"
              value={releaseUrl}
              onChange={(e) => setReleaseUrl(e.target.value)}
              className="rounded border border-zinc-700 bg-zinc-950 px-2.5 py-1.5 text-zinc-100 placeholder:text-zinc-500"
            />
            <input
              type="text"
              required
              placeholder="public_key (Ed25519 SPKI/Raw Base64)"
              value={publicKey}
              onChange={(e) => setPublicKey(e.target.value)}
              className="rounded border border-zinc-700 bg-zinc-950 px-2.5 py-1.5 text-zinc-100 placeholder:text-zinc-500 font-mono"
            />
            <input
              type="text"
              placeholder="stage_url (可选)"
              value={stageUrl}
              onChange={(e) => setStageUrl(e.target.value)}
              className="rounded border border-zinc-700 bg-zinc-950 px-2.5 py-1.5 text-zinc-100 placeholder:text-zinc-500"
            />
            <div className="flex gap-2">
              <input
                type="text"
                placeholder="display_name (可选)"
                value={displayName}
                onChange={(e) => setDisplayName(e.target.value)}
                className="flex-1 rounded border border-zinc-700 bg-zinc-950 px-2.5 py-1.5 text-zinc-100 placeholder:text-zinc-500"
              />
              <button
                type="submit"
                disabled={!isReady || Boolean(busy.inspect)}
                className="rounded bg-sky-500 px-4 py-1.5 font-medium text-zinc-950 hover:bg-sky-400 disabled:opacity-50"
              >
                {busy.inspect ? "探测中…" : "探测"}
              </button>
            </div>
          </form>

          {inspectResult && (
            <div className="rounded-lg border border-zinc-700 bg-zinc-950 p-3 space-y-2 text-xs">
              <div className="flex flex-wrap items-center gap-2">
                <span
                  className={`rounded border px-1.5 py-0.5 font-semibold ${
                    inspectResult.trust_status === "KEY_ROTATED"
                      ? "border-amber-500/50 bg-amber-500/15 text-amber-300"
                      : inspectResult.trust_status === "TRUSTED"
                        ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-300"
                        : "border-sky-500/40 bg-sky-500/15 text-sky-300"
                  }`}
                >
                  {inspectResult.trust_status}
                </span>
                <strong>{inspectResult.pack_id}</strong>
                <span className="text-zinc-400">v{inspectResult.version}</span>
                {inspectResult.mc_version && (
                  <span className="text-zinc-500">
                    MC {inspectResult.mc_version} {inspectResult.loader ?? ""}
                  </span>
                )}
                <button
                  type="button"
                  onClick={clearInspectResult}
                  className="ml-auto text-zinc-500 hover:text-zinc-300"
                >
                  关闭预览
                </button>
              </div>

              <div className="font-mono text-[11px] text-zinc-300 break-all">
                指纹 (SHA-256): {inspectResult.public_key_fingerprint}
              </div>
              {inspectResult.previous_fingerprint && (
                <div className="font-mono text-[11px] text-amber-300 break-all">
                  旧指纹: {inspectResult.previous_fingerprint}
                </div>
              )}

              <div className="flex flex-wrap items-center gap-2 pt-1">
                <label className="flex items-center gap-1.5 text-zinc-400">
                  stage_id:
                  <input
                    type="text"
                    value={stageIdInput}
                    disabled={Boolean(inspectResult.existing_stage_id)}
                    onChange={(e) => setStageIdInput(e.target.value)}
                    className="rounded border border-zinc-700 bg-zinc-900 px-2 py-0.5 text-zinc-100 font-mono disabled:opacity-60"
                  />
                </label>

                {needsRotationConfirm && (
                  <label className="flex items-center gap-1.5 text-amber-200 select-none">
                    <input
                      type="checkbox"
                      checked={confirmKeyRotation}
                      onChange={(e) => setConfirmKeyRotation(e.target.checked)}
                      className="accent-amber-500"
                    />
                    显式确认允许公钥轮换 (allow_key_rotation)
                  </label>
                )}

                <button
                  type="button"
                  disabled={
                    Boolean(busy.trust) ||
                    (needsRotationConfirm && !confirmKeyRotation)
                  }
                  onClick={() => void handleConfirmTrust()}
                  className="ml-auto rounded bg-emerald-500 px-3 py-1 font-medium text-zinc-950 hover:bg-emerald-400 disabled:opacity-50"
                >
                  {busy.trust ? "提交中…" : "确认信任"}
                </button>
              </div>
            </div>
          )}
        </section>

        {/* 全局任务队列面板 */}
        <section className="rounded-xl border border-zinc-800 bg-zinc-900/60 p-4 space-y-2.5">
          <div className="flex items-center justify-between">
            <h2 className="text-sm font-semibold text-zinc-200">
              全局任务队列 ({activeTasks.length})
            </h2>
            <span className="text-[11px] text-zinc-500">
              运行中在前 · QUEUED 按 FIFO 位次在后
            </span>
          </div>
          {activeTasks.length === 0 ? (
            <p className="text-xs text-zinc-500">当前无在途同步任务。</p>
          ) : (
            <div className="space-y-2">
              {activeTasks.map((task) => (
                <TaskRow key={task.task_id} task={task} />
              ))}
            </div>
          )}
        </section>

        {/* 已订阅舞台列表 */}
        <section className="rounded-xl border border-zinc-800 bg-zinc-900/60 p-4 space-y-2.5">
          <div className="flex items-center justify-between">
            <h2 className="text-sm font-semibold text-zinc-200">
              已订阅舞台 ({stages.length})
            </h2>
          </div>
          {stages.length === 0 ? (
            <p className="text-xs text-zinc-500">
              暂无已订阅源，请在上方表单探测并信任源。
            </p>
          ) : (
            <div className="space-y-2.5">
              {stages.map((stage) => (
                <StageCard
                  key={stage.stage_id}
                  stage={stage}
                  plan={plansByStage[stage.stage_id]}
                />
              ))}
            </div>
          )}
        </section>
      </main>

      {/* 底部紧凑滚动事件/错误日志区 */}
      <footer className="border-t border-zinc-800 bg-zinc-900/90 px-4 py-2 space-y-1.5">
        <div className="flex items-center justify-between">
          <span className="text-xs font-medium text-zinc-400">
            事件与错误日志 ({eventLogs.length})
          </span>
          <button
            type="button"
            onClick={clearLogs}
            className="text-[11px] text-zinc-500 hover:text-zinc-300"
          >
            清空
          </button>
        </div>
        <div className="max-h-36 overflow-y-auto rounded border border-zinc-800 bg-zinc-950 p-2 font-mono text-[11px] space-y-0.5">
          {eventLogs.length === 0 ? (
            <div className="text-zinc-600">(等待事件…)</div>
          ) : (
            eventLogs.map((entry) => (
              <div key={entry.id} className="flex gap-2 leading-snug">
                <span className="text-zinc-600 shrink-0">{entry.time}</span>
                <span
                  className={
                    entry.level === "error"
                      ? "text-red-400 shrink-0"
                      : entry.level === "event"
                        ? "text-sky-400 shrink-0"
                        : "text-emerald-400 shrink-0"
                  }
                >
                  [{entry.level}]
                </span>
                <span className="text-zinc-200">{entry.summary}</span>
                {entry.detail && (
                  <span className="text-zinc-500 truncate">{entry.detail}</span>
                )}
              </div>
            ))
          )}
        </div>
      </footer>
    </div>
  );
}
