import { Plus } from "lucide-react";
import { useSidecarStore } from "../store/sidecarStore";
import type { StageSummary } from "../types/ipc";
import { resolveStageTheme } from "../utils/themeColor";
import { StageLogo } from "./StageLogo";

interface StageSidebarProps {
  onOpenAddSource: () => void;
}

function SidebarStageRow({
  stage,
  selected,
  onSelect,
}: {
  stage: StageSummary;
  selected: boolean;
  onSelect: () => void;
}) {
  const presentation = useSidecarStore(
    (s) => s.stagePresentations[stage.stage_id],
  );
  const displayName =
    presentation?.display_name || stage.display_name || stage.stage_id;
  const theme = resolveStageTheme(
    presentation?.presentation.theme_color ?? stage.stage_theme_color,
  );
  const logoPath = presentation?.presentation.logo?.local_path;

  const statusDotClass =
    stage.state === "RUNNING"
      ? "bg-emerald-400 animate-pulse"
      : stage.state === "LAUNCHING"
        ? "bg-amber-400 animate-pulse"
        : stage.state === "SYNCING"
          ? "bg-sky-400 animate-pulse"
          : stage.state === "ERROR"
            ? "bg-red-400"
            : stage.last_synced_version
              ? "bg-emerald-400"
              : "bg-zinc-500";

  const statusLabel =
    stage.state === "RUNNING"
      ? "运行中"
      : stage.state === "LAUNCHING"
        ? "启动中"
        : stage.state === "SYNCING"
          ? "同步中"
          : stage.state === "ERROR"
            ? "同步异常"
            : stage.last_synced_version
              ? `v${stage.last_synced_version}`
              : "未同步";

  return (
    <button
      type="button"
      onClick={onSelect}
      className={`group relative flex w-full items-center gap-2.5 rounded-lg px-2.5 py-2 text-left transition-colors ${
        selected
          ? "bg-white/[0.09] text-zinc-100"
          : "text-zinc-400 hover:bg-white/[0.05] hover:text-zinc-200"
      }`}
    >
      {/* Active left indicator bar */}
      <span
        className={`absolute left-0 top-2 bottom-2 w-[3px] rounded-r-full transition-opacity ${
          selected ? "opacity-100" : "opacity-0 group-hover:opacity-40"
        }`}
        style={{ backgroundColor: theme.accent }}
      />

      <StageLogo
        localPath={logoPath}
        name={displayName}
        themeColor={theme.accent}
        size="sm"
      />

      <div className="min-w-0 flex-1">
        <div className="flex items-center gap-1.5">
          <span className="truncate text-[13px] font-medium leading-tight">
            {displayName}
          </span>
        </div>
        <div className="mt-0.5 flex items-center gap-1.5 text-[11px] text-zinc-500">
          <span
            className={`h-1.5 w-1.5 shrink-0 rounded-full ${statusDotClass}`}
          />
          <span className="truncate">{statusLabel}</span>
          {stage.mc_version && (
            <span className="truncate text-zinc-600">· {stage.mc_version}</span>
          )}
        </div>
      </div>
    </button>
  );
}

export function StageSidebar({ onOpenAddSource }: StageSidebarProps) {
  const stages = useSidecarStore((s) => s.stages);
  const selectedStageId = useSidecarStore((s) => s.selectedStageId);
  const selectStage = useSidecarStore((s) => s.selectStage);
  const hasHydratedState = useSidecarStore((s) => s.hasHydratedState);
  const isReady = useSidecarStore((s) => s.lifecycle?.state === "READY");

  return (
    <aside className="relative z-20 flex w-[232px] shrink-0 flex-col border-r border-white/[0.08] bg-[#0B0E14]/92">
      <div className="flex items-center justify-between px-3.5 pt-3.5 pb-2">
        <span className="text-[11px] font-semibold uppercase tracking-[0.12em] text-zinc-500">
          服务器源
        </span>
        <span className="text-[11px] text-zinc-600">{stages.length}</span>
      </div>

      <div className="flex-1 space-y-1 overflow-y-auto px-2 pb-2">
        {!hasHydratedState ? (
          <div className="rounded-lg border border-white/[0.06] bg-white/[0.02] px-3 py-5 text-center text-xs text-zinc-500">
            正在加载源列表…
          </div>
        ) : stages.length === 0 ? (
          <div className="rounded-lg border border-dashed border-white/10 px-3 py-5 text-center text-xs text-zinc-500">
            尚未订阅服务器源
          </div>
        ) : (
          stages.map((stage) => (
            <SidebarStageRow
              key={stage.stage_id}
              stage={stage}
              selected={stage.stage_id === selectedStageId}
              onSelect={() => selectStage(stage.stage_id)}
            />
          ))
        )}
      </div>

      <div className="border-t border-white/[0.08] p-2.5">
        <button
          type="button"
          disabled={!isReady}
          onClick={onOpenAddSource}
          className="flex w-full items-center justify-center gap-1.5 rounded-lg border border-white/10 bg-white/[0.04] px-3 py-2 text-xs font-medium text-zinc-200 transition-colors hover:border-white/20 hover:bg-white/[0.09] disabled:cursor-not-allowed disabled:opacity-40"
        >
          <Plus className="h-3.5 w-3.5" />
          <span>添加源</span>
        </button>
      </div>
    </aside>
  );
}
