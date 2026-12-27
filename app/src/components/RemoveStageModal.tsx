import { Trash2, X } from "lucide-react";
import { useEffect, useState } from "react";
import { useSidecarStore } from "../store/sidecarStore";
import type { StageSummary } from "../types/ipc";

interface RemoveStageModalProps {
  stage: StageSummary | null;
  onClose: () => void;
}

export function RemoveStageModal({ stage, onClose }: RemoveStageModalProps) {
  const busy = useSidecarStore((s) => s.busy);
  const removeStage = useSidecarStore((s) => s.removeStage);
  const [deleteInstanceFiles, setDeleteInstanceFiles] = useState(false);

  useEffect(() => {
    setDeleteInstanceFiles(false);
  }, [stage?.stage_id]);

  useEffect(() => {
    if (!stage) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [stage, onClose]);

  if (!stage) return null;

  const isRemoving = Boolean(busy[`remove:${stage.stage_id}`]);

  const handleConfirm = async () => {
    const ok = await removeStage(stage.stage_id, deleteInstanceFiles);
    if (ok) {
      onClose();
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4">
      <div
        role="dialog"
        aria-modal="true"
        className="w-full max-w-md overflow-hidden rounded-xl border border-white/12 bg-[#10141D] shadow-2xl"
      >
        <div className="flex items-center justify-between border-b border-white/[0.08] px-5 py-3.5">
          <div className="flex items-center gap-2 text-red-300">
            <Trash2 className="h-4 w-4" />
            <h2 className="text-sm font-semibold text-zinc-100">
              移除服务器源
            </h2>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭"
            className="rounded-md p-1 text-zinc-400 hover:bg-white/10 hover:text-zinc-100"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="space-y-3.5 p-5 text-xs text-zinc-300">
          <p className="leading-relaxed">
            确定要取消订阅{" "}
            <strong className="text-zinc-100">{stage.display_name}</strong>（
            <code className="font-mono text-zinc-400">{stage.stage_id}</code>
            ）吗？
          </p>
          <p className="text-[11px] leading-relaxed text-zinc-400">
            此操作将从本地源列表移除该订阅并清理其舞台位图缓存；默认会保留实例目录（含{" "}
            <code className="font-mono">saves/</code> 等个人数据）。
          </p>

          <label className="flex cursor-pointer items-start gap-2.5 rounded-lg border border-red-500/25 bg-red-950/30 p-3 text-red-100">
            <input
              type="checkbox"
              checked={deleteInstanceFiles}
              onChange={(e) => setDeleteInstanceFiles(e.target.checked)}
              className="mt-0.5 accent-red-500"
            />
            <span className="leading-relaxed">
              同时彻底删除本地实例目录（<code className="font-mono">instances/{stage.stage_id}</code>），此操作不可恢复。
            </span>
          </label>
        </div>

        <div className="flex items-center justify-end gap-2 border-t border-white/[0.08] bg-[#0B0E14] px-5 py-3">
          <button
            type="button"
            onClick={onClose}
            className="rounded-lg border border-white/12 px-3.5 py-1.5 text-xs text-zinc-300 hover:bg-white/[0.06]"
          >
            取消
          </button>
          <button
            type="button"
            disabled={isRemoving}
            onClick={() => void handleConfirm()}
            className="rounded-lg bg-red-600 px-4 py-1.5 text-xs font-semibold text-white hover:bg-red-500 disabled:opacity-45"
          >
            {isRemoving ? "移除中…" : "确认移除"}
          </button>
        </div>
      </div>
    </div>
  );
}
