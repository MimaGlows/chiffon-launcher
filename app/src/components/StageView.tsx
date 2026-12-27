import {
  AlertTriangle,
  BookOpen,
  Code2,
  Download,
  ExternalLink,
  Globe,
  MessageCircle,
  MessageSquareText,
  MessagesSquare,
  Pin,
  Plus,
  RefreshCw,
  SlidersHorizontal,
  Trash2,
  Tv,
  WifiOff,
  X,
} from "lucide-react";
import { useMemo, type ComponentType } from "react";
import { openExternalUrl } from "../lib/tauriApi";
import {
  useSidecarStore,
  useStageActiveTask,
  useStageById,
  useStageError,
  useStagePresentation,
} from "../store/sidecarStore";
import type { StageAnnouncement, StageLink, StageSummary } from "../types/ipc";
import { formatDateLabel } from "../utils/format";
import { resolveStageTheme } from "../utils/themeColor";
import { SanitizedMarkdown } from "./SanitizedMarkdown";
import { StageBackground } from "./StageBackground";
import { StageLogo } from "./StageLogo";

interface StageViewProps {
  onOpenAddSource: () => void;
  onOpenPlan: (stageId: string) => void;
  onOpenRemove: (stage: StageSummary) => void;
  onOpenTasks: () => void;
}

const LINK_ICON_MAP: Record<string, ComponentType<{ className?: string }>> = {
  website: Globe,
  discord: MessageCircle,
  qq: MessagesSquare,
  github: Code2,
  wiki: BookOpen,
  bilibili: Tv,
  forum: MessageSquareText,
  other: ExternalLink,
};

function LinkPill({ link }: { link: StageLink }) {
  const Icon = LINK_ICON_MAP[link.icon] ?? ExternalLink;
  const handleClick = () => {
    void openExternalUrl(link.url).catch(() => {
      // Rust guard rejects non-https URLs cleanly
    });
  };

  return (
    <button
      type="button"
      title={link.url}
      onClick={handleClick}
      className="inline-flex items-center gap-1.5 rounded-full border border-white/12 bg-black/45 px-3 py-1.5 text-xs font-medium text-zinc-200 transition-colors hover:border-white/25 hover:bg-white/12 hover:text-white"
    >
      <Icon className="h-3.5 w-3.5 text-zinc-400" />
      <span>{link.label}</span>
    </button>
  );
}

function AnnouncementEntry({ item }: { item: StageAnnouncement }) {
  return (
    <article className="rounded-lg border border-white/[0.07] bg-white/[0.03] px-3.5 py-3 space-y-1.5">
      <div className="flex flex-wrap items-center gap-2">
        {item.pinned && (
          <span
            className="inline-flex items-center gap-1 rounded px-1.5 py-0.5 text-[10px] font-semibold"
            style={{
              backgroundColor: "rgba(var(--stage-accent-rgb), 0.18)",
              color: "var(--stage-accent)",
            }}
          >
            <Pin className="h-2.5 w-2.5" />
            置顶
          </span>
        )}
        <h3 className="text-[13px] font-semibold text-zinc-100 leading-snug">
          {item.title}
        </h3>
        {item.date && (
          <span className="ml-auto text-[11px] text-zinc-500">
            {formatDateLabel(item.date)}
          </span>
        )}
      </div>
      <SanitizedMarkdown content={item.body_markdown} />
    </article>
  );
}

function StageActionBar({
  stage,
  onOpenPlan,
  onOpenRemove,
  onOpenTasks,
}: {
  stage: StageSummary;
  onOpenPlan: (stageId: string) => void;
  onOpenRemove: (stage: StageSummary) => void;
  onOpenTasks: () => void;
}) {
  const activeTask = useStageActiveTask(stage.stage_id);
  const isRefreshing = useSidecarStore(
    (s) => Boolean(s.stageRefreshing[stage.stage_id]),
  );
  const isApplying = useSidecarStore(
    (s) => Boolean(s.busy[`apply:${stage.stage_id}`]),
  );
  const isReady = useSidecarStore((s) => s.lifecycle?.state === "READY");
  const applyStage = useSidecarStore((s) => s.applyStage);
  const refreshStage = useSidecarStore((s) => s.refreshStage);

  const isSyncing = stage.state === "SYNCING" || Boolean(activeTask);
  const isError = stage.state === "ERROR" && !isSyncing;

  const progressPct = activeTask
    ? activeTask.bytes_total && activeTask.bytes_total > 0
      ? Math.min(
          100,
          Math.round((activeTask.bytes_done / activeTask.bytes_total) * 100),
        )
      : activeTask.total > 0
        ? Math.min(100, Math.round((activeTask.completed / activeTask.total) * 100))
        : 0
    : 0;

  let primaryLabel = stage.last_synced_version ? "同步更新" : "立即同步";
  if (isApplying) {
    primaryLabel = "提交任务…";
  } else if (activeTask) {
    if (activeTask.status === "QUEUED") {
      primaryLabel = `排队中 #${activeTask.queue_position ?? "?"}`;
    } else if (activeTask.status === "CANCELLING") {
      primaryLabel = "正在取消…";
    } else {
      primaryLabel = `同步中 ${progressPct}%`;
    }
  } else if (isSyncing) {
    primaryLabel = "同步中…";
  } else if (isError) {
    primaryLabel = "重试同步";
  }

  const handlePrimaryClick = () => {
    if (isSyncing) {
      onOpenTasks();
      return;
    }
    void applyStage(stage.stage_id);
  };

  return (
    <div className="relative z-20 flex shrink-0 flex-wrap items-center gap-3 border-t border-white/10 bg-[#0A0D13]/92 px-6 py-3.5">
      {/* Secondary actions (fixed layout — immutable by server stage.json) */}
      <div className="flex flex-wrap items-center gap-2">
        <button
          type="button"
          disabled={!isReady}
          onClick={() => onOpenPlan(stage.stage_id)}
          className="inline-flex items-center gap-1.5 rounded-lg border border-white/12 bg-white/[0.05] px-3 py-2 text-xs font-medium text-zinc-200 transition-colors hover:border-white/20 hover:bg-white/10 disabled:opacity-40"
        >
          <SlidersHorizontal className="h-3.5 w-3.5" />
          <span>演练与可选包</span>
        </button>

        <button
          type="button"
          disabled={!isReady || isRefreshing}
          onClick={() => void refreshStage(stage.stage_id, "force")}
          className="inline-flex items-center gap-1.5 rounded-lg border border-white/12 bg-white/[0.05] px-3 py-2 text-xs font-medium text-zinc-200 transition-colors hover:border-white/20 hover:bg-white/10 disabled:opacity-40"
        >
          <RefreshCw
            className={`h-3.5 w-3.5 ${isRefreshing ? "animate-spin" : ""}`}
          />
          <span>{isRefreshing ? "刷新中…" : "刷新舞台"}</span>
        </button>

        <button
          type="button"
          disabled={!isReady || isSyncing}
          onClick={() => onOpenRemove(stage)}
          className="inline-flex items-center gap-1.5 rounded-lg border border-red-500/25 bg-red-500/[0.07] px-3 py-2 text-xs font-medium text-red-200 transition-colors hover:border-red-500/40 hover:bg-red-500/15 disabled:opacity-40"
        >
          <Trash2 className="h-3.5 w-3.5" />
          <span>移除源</span>
        </button>
      </div>

      {/* Live status hint / error summary */}
      <div className="min-w-0 flex-1 px-2 text-right text-xs">
        {activeTask ? (
          <span className="inline-block max-w-full truncate text-zinc-300">
            {activeTask.status === "QUEUED"
              ? `等待并发槽位 · 队列第 ${activeTask.queue_position ?? "?"} 位`
              : `${activeTask.phase}${activeTask.current_item ? ` · ${activeTask.current_item}` : ""}`}
          </span>
        ) : stage.last_error ? (
          <span
            className="inline-block max-w-full truncate text-red-300"
            title={`[${stage.last_error.code}] ${stage.last_error.message}`}
          >
            [{stage.last_error.code}] {stage.last_error.message}
          </span>
        ) : (
          <span className="text-zinc-500">
            {stage.last_synced_version
              ? `当前实例版本 v${stage.last_synced_version}`
              : "尚未同步游戏整合包"}
          </span>
        )}
      </div>

      {/* Primary sync CTA (no fake Launch button in M2.2) */}
      <button
        type="button"
        disabled={!isReady || isApplying}
        onClick={handlePrimaryClick}
        className="relative inline-flex min-w-[148px] items-center justify-center gap-2 overflow-hidden rounded-lg px-5 py-2.5 text-sm font-semibold tracking-wide transition-opacity hover:opacity-95 disabled:cursor-not-allowed disabled:opacity-45"
        style={{
          backgroundColor: isError ? "#DC2626" : "var(--stage-accent, #4F8EF7)",
          color: isError ? "#FFFFFF" : "var(--stage-accent-fg, #090C10)",
        }}
      >
        {activeTask && activeTask.status === "RUNNING" && (
          <span
            className="pointer-events-none absolute inset-y-0 left-0 bg-black/20 transition-all"
            style={{ width: `${progressPct}%` }}
          />
        )}
        <Download className="relative z-10 h-4 w-4" />
        <span className="relative z-10">{primaryLabel}</span>
      </button>
    </div>
  );
}

export function StageView({
  onOpenAddSource,
  onOpenPlan,
  onOpenRemove,
  onOpenTasks,
}: StageViewProps) {
  const selectedStageId = useSidecarStore((s) => s.selectedStageId);
  const stage = useStageById(selectedStageId);
  const presentationResult = useStagePresentation(selectedStageId);
  const stageError = useStageError(selectedStageId);
  const dismissedKey = useSidecarStore((s) =>
    selectedStageId ? s.dismissedBannerKeys[selectedStageId] : undefined,
  );
  const dismissStageBanner = useSidecarStore((s) => s.dismissStageBanner);
  const refreshStage = useSidecarStore((s) => s.refreshStage);
  const isReady = useSidecarStore((s) => s.lifecycle?.state === "READY");

  const theme = useMemo(
    () =>
      resolveStageTheme(
        presentationResult?.presentation.theme_color ??
          stage?.stage_theme_color ??
          null,
      ),
    [presentationResult?.presentation.theme_color, stage?.stage_theme_color],
  );

  const sortedAnnouncements = useMemo(() => {
    const list = presentationResult?.presentation.announcements ?? [];
    return [...list].sort((a, b) => {
      if (a.pinned === b.pinned) return 0;
      return a.pinned ? -1 : 1;
    });
  }, [presentationResult?.presentation.announcements]);

  // Empty stage when no sources are subscribed
  if (!stage) {
    return (
      <main
        className="relative flex flex-1 flex-col items-center justify-center overflow-hidden bg-[#090C11] px-6 text-center"
        style={theme.cssVariables}
      >
        <div
          className="pointer-events-none absolute inset-0"
          style={{
            backgroundImage: `radial-gradient(ellipse 60% 50% at 50% 42%, rgba(${theme.accentRgb}, 0.16), transparent 70%)`,
          }}
        />
        <div className="relative z-10 max-w-md space-y-5">
          <div className="mx-auto flex h-14 w-14 items-center justify-center rounded-2xl border border-white/12 bg-white/[0.04]">
            <span
              className="h-5 w-5 rounded-md"
              style={{ backgroundColor: theme.accent }}
            />
          </div>
          <div className="space-y-2">
            <h1 className="text-xl font-semibold tracking-tight text-zinc-100">
              尚未添加服务器源
            </h1>
            <p className="text-xs leading-relaxed text-zinc-400">
              订阅由 Ed25519 签名的 Chiffon 更新源后，将在此呈现该服务器的专属舞台、公告与整合包同步控制。
            </p>
          </div>
          <button
            type="button"
            disabled={!isReady}
            onClick={onOpenAddSource}
            className="inline-flex items-center gap-2 rounded-lg px-5 py-2.5 text-sm font-semibold transition-opacity hover:opacity-95 disabled:opacity-45"
            style={{
              backgroundColor: theme.accent,
              color: theme.accentForeground,
            }}
          >
            <Plus className="h-4 w-4" />
            <span>添加首个服务器源</span>
          </button>
        </div>
      </main>
    );
  }

  const title =
    presentationResult?.title?.trim() ||
    presentationResult?.display_name?.trim() ||
    stage.display_name;
  const subtitle =
    presentationResult?.subtitle?.trim() ||
    presentationResult?.quick_play_address?.trim() ||
    stage.pack_id;

  const isStaleOffline = presentationResult?.status === "STALE_OFFLINE";
  const banner = stageError
    ? {
        key: `err:${stageError.code}:${stageError.message}`,
        kind: "error" as const,
        code: stageError.code,
        message: stageError.message,
      }
    : isStaleOffline
      ? {
          key: `stale:${presentationResult.fetched_at ?? ""}:${presentationResult.refresh_error?.code ?? ""}`,
          kind: "stale" as const,
          code: presentationResult.refresh_error?.code ?? "STALE_OFFLINE",
          message:
            presentationResult.refresh_error?.message ??
            "无法连接远端，当前显示已校验的本地舞台缓存。",
        }
      : null;

  const showBanner = Boolean(banner && dismissedKey !== banner.key);

  return (
    <main
      className="relative flex flex-1 flex-col overflow-hidden bg-[#090C11]"
      style={theme.cssVariables}
    >
      {/* Slot 1: Verified background slideshow + static dark scrims */}
      <StageBackground
        stageId={stage.stage_id}
        backgrounds={presentationResult?.presentation.backgrounds ?? []}
        intervalMs={
          presentationResult?.presentation.background_interval_ms ?? 8000
        }
        accentRgb={theme.accentRgb}
      />

      {/* Top dismissible STALE_OFFLINE / stageError banner */}
      {showBanner && banner && (
        <div
          className={`relative z-20 mx-6 mt-4 flex items-center gap-2.5 rounded-lg border px-3.5 py-2 text-xs ${
            banner.kind === "error"
              ? "border-red-500/40 bg-red-950/80 text-red-100"
              : "border-amber-500/35 bg-amber-950/75 text-amber-100"
          }`}
        >
          {banner.kind === "error" ? (
            <AlertTriangle className="h-4 w-4 shrink-0 text-red-300" />
          ) : (
            <WifiOff className="h-4 w-4 shrink-0 text-amber-300" />
          )}
          <div className="min-w-0 flex-1">
            <span className="font-semibold">
              {banner.kind === "error" ? "舞台更新受阻" : "离线缓存展示"}
            </span>
            <span className="mx-1.5 opacity-50">·</span>
            <span className="font-mono text-[11px] opacity-85">
              [{banner.code}]
            </span>{" "}
            <span className="opacity-90">{banner.message}</span>
            {banner.kind === "error" && presentationResult && (
              <span className="ml-1.5 opacity-75">
                （已保留上一次校验通过的舞台缓存）
              </span>
            )}
          </div>
          <button
            type="button"
            onClick={() => void refreshStage(stage.stage_id, "force")}
            className="shrink-0 rounded border border-white/15 bg-white/10 px-2 py-0.5 text-[11px] hover:bg-white/15"
          >
            重试
          </button>
          <button
            type="button"
            onClick={() => dismissStageBanner(stage.stage_id, banner.key)}
            aria-label="关闭提示"
            className="shrink-0 rounded p-0.5 opacity-75 hover:bg-white/10 hover:opacity-100"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}

      {/* Main 5-slot canvas (Slots 2, 3, 4) */}
      <div className="relative z-10 flex min-h-0 flex-1 flex-col justify-between gap-5 px-7 pt-7 pb-5">
        {/* Slot 2: Logo + Title + Subtitle + Version badges */}
        <section className="flex flex-wrap items-start gap-4">
          <StageLogo
            localPath={presentationResult?.presentation.logo?.local_path}
            name={title}
            themeColor={theme.accent}
            size="lg"
          />
          <div className="min-w-0 flex-1 space-y-1.5">
            <div className="flex flex-wrap items-baseline gap-2.5">
              <h1 className="text-2xl font-bold tracking-tight text-white drop-shadow-sm">
                {title}
              </h1>
              {presentationResult?.revision != null && (
                <span className="rounded border border-white/12 bg-black/40 px-1.5 py-0.5 font-mono text-[10px] text-zinc-400">
                  rev.{presentationResult.revision}
                </span>
              )}
            </div>
            <p className="truncate text-xs text-zinc-300/85">{subtitle}</p>
            <div className="flex flex-wrap items-center gap-1.5 pt-1 text-[11px]">
              {stage.mc_version && (
                <span className="rounded-md border border-white/12 bg-black/45 px-2 py-0.5 text-zinc-200">
                  MC {stage.mc_version}
                </span>
              )}
              {stage.loader && (
                <span className="rounded-md border border-white/12 bg-black/45 px-2 py-0.5 text-zinc-200">
                  {stage.loader}
                  {stage.loader_version ? ` ${stage.loader_version}` : ""}
                </span>
              )}
              <span
                className="rounded-md border px-2 py-0.5 font-medium"
                style={{
                  borderColor: `rgba(${theme.accentRgb}, 0.4)`,
                  backgroundColor: `rgba(${theme.accentRgb}, 0.14)`,
                  color: theme.accent,
                }}
              >
                {stage.last_synced_version
                  ? `已同步 v${stage.last_synced_version}`
                  : "未同步"}
              </span>
              {stage.last_known_version &&
                stage.last_known_version !== stage.last_synced_version && (
                  <span className="rounded-md border border-sky-400/35 bg-sky-500/15 px-2 py-0.5 text-sky-200">
                    远端 v{stage.last_known_version}
                  </span>
                )}
            </div>
          </div>
        </section>

        {/* Middle/Lower content row: Slot 3 (Announcements) + Slot 4 (External Links) */}
        <section className="flex min-h-0 flex-1 flex-col justify-end gap-3.5">
          {/* Slot 3: Internally scrollable Announcements card */}
          <div className="flex max-h-[340px] w-full max-w-2xl flex-col overflow-hidden rounded-xl border border-white/10 bg-[#0C1018]/82 shadow-xl">
            <div className="flex shrink-0 items-center justify-between border-b border-white/[0.08] px-4 py-2.5">
              <div className="flex items-center gap-2">
                <span
                  className="h-3 w-1 rounded-full"
                  style={{ backgroundColor: theme.accent }}
                />
                <h2 className="text-xs font-semibold tracking-wider text-zinc-200">
                  服务器公告
                </h2>
              </div>
              {presentationResult?.announcements_source ===
                "RELEASE_CHANGELOG" && (
                <span className="rounded-full border border-white/12 bg-white/[0.06] px-2.5 py-0.5 text-[10px] font-medium text-zinc-300">
                  来自版本更新日志
                </span>
              )}
            </div>

            <div className="flex-1 space-y-2.5 overflow-y-auto p-3.5 select-text">
              {sortedAnnouncements.length === 0 ? (
                <p className="py-6 text-center text-xs text-zinc-500">
                  暂无服务器公告
                </p>
              ) : (
                sortedAnnouncements.map((item) => (
                  <AnnouncementEntry key={item.id} item={item} />
                ))
              )}
            </div>
          </div>

          {/* Slot 4: External link pills */}
          {presentationResult &&
            presentationResult.presentation.links.length > 0 && (
              <div className="flex flex-wrap items-center gap-2">
                {presentationResult.presentation.links.map((link, idx) => (
                  <LinkPill key={`${link.url}-${idx}`} link={link} />
                ))}
              </div>
            )}
        </section>
      </div>

      {/* Slot 5: Fixed immutable bottom action bar */}
      <StageActionBar
        stage={stage}
        onOpenPlan={onOpenPlan}
        onOpenRemove={onOpenRemove}
        onOpenTasks={onOpenTasks}
      />
    </main>
  );
}
