import {
  AlertTriangle,
  Info,
  RefreshCw,
  ShieldAlert,
  Terminal,
  X,
} from "lucide-react";
import type { RpcError } from "../types/ipc";
import { resolveErrorMessage, type ErrorSeverity } from "../utils/errorMessages";

export interface ErrorNoticeAction {
  label: string;
  onClick: () => void;
  disabled?: boolean;
}

interface ErrorNoticeProps {
  error: RpcError;
  variant?: "banner" | "inline" | "card";
  cachePreservedHint?: boolean;
  onRetry?: () => void;
  retryLabel?: string;
  retryDisabled?: boolean;
  onOpenDiagnostics?: () => void;
  onDismiss?: () => void;
  extraAction?: ErrorNoticeAction;
  className?: string;
}

function severityStyles(severity: ErrorSeverity): {
  container: string;
  iconColor: string;
  badge: string;
} {
  switch (severity) {
    case "security":
      return {
        container: "border-red-500/45 bg-red-950/80 text-red-100",
        iconColor: "text-red-300",
        badge: "bg-red-500/20 text-red-200 border-red-400/35",
      };
    case "warning":
      return {
        container: "border-amber-500/40 bg-amber-950/75 text-amber-100",
        iconColor: "text-amber-300",
        badge: "bg-amber-500/20 text-amber-200 border-amber-400/35",
      };
    case "info":
      return {
        container: "border-sky-500/35 bg-sky-950/70 text-sky-100",
        iconColor: "text-sky-300",
        badge: "bg-sky-500/20 text-sky-200 border-sky-400/35",
      };
    default:
      return {
        container: "border-red-500/40 bg-red-950/75 text-red-100",
        iconColor: "text-red-300",
        badge: "bg-red-500/20 text-red-200 border-red-400/35",
      };
  }
}

export function ErrorNotice({
  error,
  variant = "banner",
  cachePreservedHint = false,
  onRetry,
  retryLabel = "重试",
  retryDisabled = false,
  onOpenDiagnostics,
  onDismiss,
  extraAction,
  className = "",
}: ErrorNoticeProps) {
  const info = resolveErrorMessage(error);
  const styles = severityStyles(info.severity);
  const showRetry = info.retryable && Boolean(onRetry);
  const showDiagnostics = info.isSecurity && Boolean(onOpenDiagnostics);

  const Icon =
    info.severity === "security"
      ? ShieldAlert
      : info.severity === "info"
        ? Info
        : AlertTriangle;

  if (variant === "card") {
    return (
      <div
        role="alert"
        className={`rounded-xl border p-5 shadow-xl ${styles.container} ${className}`}
      >
        <div className="flex items-start gap-3">
          <Icon className={`mt-0.5 h-5 w-5 shrink-0 ${styles.iconColor}`} />
          <div className="min-w-0 flex-1 space-y-1.5">
            <div className="flex flex-wrap items-center gap-2">
              <h3 className="text-sm font-semibold">{info.title}</h3>
              <span
                className={`rounded border px-1.5 py-0.5 font-mono text-[10px] ${styles.badge}`}
              >
                {info.code}
              </span>
            </div>
            <p className="text-xs leading-relaxed opacity-90">{info.guidance}</p>
            {info.rawMessage && (
              <p className="break-words font-mono text-[11px] opacity-70 select-text">
                {info.rawMessage}
              </p>
            )}
            {cachePreservedHint && (
              <p className="text-[11px] font-medium opacity-95">
                已保留上一次校验通过的可信舞台缓存，不会应用未通过验证的内容。
              </p>
            )}
            {(showRetry || showDiagnostics || extraAction) && (
              <div className="flex flex-wrap items-center gap-2 pt-2">
                {showRetry && onRetry && (
                  <button
                    type="button"
                    disabled={retryDisabled}
                    onClick={onRetry}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-white/20 bg-white/15 px-3 py-1.5 text-xs font-semibold hover:bg-white/20 disabled:opacity-45"
                  >
                    <RefreshCw className="h-3.5 w-3.5" />
                    <span>{retryLabel}</span>
                  </button>
                )}
                {extraAction && (
                  <button
                    type="button"
                    disabled={extraAction.disabled}
                    onClick={extraAction.onClick}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-white/20 bg-white/15 px-3 py-1.5 text-xs font-semibold hover:bg-white/20 disabled:opacity-45"
                  >
                    <span>{extraAction.label}</span>
                  </button>
                )}
                {showDiagnostics && onOpenDiagnostics && (
                  <button
                    type="button"
                    onClick={onOpenDiagnostics}
                    className="inline-flex items-center gap-1.5 rounded-lg border border-white/15 bg-black/25 px-3 py-1.5 text-xs font-medium hover:bg-black/40"
                  >
                    <Terminal className="h-3.5 w-3.5" />
                    <span>查看诊断日志</span>
                  </button>
                )}
              </div>
            )}
          </div>
        </div>
      </div>
    );
  }

  return (
    <div
      role="alert"
      className={`flex flex-wrap items-start gap-2.5 rounded-lg border px-3.5 py-2.5 text-xs ${styles.container} ${className}`}
    >
      <Icon className={`mt-0.5 h-4 w-4 shrink-0 ${styles.iconColor}`} />
      <div className="min-w-0 flex-1 space-y-0.5">
        <div className="flex flex-wrap items-center gap-1.5">
          <span className="font-semibold">{info.title}</span>
          <span
            className={`rounded border px-1.5 py-0.5 font-mono text-[10px] leading-none ${styles.badge}`}
          >
            {info.code}
          </span>
        </div>
        <p className="text-[11px] leading-relaxed opacity-90">
          {info.guidance}
          {cachePreservedHint && (
            <span className="ml-1 font-medium">
              （已保留上一次校验通过的可信舞台缓存）
            </span>
          )}
        </p>
        {variant === "inline" && info.rawMessage && (
          <p className="break-words font-mono text-[10px] opacity-70 select-text">
            {info.rawMessage}
          </p>
        )}
      </div>

      <div className="flex shrink-0 items-center gap-1.5">
        {extraAction && (
          <button
            type="button"
            disabled={extraAction.disabled}
            onClick={extraAction.onClick}
            className="rounded border border-white/20 bg-white/15 px-2.5 py-1 text-[11px] font-medium hover:bg-white/20 disabled:opacity-45"
          >
            {extraAction.label}
          </button>
        )}
        {showRetry && onRetry && (
          <button
            type="button"
            disabled={retryDisabled}
            onClick={onRetry}
            className="inline-flex items-center gap-1 rounded border border-white/20 bg-white/15 px-2.5 py-1 text-[11px] font-medium hover:bg-white/20 disabled:opacity-45"
          >
            <RefreshCw className="h-3 w-3" />
            <span>{retryLabel}</span>
          </button>
        )}
        {showDiagnostics && onOpenDiagnostics && (
          <button
            type="button"
            onClick={onOpenDiagnostics}
            className="inline-flex items-center gap-1 rounded border border-white/15 bg-black/25 px-2.5 py-1 text-[11px] font-medium hover:bg-black/40"
          >
            <Terminal className="h-3 w-3" />
            <span>查看诊断日志</span>
          </button>
        )}
        {onDismiss && (
          <button
            type="button"
            onClick={onDismiss}
            aria-label="关闭提示"
            className="rounded p-1 opacity-75 hover:bg-white/10 hover:opacity-100"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        )}
      </div>
    </div>
  );
}
