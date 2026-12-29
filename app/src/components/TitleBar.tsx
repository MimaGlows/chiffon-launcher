import { getCurrentWindow } from "@tauri-apps/api/window";
import {
  Copy,
  Info,
  Layers,
  Minus,
  Square,
  Terminal,
  User,
  X,
} from "lucide-react";
import { useEffect, useState } from "react";
import { useSidecarStore } from "../store/sidecarStore";

interface TitleBarProps {
  tasksOpen: boolean;
  diagnosticsOpen: boolean;
  authOpen: boolean;
  onToggleTasks: () => void;
  onToggleDiagnostics: () => void;
  onOpenAuth: () => void;
  onOpenAbout: () => void;
}

export function TitleBar({
  tasksOpen,
  diagnosticsOpen,
  authOpen,
  onToggleTasks,
  onToggleDiagnostics,
  onOpenAuth,
  onOpenAbout,
}: TitleBarProps) {
  const os = useSidecarStore((s) => s.platform?.os ?? "other");
  const lifecycleState = useSidecarStore((s) => s.lifecycle?.state);
  const activeTaskCount = useSidecarStore((s) => s.activeTasks.length);
  const authStatus = useSidecarStore((s) => s.authStatus);
  const [isMaximized, setIsMaximized] = useState(false);

  const isWindows = os === "windows";
  const isMacos = os === "macos";

  useEffect(() => {
    if (!isWindows) return;
    const appWindow = getCurrentWindow();
    let unlisten: (() => void) | undefined;
    let active = true;

    const syncMaximized = async () => {
      try {
        const maximized = await appWindow.isMaximized();
        if (active) setIsMaximized(maximized);
      } catch {
        // Ignore outside Tauri runtime
      }
    };

    void syncMaximized();
    void appWindow
      .onResized(() => {
        void syncMaximized();
      })
      .then((fn) => {
        if (active) {
          unlisten = fn;
        } else {
          fn();
        }
      })
      .catch(() => {
        // Ignore outside Tauri runtime
      });

    return () => {
      active = false;
      unlisten?.();
    };
  }, [isWindows]);

  const handleMinimize = () => {
    void getCurrentWindow().minimize();
  };

  const handleToggleMaximize = async () => {
    const appWindow = getCurrentWindow();
    await appWindow.toggleMaximize();
    try {
      setIsMaximized(await appWindow.isMaximized());
    } catch {
      // Resized listener will reconcile
    }
  };

  const handleClose = () => {
    // Must call close() — NEVER destroy() — so CloseRequested intercepts active sync tasks.
    void getCurrentWindow().close();
  };

  const sidecarDotClass =
    lifecycleState === "READY"
      ? "bg-emerald-400"
      : lifecycleState === "CRASHED"
        ? "bg-red-400"
        : "bg-amber-400 animate-pulse";

  return (
    <header className="relative z-30 flex h-10 shrink-0 items-center border-b border-white/[0.08] bg-[#0B0E14]/95 text-zinc-200">
      {/* macOS native traffic-light safe zone (~80px) */}
      {isMacos && <div className="w-20 shrink-0" aria-hidden="true" />}

      {/* Brand label (kept separate from drag region and interactive buttons) */}
      <div
        className={`flex items-center gap-2.5 shrink-0 ${isMacos ? "pl-1 pr-3" : "pl-3.5 pr-3"}`}
      >
        <span
          className="h-2 w-2 rounded-sm"
          style={{ backgroundColor: "var(--stage-accent, #4F8EF7)" }}
        />
        <span className="text-xs font-semibold tracking-[0.14em] uppercase text-zinc-200">
          CHIFFON
        </span>
        <span className="text-[10px] font-medium tracking-wider text-zinc-500">
          LAUNCHER
        </span>
      </div>

      {/* Dedicated empty drag region — NEVER wraps buttons, inputs, or traffic lights */}
      <div
        className="h-full flex-1"
        data-tauri-drag-region
        aria-hidden="true"
      />

      {/* Right utility actions */}
      <div className="flex h-full items-center gap-1 pr-1.5">
        <button
          type="button"
          onClick={onOpenAuth}
          title={
            authStatus?.active_account
              ? `已登录：${authStatus.active_account.username}`
              : "登录微软正版账号"
          }
          className={`relative flex h-7 max-w-[140px] items-center gap-1.5 rounded-md px-2.5 text-xs font-medium transition-colors ${
            authOpen
              ? "bg-white/12 text-white"
              : authStatus?.logged_in
                ? "text-zinc-200 hover:bg-white/[0.07] hover:text-white"
                : "text-zinc-400 hover:bg-white/[0.07] hover:text-zinc-100"
          }`}
        >
          <User className="h-3.5 w-3.5 shrink-0" />
          <span className="truncate">
            {authStatus?.active_account?.username ?? "登录"}
          </span>
          {authStatus?.logged_in && (
            <span
              className="h-1.5 w-1.5 shrink-0 rounded-full bg-emerald-400"
              aria-hidden="true"
            />
          )}
        </button>

        <button
          type="button"
          onClick={onToggleTasks}
          title="全局任务队列"
          className={`relative flex h-7 items-center gap-1.5 rounded-md px-2.5 text-xs font-medium transition-colors ${
            tasksOpen
              ? "bg-white/12 text-white"
              : "text-zinc-400 hover:bg-white/[0.07] hover:text-zinc-100"
          }`}
        >
          <Layers className="h-3.5 w-3.5" />
          <span>任务</span>
          {activeTaskCount > 0 && (
            <span
              className="flex h-4 min-w-4 items-center justify-center rounded-full px-1 text-[10px] font-semibold"
              style={{
                backgroundColor: "var(--stage-accent, #4F8EF7)",
                color: "var(--stage-accent-fg, #090C10)",
              }}
            >
              {activeTaskCount}
            </span>
          )}
        </button>

        <button
          type="button"
          onClick={onToggleDiagnostics}
          title="诊断与日志"
          className={`relative flex h-7 items-center gap-1.5 rounded-md px-2 text-xs font-medium transition-colors ${
            diagnosticsOpen
              ? "bg-white/12 text-white"
              : "text-zinc-400 hover:bg-white/[0.07] hover:text-zinc-100"
          }`}
        >
          <Terminal className="h-3.5 w-3.5" />
          <span
            className={`h-1.5 w-1.5 rounded-full ${sidecarDotClass}`}
            aria-label={`侧车状态 ${lifecycleState ?? "INIT"}`}
          />
        </button>

        <button
          type="button"
          onClick={onOpenAbout}
          title="关于与开源许可"
          className="flex h-7 items-center gap-1.5 rounded-md px-2 text-xs font-medium text-zinc-400 transition-colors hover:bg-white/[0.07] hover:text-zinc-100"
        >
          <Info className="h-3.5 w-3.5" />
        </button>
      </div>

      {/* Windows custom window controls */}
      {isWindows && (
        <div className="flex h-full items-center border-l border-white/[0.07]">
          <button
            type="button"
            onClick={handleMinimize}
            title="最小化"
            aria-label="最小化"
            className="flex h-full w-11 items-center justify-center text-zinc-400 transition-colors hover:bg-white/[0.08] hover:text-zinc-100"
          >
            <Minus className="h-3.5 w-3.5" />
          </button>
          <button
            type="button"
            onClick={() => void handleToggleMaximize()}
            title={isMaximized ? "还原" : "最大化"}
            aria-label={isMaximized ? "还原" : "最大化"}
            className="flex h-full w-11 items-center justify-center text-zinc-400 transition-colors hover:bg-white/[0.08] hover:text-zinc-100"
          >
            {isMaximized ? (
              <Copy className="h-3 w-3 rotate-180" />
            ) : (
              <Square className="h-3 w-3" />
            )}
          </button>
          <button
            type="button"
            onClick={handleClose}
            title="关闭"
            aria-label="关闭"
            className="flex h-full w-11 items-center justify-center text-zinc-400 transition-colors hover:bg-red-600 hover:text-white"
          >
            <X className="h-3.5 w-3.5" />
          </button>
        </div>
      )}
    </header>
  );
}
