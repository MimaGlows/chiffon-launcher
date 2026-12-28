import { RefreshCw } from "lucide-react";
import { useEffect, useState } from "react";
import {
  useSidecarStore,
  useStageServerStatus,
  useStageServerStatusChecking,
  useStageServerStatusCooldown,
} from "../store/sidecarStore";
import { formatOfflineReasonZh } from "../utils/errorMessages";
import { formatDateTimeLabel } from "../utils/format";

interface ServerStatusBadgeProps {
  stageId: string;
  serverAddress: string | null | undefined;
}

export function ServerStatusBadge({
  stageId,
  serverAddress,
}: ServerStatusBadgeProps) {
  const status = useStageServerStatus(stageId);
  const isChecking = useStageServerStatusChecking(stageId);
  const cooldownUntil = useStageServerStatusCooldown(stageId);
  const isReady = useSidecarStore((s) => s.lifecycle?.state === "READY");
  const queryServerStatus = useSidecarStore((s) => s.queryServerStatus);

  const [nowMs, setNowMs] = useState(() => Date.now());

  useEffect(() => {
    if (cooldownUntil <= Date.now()) {
      return;
    }
    setNowMs(Date.now());
    const timer = window.setInterval(() => {
      const current = Date.now();
      setNowMs(current);
      if (current >= cooldownUntil) {
        window.clearInterval(timer);
      }
    }, 250);
    return () => window.clearInterval(timer);
  }, [cooldownUntil]);

  // Hide completely when server_address is unset or sidecar explicitly reports NOT_CONFIGURED
  if (!serverAddress || !serverAddress.trim()) {
    return null;
  }
  if (status?.status === "NOT_CONFIGURED") {
    return null;
  }

  const remainingMs = Math.max(0, cooldownUntil - nowMs);
  const remainingSec = Math.ceil(remainingMs / 1000);
  const refreshDisabled = !isReady || isChecking || remainingMs > 0;

  let dotClass = "bg-zinc-400 animate-pulse";
  let badgeStyle = "border-white/12 bg-black/45 text-zinc-200";
  let label = "查询中…";
  let tooltipLines: string[] = [`地址: ${serverAddress}`];

  if (status?.status === "ONLINE") {
    dotClass = "bg-emerald-400";
    badgeStyle = "border-emerald-400/35 bg-emerald-950/55 text-emerald-200";
    const playersText =
      status.online_players != null && status.max_players != null
        ? `${status.online_players}/${status.max_players} 在线`
        : "在线";
    label =
      status.latency_ms != null
        ? `${playersText} · ${status.latency_ms}ms`
        : playersText;

    tooltipLines = [];
    if (status.motd_plain) {
      tooltipLines.push(status.motd_plain);
    }
    if (status.version_name) {
      tooltipLines.push(`版本: ${status.version_name}`);
    }
    tooltipLines.push(
      `地址: ${status.address ?? serverAddress}${status.srv_resolved ? " (SRV)" : ""}`,
    );
    if (status.checked_at) {
      tooltipLines.push(`更新于: ${formatDateTimeLabel(status.checked_at)}`);
    }
  } else if (status?.status === "OFFLINE") {
    dotClass = "bg-rose-400";
    badgeStyle = "border-rose-400/35 bg-rose-950/55 text-rose-200";
    label = "服务器离线";

    tooltipLines = [
      `原因: ${formatOfflineReasonZh(status.reason)}`,
      `地址: ${status.address ?? serverAddress}`,
    ];
    if (status.checked_at) {
      tooltipLines.push(`检测于: ${formatDateTimeLabel(status.checked_at)}`);
    }
  } else if (!isChecking) {
    dotClass = "bg-zinc-500";
    label = "待查询";
  }

  const refreshTitle = isChecking
    ? "正在刷新服务器状态…"
    : remainingMs > 0
      ? `刷新冷却中（剩余 ${remainingSec} 秒）`
      : "手动刷新服务器状态";

  return (
    <span
      className={`inline-flex items-center gap-1.5 rounded-md border px-2 py-0.5 text-[11px] font-medium ${badgeStyle}`}
      title={tooltipLines.join("\n")}
    >
      <span className={`h-1.5 w-1.5 shrink-0 rounded-full ${dotClass}`} />
      <span>{label}</span>
      <button
        type="button"
        disabled={refreshDisabled}
        title={refreshTitle}
        aria-label={refreshTitle}
        onClick={() => void queryServerStatus(stageId, { force: true })}
        className="ml-0.5 inline-flex items-center justify-center rounded p-0.5 opacity-80 transition-opacity hover:bg-white/10 hover:opacity-100 disabled:cursor-not-allowed disabled:opacity-40"
      >
        <RefreshCw
          className={`h-3 w-3 ${isChecking ? "animate-spin" : ""}`}
        />
      </button>
    </span>
  );
}
