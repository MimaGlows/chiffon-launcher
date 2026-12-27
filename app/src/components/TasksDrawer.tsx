import { Layers, X } from "lucide-react";
import { AnimatePresence, motion, useReducedMotion } from "motion/react";
import { useEffect } from "react";
import {
  useActiveTaskIds,
  useSidecarStore,
  useTaskById,
} from "../store/sidecarStore";
import { formatBytes, formatEta, formatSpeed } from "../utils/format";

interface TasksDrawerProps {
  open: boolean;
  onClose: () => void;
}

function taskStatusBadgeClass(status: string): string {
  switch (status) {
    case "QUEUED":
      return "border-amber-500/40 bg-amber-500/15 text-amber-300";
    case "CANCELLING":
      return "border-orange-500/40 bg-orange-500/15 text-orange-300";
    default:
      return "border-sky-500/40 bg-sky-500/15 text-sky-300";
  }
}

/** Subscribes finely to a single `task_id` so 150ms progress events update only this row. */
function TaskDrawerItem({ taskId }: { taskId: string }) {
  const task = useTaskById(taskId);
  const cancelTask = useSidecarStore((s) => s.cancelTask);
  const isCancellingReq = useSidecarStore((s) =>
    Boolean(s.busy[`cancel:${taskId}`]),
  );

  if (!task) return null;

  const pct =
    task.bytes_total && task.bytes_total > 0
      ? Math.min(100, Math.round((task.bytes_done / task.bytes_total) * 100))
      : task.total > 0
        ? Math.min(100, Math.round((task.completed / task.total) * 100))
        : 0;

  return (
    <div className="space-y-2 rounded-xl border border-white/10 bg-[#0A0D13] p-3 text-xs">
      <div className="flex flex-wrap items-center gap-1.5">
        <span
          className={`rounded border px-1.5 py-0.5 text-[10px] font-semibold ${taskStatusBadgeClass(task.status)}`}
        >
          {task.status}
        </span>
        <span className="rounded border border-white/10 bg-white/[0.05] px-1.5 py-0.5 text-[10px] text-zinc-300">
          {task.phase}
        </span>
        {task.queue_position != null && (
          <span className="rounded border border-amber-500/35 bg-amber-500/10 px-1.5 py-0.5 text-[10px] text-amber-200">
            队列 #{task.queue_position}
          </span>
        )}
        <button
          type="button"
          disabled={!task.cancellable || isCancellingReq}
          onClick={() => void cancelTask(task.task_id)}
          className="ml-auto rounded-md border border-red-500/35 bg-red-950/40 px-2 py-0.5 text-[11px] font-medium text-red-200 hover:bg-red-900/50 disabled:cursor-not-allowed disabled:opacity-40"
        >
          {isCancellingReq ? "取消中…" : "取消"}
        </button>
      </div>

      <div className="flex items-center justify-between gap-2">
        <strong className="truncate text-zinc-100">{task.stage_id}</strong>
        <span className="font-mono text-[10px] text-zinc-500">
          {task.status === "QUEUED" ? "等待槽位" : `${pct}%`}
        </span>
      </div>

      <div className="h-1.5 w-full overflow-hidden rounded-full bg-white/10">
        <div
          className={`h-full transition-all ${
            task.status === "QUEUED"
              ? "bg-amber-500/50"
              : task.status === "CANCELLING"
                ? "bg-orange-400"
                : "bg-sky-400"
          }`}
          style={{ width: `${task.status === "QUEUED" ? 0 : pct}%` }}
        />
      </div>

      <div className="grid grid-cols-2 gap-x-3 gap-y-1 text-[11px] text-zinc-400">
        <span>
          文件: {task.completed}/{task.total}
        </span>
        <span>
          传输: {formatBytes(task.bytes_done)} / {formatBytes(task.bytes_total)}
        </span>
        <span>速率: {formatSpeed(task.speed_bps)}</span>
        <span>剩余: {formatEta(task.eta_seconds)}</span>
      </div>

      {task.current_item && (
        <div
          className="truncate rounded bg-black/40 px-2 py-1 font-mono text-[10px] text-zinc-400"
          title={task.current_item}
        >
          {task.current_item}
        </div>
      )}
    </div>
  );
}

export function TasksDrawer({ open, onClose }: TasksDrawerProps) {
  const taskIds = useActiveTaskIds();
  const prefersReducedMotion = useReducedMotion();

  useEffect(() => {
    if (!open) return;
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [open, onClose]);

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
            initial={prefersReducedMotion ? { opacity: 0 } : { x: 380, opacity: 0.9 }}
            animate={{ x: 0, opacity: 1 }}
            exit={prefersReducedMotion ? { opacity: 0 } : { x: 380, opacity: 0.9 }}
            transition={{
              duration: prefersReducedMotion ? 0 : 0.22,
              ease: "easeOut",
            }}
            className="relative z-10 flex h-full w-full max-w-[380px] flex-col border-l border-white/10 bg-[#10141D] shadow-2xl"
          >
            <div className="flex items-center justify-between border-b border-white/[0.08] px-4 py-3">
              <div className="flex items-center gap-2">
                <Layers className="h-4 w-4 text-sky-400" />
                <h2 className="text-xs font-semibold text-zinc-100">
                  全局同步任务 ({taskIds.length})
                </h2>
              </div>
              <button
                type="button"
                onClick={onClose}
                aria-label="关闭任务抽屉"
                className="rounded-md p-1 text-zinc-400 hover:bg-white/10 hover:text-zinc-100"
              >
                <X className="h-4 w-4" />
              </button>
            </div>

            <div className="flex-1 space-y-2.5 overflow-y-auto p-3.5">
              {taskIds.length === 0 ? (
                <div className="flex h-40 flex-col items-center justify-center rounded-xl border border-dashed border-white/10 text-center text-xs text-zinc-500">
                  <p>当前没有在途同步任务</p>
                  <p className="mt-1 text-[11px] text-zinc-600">
                    支持多源并发与 FIFO 排队控制
                  </p>
                </div>
              ) : (
                taskIds.map((id) => <TaskDrawerItem key={id} taskId={id} />)
              )}
            </div>
          </motion.aside>
        </div>
      )}
    </AnimatePresence>
  );
}
