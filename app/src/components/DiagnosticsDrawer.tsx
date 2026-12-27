import { Activity, RefreshCw, RotateCcw, Terminal, Trash2, X } from "lucide-react";
import { AnimatePresence, motion, useReducedMotion } from "motion/react";
import { useEffect, useState } from "react";
import { useSidecarStore } from "../store/sidecarStore";
import type { LifecycleState } from "../types/ipc";

interface DiagnosticsDrawerProps {
  open: boolean;
  onClose: () => void;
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

export function DiagnosticsDrawer({ open, onClose }: DiagnosticsDrawerProps) {
  const lifecycle = useSidecarStore((s) => s.lifecycle);
  const stderrLogs = useSidecarStore((s) => s.stderrLogs);
  const eventLogs = useSidecarStore((s) => s.eventLogs);
  const busy = useSidecarStore((s) => s.busy);
  const ping = useSidecarStore((s) => s.ping);
  const refreshState = useSidecarStore((s) => s.refreshState);
  const restartSidecar = useSidecarStore((s) => s.restartSidecar);
  const fetchStderrLogs = useSidecarStore((s) => s.fetchStderrLogs);
  const clearLogs = useSidecarStore((s) => s.clearLogs);

  const [tab, setTab] = useState<"stderr" | "events">("stderr");
  const prefersReducedMotion = useReducedMotion();

  useEffect(() => {
    if (!open) return;
    void fetchStderrLogs();
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [open, onClose, fetchStderrLogs]);

  const isReady = lifecycle?.state === "READY";

  return (
    <AnimatePresence>
      {open && (
        <div className="fixed inset-0 top-10 z-40 flex justify-end">
          <motion.div
            initial={{ opacity: 0 }}
            animate={{ opacity: 1 }}
            exit={{ opacity: 0 }}
            transition={{ duration: prefersReducedMotion ? 0 : 0.18 }}
            onClick={onClose}
            className="absolute inset-0 bg-black/50"
          />

          <motion.aside
            initial={prefersReducedMotion ? { opacity: 0 } : { x: 480, opacity: 0.9 }}
            animate={{ x: 0, opacity: 1 }}
            exit={prefersReducedMotion ? { opacity: 0 } : { x: 480, opacity: 0.9 }}
            transition={{
              duration: prefersReducedMotion ? 0 : 0.22,
              ease: "easeOut",
            }}
            className="relative z-10 flex h-full w-full max-w-[500px] flex-col border-l border-white/10 bg-[#10141D] shadow-2xl"
          >
            <div className="flex items-center justify-between border-b border-white/[0.08] px-4 py-3">
              <div className="flex items-center gap-2">
                <Terminal className="h-4 w-4 text-zinc-300" />
                <h2 className="text-xs font-semibold text-zinc-100">
                  侧车诊断与日志
                </h2>
                <span
                  className={`rounded border px-1.5 py-0.5 text-[10px] font-semibold ${lifecycleBadgeClass(lifecycle?.state)}`}
                >
                  {lifecycle?.state ?? "INIT"}
                </span>
              </div>
              <button
                type="button"
                onClick={onClose}
                aria-label="关闭诊断抽屉"
                className="rounded-md p-1 text-zinc-400 hover:bg-white/10 hover:text-zinc-100"
              >
                <X className="h-4 w-4" />
              </button>
            </div>

            {/* Sidecar metadata + actions */}
            <div className="space-y-2.5 border-b border-white/[0.08] bg-[#0A0D13] px-4 py-3 text-xs">
              <div className="flex flex-wrap items-center gap-x-4 gap-y-1 text-[11px] text-zinc-400">
                <span>
                  PID:{" "}
                  <code className="text-zinc-200">{lifecycle?.pid ?? "--"}</code>
                </span>
                <span>
                  重启次数:{" "}
                  <code className="text-zinc-200">
                    {lifecycle?.restart_count ?? 0}/
                    {lifecycle?.max_restarts ?? 3}
                  </code>
                </span>
                <span>
                  模式:{" "}
                  <code className="text-zinc-200">
                    {lifecycle?.data_dir_mode ?? "--"}
                  </code>
                </span>
              </div>
              <div className="truncate text-[11px] text-zinc-400 select-text">
                data_dir:{" "}
                <code className="text-zinc-200">
                  {lifecycle?.data_dir ?? "--"}
                </code>
              </div>

              {lifecycle?.last_error && (
                <div className="rounded border border-red-500/35 bg-red-950/50 px-2.5 py-1.5 text-[11px] text-red-200 select-text">
                  {lifecycle.last_error}
                </div>
              )}

              <div className="flex flex-wrap items-center gap-2 pt-1">
                <button
                  type="button"
                  disabled={!isReady || Boolean(busy.ping)}
                  onClick={() => void ping()}
                  className="inline-flex items-center gap-1 rounded-md border border-white/12 bg-white/[0.05] px-2.5 py-1 text-[11px] text-zinc-200 hover:bg-white/10 disabled:opacity-40"
                >
                  <Activity className="h-3 w-3" />
                  <span>Ping</span>
                </button>
                <button
                  type="button"
                  disabled={!isReady || Boolean(busy.refreshState)}
                  onClick={() => void refreshState()}
                  className="inline-flex items-center gap-1 rounded-md border border-white/12 bg-white/[0.05] px-2.5 py-1 text-[11px] text-zinc-200 hover:bg-white/10 disabled:opacity-40"
                >
                  <RefreshCw className="h-3 w-3" />
                  <span>刷新状态</span>
                </button>
                <button
                  type="button"
                  disabled={Boolean(busy.restart)}
                  onClick={() => void restartSidecar()}
                  className="inline-flex items-center gap-1 rounded-md border border-amber-500/35 bg-amber-500/10 px-2.5 py-1 text-[11px] text-amber-200 hover:bg-amber-500/20 disabled:opacity-40"
                >
                  <RotateCcw className="h-3 w-3" />
                  <span>{busy.restart ? "重启中…" : "重启侧车"}</span>
                </button>
              </div>
            </div>

            {/* Tabs */}
            <div className="flex items-center justify-between border-b border-white/[0.08] px-4 py-2 text-xs">
              <div className="flex items-center gap-1">
                <button
                  type="button"
                  onClick={() => {
                    setTab("stderr");
                    void fetchStderrLogs();
                  }}
                  className={`rounded-md px-2.5 py-1 text-[11px] font-medium transition-colors ${
                    tab === "stderr"
                      ? "bg-white/12 text-white"
                      : "text-zinc-400 hover:text-zinc-200"
                  }`}
                >
                  Stderr 最近 200 行 ({stderrLogs.length})
                </button>
                <button
                  type="button"
                  onClick={() => setTab("events")}
                  className={`rounded-md px-2.5 py-1 text-[11px] font-medium transition-colors ${
                    tab === "events"
                      ? "bg-white/12 text-white"
                      : "text-zinc-400 hover:text-zinc-200"
                  }`}
                >
                  事件日志 ({eventLogs.length})
                </button>
              </div>

              {tab === "stderr" ? (
                <button
                  type="button"
                  onClick={() => void fetchStderrLogs()}
                  className="text-[11px] text-zinc-400 hover:text-zinc-200"
                >
                  刷新
                </button>
              ) : (
                <button
                  type="button"
                  onClick={clearLogs}
                  className="inline-flex items-center gap-1 text-[11px] text-zinc-400 hover:text-zinc-200"
                >
                  <Trash2 className="h-3 w-3" />
                  <span>清空</span>
                </button>
              )}
            </div>

            {/* Log viewport */}
            <div className="flex-1 overflow-y-auto bg-black/60 p-3 font-mono text-[11px] select-text">
              {tab === "stderr" ? (
                <pre className="whitespace-pre-wrap break-words leading-relaxed text-zinc-300">
                  {stderrLogs.length > 0
                    ? stderrLogs.join("\n")
                    : "(暂无 stderr 输出)"}
                </pre>
              ) : eventLogs.length === 0 ? (
                <div className="text-zinc-600">(等待事件…)</div>
              ) : (
                <div className="space-y-1">
                  {eventLogs.map((entry) => (
                    <div key={entry.id} className="leading-snug">
                      <span className="text-zinc-600">{entry.time} </span>
                      <span
                        className={
                          entry.level === "error"
                            ? "text-red-400"
                            : entry.level === "event"
                              ? "text-sky-400"
                              : "text-emerald-400"
                        }
                      >
                        [{entry.level}]
                      </span>{" "}
                      <span className="text-zinc-200">{entry.summary}</span>
                      {entry.detail && (
                        <span className="block pl-4 text-zinc-500 break-all">
                          {entry.detail}
                        </span>
                      )}
                    </div>
                  ))}
                </div>
              )}
            </div>
          </motion.aside>
        </div>
      )}
    </AnimatePresence>
  );
}
