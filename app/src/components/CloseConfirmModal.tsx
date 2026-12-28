import { AlertTriangle } from "lucide-react";
import { useSidecarStore } from "../store/sidecarStore";

export function CloseConfirmModal() {
  const closePrompt = useSidecarStore((s) => s.closePrompt);
  const isClosing = useSidecarStore((s) => Boolean(s.pendingActions.close));
  const dismissClosePrompt = useSidecarStore((s) => s.dismissClosePrompt);
  const confirmClose = useSidecarStore((s) => s.confirmClose);

  if (!closePrompt) return null;

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 p-4">
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="close-confirm-title"
        className="w-full max-w-md overflow-hidden rounded-xl border border-amber-500/35 bg-[#10141D] shadow-2xl"
      >
        <div className="flex items-center gap-2.5 border-b border-white/[0.08] px-5 py-3.5">
          <AlertTriangle className="h-4 w-4 text-amber-400" />
          <h2
            id="close-confirm-title"
            className="text-sm font-semibold text-zinc-100"
          >
            仍有同步任务正在进行
          </h2>
        </div>

        <div className="space-y-2 p-5 text-xs leading-relaxed text-zinc-300">
          <p>
            当前仍有{" "}
            <strong className="text-amber-300">
              {closePrompt.activeTaskCount}
            </strong>{" "}
            个在途同步任务。
          </p>
          <p className="text-zinc-400">
            确认关闭将通知 Java 侧车取消排队与下载中的任务（正在原子提交的事务会等待安全完成），随后退出窗口。
          </p>
        </div>

        <div className="flex items-center justify-end gap-2 border-t border-white/[0.08] bg-[#0B0E14] px-5 py-3">
          <button
            type="button"
            disabled={isClosing}
            onClick={dismissClosePrompt}
            className="rounded-lg border border-white/15 bg-white/[0.06] px-4 py-1.5 text-xs font-medium text-zinc-100 hover:bg-white/12 disabled:opacity-45"
          >
            继续同步
          </button>
          <button
            type="button"
            disabled={isClosing}
            onClick={() => void confirmClose()}
            className="rounded-lg bg-red-600 px-4 py-1.5 text-xs font-semibold text-white hover:bg-red-500 disabled:opacity-45"
          >
            {isClosing ? "正在优雅关闭…" : "确认关闭"}
          </button>
        </div>
      </div>
    </div>
  );
}
