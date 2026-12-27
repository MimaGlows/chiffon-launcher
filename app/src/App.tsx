import { useEffect, useMemo, useState } from "react";
import { AboutModal } from "./components/AboutModal";
import { AddSourceModal } from "./components/AddSourceModal";
import { CloseConfirmModal } from "./components/CloseConfirmModal";
import { DiagnosticsDrawer } from "./components/DiagnosticsDrawer";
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
  const selectedStage = useStageById(selectedStageId);
  const selectedPresentation = useStagePresentation(selectedStageId);

  const [addSourceOpen, setAddSourceOpen] = useState(false);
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

  return (
    <div
      className="flex h-screen w-screen flex-col overflow-hidden bg-[#090C11] text-zinc-100"
      style={rootTheme.cssVariables}
    >
      <TitleBar
        tasksOpen={tasksOpen}
        diagnosticsOpen={diagnosticsOpen}
        onToggleTasks={handleToggleTasks}
        onToggleDiagnostics={handleToggleDiagnostics}
        onOpenAbout={() => setAboutOpen(true)}
      />

      <div className="relative flex min-h-0 flex-1 overflow-hidden">
        <StageSidebar onOpenAddSource={() => setAddSourceOpen(true)} />
        <StageView
          onOpenAddSource={() => setAddSourceOpen(true)}
          onOpenPlan={(id) => setPlanStageId(id)}
          onOpenRemove={(stage) => setRemoveTarget(stage)}
          onOpenTasks={() => {
            setDiagnosticsOpen(false);
            setTasksOpen(true);
          }}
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
      />
      <PlanModal stageId={planStageId} onClose={() => setPlanStageId(null)} />
      <RemoveStageModal
        stage={removeTarget}
        onClose={() => setRemoveTarget(null)}
      />
      <AboutModal open={aboutOpen} onClose={() => setAboutOpen(false)} />
      <CloseConfirmModal />
    </div>
  );
}
