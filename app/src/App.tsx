import { RotateCw } from "lucide-react";
import { useEffect, useMemo, useState } from "react";
import { AboutModal } from "./components/AboutModal";
import { AddSourceModal } from "./components/AddSourceModal";
import { AuthModal } from "./components/AuthModal";
import { CloseConfirmModal } from "./components/CloseConfirmModal";
import { DiagnosticsDrawer } from "./components/DiagnosticsDrawer";
import { ErrorBoundary } from "./components/ErrorBoundary";
import { PlanModal } from "./components/PlanModal";
import { RemoveStageModal } from "./components/RemoveStageModal";
import { StageSidebar } from "./components/StageSidebar";
import { StageView } from "./components/StageView";
import { TasksDrawer } from "./components/TasksDrawer";
import { TitleBar } from "./components/TitleBar";
import {
  useSidecarStore,
  useStageById,
  useStagePresentation,
} from "./store/sidecarStore";
import type { StageSummary } from "./types/ipc";
import { resolveStageTheme } from "./utils/themeColor";

export function App() {
  const initListeners = useSidecarStore((s) => s.initListeners);
  const selectedStageId = useSidecarStore((s) => s.selectedStageId);
  const lifecycle = useSidecarStore((s) => s.lifecycle);
  const closePrompt = useSidecarStore((s) => s.closePrompt);
  const isClosing = useSidecarStore((s) => Boolean(s.pendingActions.close));
  const dismissClosePrompt = useSidecarStore((s) => s.dismissClosePrompt);
  const clearInspectResult = useSidecarStore((s) => s.clearInspectResult);
  const selectedStage = useStageById(selectedStageId);
  const selectedPresentation = useStagePresentation(selectedStageId);

  const [addSourceOpen, setAddSourceOpen] = useState(false);
  const [authOpen, setAuthOpen] = useState(false);
  const [planStageId, setPlanStageId] = useState<string | null>(null);
  const [removeTarget, setRemoveTarget] = useState<StageSummary | null>(null);
  const [tasksOpen, setTasksOpen] = useState(false);
  const [diagnosticsOpen, setDiagnosticsOpen] = useState(false);
  const [aboutOpen, setAboutOpen] = useState(false);

  useEffect(() => {
    let cleanup: (() => void) | undefined;
    let cancelled = false;
    void initListeners().then((fn) => {
      if (cancelled) {
        fn();
      } else {
        cleanup = fn;
      }
    });
    return () => {
      cancelled = true;
      cleanup?.();
    };
  }, [initListeners]);

  // Centralized Escape handler: closes strictly the topmost modal/drawer in z-order.
  // While confirmClose is actively executing, Escape is suppressed to protect graceful shutdown.
  useEffect(() => {
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key !== "Escape") return;

      if (closePrompt) {
        if (!isClosing) {
          dismissClosePrompt();
        }
        return;
      }
      if (removeTarget) {
        setRemoveTarget(null);
        return;
      }
      if (planStageId) {
        setPlanStageId(null);
        return;
      }
      if (addSourceOpen) {
        clearInspectResult();
        setAddSourceOpen(false);
        return;
      }
      if (authOpen) {
        setAuthOpen(false);
        return;
      }
      if (aboutOpen) {
        setAboutOpen(false);
        return;
      }
      if (diagnosticsOpen) {
        setDiagnosticsOpen(false);
        return;
      }
      if (tasksOpen) {
        setTasksOpen(false);
      }
    };

    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [
    closePrompt,
    isClosing,
    dismissClosePrompt,
    removeTarget,
    planStageId,
    addSourceOpen,
    authOpen,
    clearInspectResult,
    aboutOpen,
    diagnosticsOpen,
    tasksOpen,
  ]);

  const rootTheme = useMemo(
    () =>
      resolveStageTheme(
        selectedPresentation?.presentation.theme_color ??
          selectedStage?.stage_theme_color ??
          null,
      ),
    [
      selectedPresentation?.presentation.theme_color,
      selectedStage?.stage_theme_color,
    ],
  );

  const handleToggleTasks = () => {
    setTasksOpen((prev) => {
      const next = !prev;
      if (next) setDiagnosticsOpen(false);
      return next;
    });
  };

  const handleToggleDiagnostics = () => {
    setDiagnosticsOpen((prev) => {
      const next = !prev;
      if (next) setTasksOpen(false);
      return next;
    });
  };

  const handleOpenDiagnostics = () => {
    setTasksOpen(false);
    setDiagnosticsOpen(true);
  };

  const isRestarting = lifecycle?.state === "RESTARTING";

  return (
    <div
      className="flex h-screen w-screen flex-col overflow-hidden bg-[#090C11] text-zinc-100"
      style={rootTheme.cssVariables}
    >
      {/* TitleBar and drag region strictly stay OUTSIDE ErrorBoundary */}
      <TitleBar
        tasksOpen={tasksOpen}
        diagnosticsOpen={diagnosticsOpen}
        authOpen={authOpen}
        onToggleTasks={handleToggleTasks}
        onToggleDiagnostics={handleToggleDiagnostics}
        onOpenAuth={() => setAuthOpen(true)}
        onOpenAbout={() => setAboutOpen(true)}
      />

      {/* Non-blocking top status banner while sidecar is auto-restarting */}
      {isRestarting && (
        <div
          role="status"
          className="relative z-20 flex shrink-0 items-center justify-between gap-3 border-b border-amber-500/35 bg-amber-950/75 px-4 py-1.5 text-xs text-amber-100"
        >
          <div className="flex min-w-0 items-center gap-2">
            <RotateCw className="h-3.5 w-3.5 shrink-0 animate-spin text-amber-300" />
            <span className="truncate">
              Java 侧车正在自动重启（第 {Math.max(1, lifecycle?.restart_count ?? 1)}/
              {lifecycle?.max_restarts ?? 3} 次），写操作已临时禁用…
            </span>
          </div>
          <button
            type="button"
            onClick={handleOpenDiagnostics}
            className="shrink-0 rounded border border-amber-400/35 bg-amber-500/15 px-2 py-0.5 text-[11px] font-medium text-amber-100 hover:bg-amber-500/25"
          >
            查看日志
          </button>
        </div>
      )}

      <ErrorBoundary>
        <div className="relative flex min-h-0 flex-1 overflow-hidden">
          <StageSidebar onOpenAddSource={() => setAddSourceOpen(true)} />
          <StageView
            onOpenAddSource={() => setAddSourceOpen(true)}
            onOpenAuth={() => setAuthOpen(true)}
            onOpenPlan={(id) => setPlanStageId(id)}
            onOpenRemove={(stage) => setRemoveTarget(stage)}
            onOpenTasks={() => {
              setDiagnosticsOpen(false);
              setTasksOpen(true);
            }}
            onOpenDiagnostics={handleOpenDiagnostics}
          />
        </div>

        {/* Drawers */}
        <TasksDrawer open={tasksOpen} onClose={() => setTasksOpen(false)} />
        <DiagnosticsDrawer
          open={diagnosticsOpen}
          onClose={() => setDiagnosticsOpen(false)}
        />

        {/* Modals */}
        <AddSourceModal
          open={addSourceOpen}
          onClose={() => setAddSourceOpen(false)}
          onOpenDiagnostics={handleOpenDiagnostics}
        />
        <AuthModal
          open={authOpen}
          onClose={() => setAuthOpen(false)}
          onOpenDiagnostics={handleOpenDiagnostics}
        />
        <PlanModal
          stageId={planStageId}
          onClose={() => setPlanStageId(null)}
          onOpenDiagnostics={handleOpenDiagnostics}
        />
        <RemoveStageModal
          stage={removeTarget}
          onClose={() => setRemoveTarget(null)}
        />
        <AboutModal open={aboutOpen} onClose={() => setAboutOpen(false)} />
        <CloseConfirmModal />
      </ErrorBoundary>
    </div>
  );
}
