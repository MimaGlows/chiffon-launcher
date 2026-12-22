import { invoke } from "@tauri-apps/api/core";
import { motion } from "motion/react";
import {
  useSidecarStore,
  type SidecarInfoResponse,
  type SidecarPingResponse,
} from "./store/sidecarStore";

export function App() {
  const status = useSidecarStore((s) => s.status);
  const lastPing = useSidecarStore((s) => s.lastPing);
  const lastInfo = useSidecarStore((s) => s.lastInfo);
  const error = useSidecarStore((s) => s.error);
  const setLoading = useSidecarStore((s) => s.setLoading);
  const setPingResult = useSidecarStore((s) => s.setPingResult);
  const setInfoResult = useSidecarStore((s) => s.setInfoResult);
  const setError = useSidecarStore((s) => s.setError);

  const handlePing = async () => {
    setLoading();
    try {
      const result = await invoke<SidecarPingResponse>("ping_sidecar");
      console.info("[chiffon-launcher] system.ping response:", result);
      setPingResult(result);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      console.error("[chiffon-launcher] system.ping failed:", message);
      setError(message);
    }
  };

  const handleInfo = async () => {
    setLoading();
    try {
      const result = await invoke<SidecarInfoResponse>("get_sidecar_info");
      console.info("[chiffon-launcher] system.info response:", result);
      setInfoResult(result);
    } catch (err) {
      const message = err instanceof Error ? err.message : String(err);
      console.error("[chiffon-launcher] system.info failed:", message);
      setError(message);
    }
  };

  return (
    <main className="min-h-screen flex items-center justify-center p-6 bg-zinc-950 text-zinc-100">
      <motion.section
        initial={{ opacity: 0, y: 8 }}
        animate={{ opacity: 1, y: 0 }}
        transition={{ duration: 0.2 }}
        className="w-full max-w-xl rounded-xl border border-zinc-800 bg-zinc-900/80 p-6 shadow-lg space-y-5"
      >
        <header className="space-y-1">
          <p className="text-xs font-medium uppercase tracking-wider text-sky-400">
            Chiffon Launcher · MVP Scaffold
          </p>
          <h1 className="text-xl font-semibold">Headless Java Sidecar Bridge</h1>
          <p className="text-sm text-zinc-400">
            Minimal Tauri v2 shell verifying JSON-RPC 2.0 stdin/stdout communication with the
            headless Java sidecar.
          </p>
        </header>

        <div className="flex flex-wrap items-center gap-3">
          <button
            type="button"
            disabled={status === "loading"}
            onClick={handlePing}
            className="rounded-lg bg-sky-500 px-4 py-2 text-sm font-medium text-zinc-950 transition hover:bg-sky-400 disabled:opacity-50"
          >
            {status === "loading" ? "Calling…" : "Call system.ping"}
          </button>
          <button
            type="button"
            disabled={status === "loading"}
            onClick={handleInfo}
            className="rounded-lg border border-zinc-700 bg-zinc-800 px-4 py-2 text-sm font-medium text-zinc-100 transition hover:bg-zinc-700 disabled:opacity-50"
          >
            Call system.info
          </button>
          <span className="ml-auto text-xs text-zinc-400">
            Status: <strong className="text-zinc-200">{status}</strong>
          </span>
        </div>

        {error && (
          <div className="rounded-lg border border-red-500/40 bg-red-950/50 p-3 text-xs text-red-200">
            {error}
          </div>
        )}

        {lastPing && (
          <div className="space-y-1">
            <h2 className="text-xs font-medium uppercase tracking-wider text-zinc-400">
              Last system.ping
            </h2>
            <pre className="overflow-x-auto rounded-lg bg-zinc-950 p-3 text-xs text-emerald-300">
              {JSON.stringify(lastPing, null, 2)}
            </pre>
          </div>
        )}

        {lastInfo && (
          <div className="space-y-1">
            <h2 className="text-xs font-medium uppercase tracking-wider text-zinc-400">
              Last system.info
            </h2>
            <pre className="overflow-x-auto rounded-lg bg-zinc-950 p-3 text-xs text-sky-300">
              {JSON.stringify(lastInfo, null, 2)}
            </pre>
          </div>
        )}
      </motion.section>
    </main>
  );
}
