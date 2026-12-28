import { Check, Download, Package, RefreshCw, X } from "lucide-react";
import { useEffect, useState } from "react";
import { useSidecarStore, useStageById } from "../store/sidecarStore";
import { formatBytes } from "../utils/format";
import { ErrorNotice } from "./ErrorNotice";
import { SanitizedMarkdown } from "./SanitizedMarkdown";

interface PlanModalProps {
  stageId: string | null;
  onClose: () => void;
  onOpenDiagnostics: () => void;
}

export function PlanModal({
  stageId,
  onClose,
  onOpenDiagnostics,
}: PlanModalProps) {
  const stage = useStageById(stageId);
  const plan = useSidecarStore((s) =>
    stageId ? s.plansByStage[stageId] : undefined,
  );
  const planError = useSidecarStore((s) =>
    stageId ? (s.planErrorsByStage[stageId] ?? null) : null,
  );
  const pendingActions = useSidecarStore((s) => s.pendingActions);
  const isReady = useSidecarStore((s) => s.lifecycle?.state === "READY");
  const planStage = useSidecarStore((s) => s.planStage);
  const saveOptionalSelections = useSidecarStore(
    (s) => s.saveOptionalSelections,
  );
  const applyStage = useSidecarStore((s) => s.applyStage);

  const [groupDraft, setGroupDraft] = useState<Record<string, boolean>>({});
  const [savedNotice, setSavedNotice] = useState(false);

  useEffect(() => {
    if (!stageId) return;
    setSavedNotice(false);
    void planStage(stageId);
  }, [stageId, planStage]);

  useEffect(() => {
    if (!plan) return;
    const next: Record<string, boolean> = {};
    for (const g of plan.optional_groups) {
      next[g.id] = g.enabled;
    }
    setGroupDraft(next);
  }, [plan]);

  if (!stageId || !stage) return null;

  const isPlanning = Boolean(pendingActions[`plan:${stageId}`]);
  const isSavingOpt = Boolean(pendingActions[`opt:${stageId}`]);
  const isApplying = Boolean(pendingActions[`apply:${stageId}`]);
  const isSyncing = stage.state === "SYNCING";

  const handleSaveOptional = async () => {
    setSavedNotice(false);
    const ok = await saveOptionalSelections(stageId, groupDraft);
    if (ok) {
      setSavedNotice(true);
    }
  };

  const handleApplyWithVersion = async () => {
    if (!plan) return;
    const ok = await applyStage(stageId, plan.target_version);
    if (ok) {
      onClose();
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4">
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="plan-modal-title"
        className="flex max-h-[85vh] w-full max-w-2xl flex-col overflow-hidden rounded-xl border border-white/12 bg-[#10141D] shadow-2xl"
      >
        <div className="flex items-center justify-between border-b border-white/[0.08] px-5 py-3.5">
          <div className="flex items-center gap-2">
            <Package className="h-4 w-4 text-sky-400" />
            <h2
              id="plan-modal-title"
              className="text-sm font-semibold text-zinc-100"
            >
              演练与可选包 · {stage.display_name}
            </h2>
          </div>
          <div className="flex items-center gap-1.5">
            <button
              type="button"
              disabled={!isReady || isPlanning}
              onClick={() => void planStage(stageId)}
              className="inline-flex items-center gap-1 rounded-md border border-white/10 bg-white/[0.04] px-2.5 py-1 text-[11px] text-zinc-300 hover:bg-white/10 disabled:cursor-not-allowed disabled:opacity-45"
            >
              <RefreshCw
                className={`h-3 w-3 ${isPlanning ? "animate-spin" : ""}`}
              />
              <span>重新演练</span>
            </button>
            <button
              type="button"
              onClick={onClose}
              aria-label="关闭"
              className="rounded-md p-1 text-zinc-400 hover:bg-white/10 hover:text-zinc-100"
            >
              <X className="h-4 w-4" />
            </button>
          </div>
        </div>

        <div className="flex-1 space-y-4 overflow-y-auto p-5 text-xs">
          {stage.last_error?.code === "PLAN_STALE" && (
            <ErrorNotice
              error={stage.last_error}
              variant="inline"
              extraAction={{
                label: isPlanning ? "演练中…" : "一键重新演练",
                onClick: () => void planStage(stageId),
                disabled: !isReady || isPlanning,
              }}
              onOpenDiagnostics={onOpenDiagnostics}
            />
          )}

          {planError && (
            <ErrorNotice
              error={planError}
              variant="inline"
              onRetry={
                planError.retryable ? () => void planStage(stageId) : undefined
              }
              retryLabel="重新演练"
              retryDisabled={!isReady || isPlanning}
              onOpenDiagnostics={onOpenDiagnostics}
            />
          )}

          {isPlanning && !plan ? (
            <div className="py-12 text-center text-zinc-400">
              正在校验签名并计算增量差异…
            </div>
          ) : !plan ? (
            <div className="py-8 text-center text-zinc-500">
              尚未获取到演练结果，请点击「重新演练」重试或检查诊断日志。
            </div>
          ) : (
            <>
              {/* Version & Diff summary */}
              <div className="rounded-xl border border-white/10 bg-[#0A0D13] p-4 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <div className="text-[11px] text-zinc-500">版本变更</div>
                    <div className="mt-0.5 text-sm font-semibold text-zinc-100">
                      {plan.current_version ? `v${plan.current_version}` : "全新安装"}{" "}
                      → v{plan.target_version}
                    </div>
                  </div>
                  {plan.up_to_date ? (
                    <span className="rounded-full border border-emerald-500/40 bg-emerald-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-emerald-300">
                      已是最新版本
                    </span>
                  ) : (
                    <span className="rounded-full border border-sky-500/40 bg-sky-500/15 px-2.5 py-0.5 text-[11px] font-semibold text-sky-200">
                      需下载 {plan.summary.download_count} 项 (
                      {formatBytes(plan.summary.download_bytes)})
                    </span>
                  )}
                </div>

                <div className="grid grid-cols-4 gap-2 text-center">
                  <div className="rounded-lg border border-white/[0.06] bg-white/[0.02] py-2">
                    <div className="text-[10px] text-zinc-500">新增</div>
                    <div className="mt-0.5 text-sm font-semibold text-emerald-300">
                      +{plan.summary.add_count}
                    </div>
                  </div>
                  <div className="rounded-lg border border-white/[0.06] bg-white/[0.02] py-2">
                    <div className="text-[10px] text-zinc-500">更新</div>
                    <div className="mt-0.5 text-sm font-semibold text-sky-300">
                      ~{plan.summary.update_count}
                    </div>
                  </div>
                  <div className="rounded-lg border border-white/[0.06] bg-white/[0.02] py-2">
                    <div className="text-[10px] text-zinc-500">移除</div>
                    <div className="mt-0.5 text-sm font-semibold text-amber-300">
                      -{plan.summary.remove_count}
                    </div>
                  </div>
                  <div className="rounded-lg border border-white/[0.06] bg-white/[0.02] py-2">
                    <div className="text-[10px] text-zinc-500">下载量</div>
                    <div className="mt-0.5 text-sm font-semibold text-zinc-200">
                      {formatBytes(plan.summary.download_bytes)}
                    </div>
                  </div>
                </div>
              </div>

              {/* Release changelog */}
              {plan.changelog && (
                <div className="space-y-1.5">
                  <h3 className="text-[11px] font-semibold uppercase tracking-wider text-zinc-400">
                    版本更新日志
                  </h3>
                  <div className="rounded-lg border border-white/[0.08] bg-[#0A0D13] p-3 select-text">
                    <SanitizedMarkdown content={plan.changelog} />
                  </div>
                </div>
              )}

              {/* Optional groups */}
              <div className="space-y-2">
                <div className="flex items-center justify-between">
                  <h3 className="text-[11px] font-semibold uppercase tracking-wider text-zinc-400">
                    可选内容组 ({plan.optional_groups.length})
                  </h3>
                  {savedNotice && (
                    <span className="inline-flex items-center gap-1 text-[11px] text-emerald-400">
                      <Check className="h-3 w-3" />
                      已保存并重新演练
                    </span>
                  )}
                </div>

                {plan.optional_groups.length === 0 ? (
                  <p className="rounded-lg border border-white/[0.06] bg-white/[0.02] px-3 py-4 text-center text-zinc-500">
                    此整合包未声明可选包组。
                  </p>
                ) : (
                  <div className="grid grid-cols-1 gap-2 sm:grid-cols-2">
                    {plan.optional_groups.map((g) => (
                      <label
                        key={g.id}
                        className="flex cursor-pointer items-start gap-2.5 rounded-lg border border-white/10 bg-[#0A0D13] p-3 transition-colors hover:border-white/20"
                      >
                        <input
                          type="checkbox"
                          checked={Boolean(groupDraft[g.id])}
                          disabled={isSyncing}
                          onChange={(e) => {
                            setSavedNotice(false);
                            setGroupDraft((prev) => ({
                              ...prev,
                              [g.id]: e.target.checked,
                            }));
                          }}
                          className="mt-0.5 accent-sky-500"
                        />
                        <span className="min-w-0 flex-1 space-y-0.5">
                          <span className="flex flex-wrap items-center gap-1.5">
                            <span className="font-medium text-zinc-100">
                              {g.name}
                            </span>
                            <code className="rounded bg-white/[0.06] px-1 text-[10px] text-zinc-400">
                              {g.id}
                            </code>
                            {!g.answered && (
                              <span className="rounded bg-amber-500/15 px-1 text-[10px] text-amber-300">
                                待确认
                              </span>
                            )}
                          </span>
                          {g.description && (
                            <span className="block text-[11px] text-zinc-400">
                              {g.description}
                            </span>
                          )}
                          <span className="block text-[11px] text-zinc-500">
                            {g.file_count} 文件 · {formatBytes(g.total_bytes)}
                          </span>
                        </span>
                      </label>
                    ))}
                  </div>
                )}
              </div>
            </>
          )}
        </div>

        {/* Footer actions */}
        <div className="flex items-center justify-between border-t border-white/[0.08] bg-[#0B0E14] px-5 py-3">
          {plan && plan.optional_groups.length > 0 ? (
            <button
              type="button"
              disabled={!isReady || isSyncing || isSavingOpt || isPlanning}
              onClick={() => void handleSaveOptional()}
              className="rounded-lg border border-emerald-500/40 bg-emerald-500/15 px-3.5 py-2 text-xs font-medium text-emerald-200 hover:bg-emerald-500/25 disabled:cursor-not-allowed disabled:opacity-45"
            >
              {isSavingOpt ? "保存中…" : "保存可选包设置"}
            </button>
          ) : (
            <div />
          )}

          <div className="flex items-center gap-2">
            <button
              type="button"
              onClick={onClose}
              className="rounded-lg border border-white/12 px-3.5 py-2 text-xs text-zinc-300 hover:bg-white/[0.06]"
            >
              关闭
            </button>
            {plan && (
              <button
                type="button"
                disabled={!isReady || isSyncing || isApplying}
                onClick={() => void handleApplyWithVersion()}
                className="inline-flex items-center gap-1.5 rounded-lg bg-sky-500 px-4 py-2 text-xs font-semibold text-zinc-950 hover:bg-sky-400 disabled:cursor-not-allowed disabled:opacity-45"
              >
                <Download className="h-3.5 w-3.5" />
                <span>
                  {isApplying ? "提交中…" : `按 v${plan.target_version} 同步`}
                </span>
              </button>
            )}
          </div>
        </div>
      </div>
    </div>
  );
}
