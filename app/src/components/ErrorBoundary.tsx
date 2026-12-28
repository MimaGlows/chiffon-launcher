import { AlertOctagon, RefreshCw, RotateCcw } from "lucide-react";
import { Component, type ErrorInfo, type ReactNode } from "react";
import { restartSidecarProcess } from "../lib/tauriApi";

interface ErrorBoundaryProps {
  children: ReactNode;
}

interface ErrorBoundaryState {
  hasError: boolean;
  errorMessage: string;
  restarting: boolean;
}

/**
 * Class-based React ErrorBoundary wrapping the main stage workspace while keeping
 * the frameless TitleBar and drag region outside so window controls always remain responsive.
 */
export class ErrorBoundary extends Component<
  ErrorBoundaryProps,
  ErrorBoundaryState
> {
  constructor(props: ErrorBoundaryProps) {
    super(props);
    this.state = {
      hasError: false,
      errorMessage: "",
      restarting: false,
    };
  }

  static getDerivedStateFromError(error: Error): Partial<ErrorBoundaryState> {
    return {
      hasError: true,
      errorMessage: error?.message || "渲染主界面时发生了未知错误",
    };
  }

  componentDidCatch(error: Error, info: ErrorInfo): void {
    console.error("[ErrorBoundary] Unhandled UI error:", error, info);
  }

  private handleReloadUi = (): void => {
    this.setState({ hasError: false, errorMessage: "", restarting: false });
    try {
      window.location.reload();
    } catch {
      // Fallback already cleared boundary state
    }
  };

  private handleRestartSidecar = async (): Promise<void> => {
    if (this.state.restarting) return;
    this.setState({ restarting: true });
    try {
      await restartSidecarProcess();
      this.setState({ hasError: false, errorMessage: "", restarting: false });
    } catch (err) {
      const msg = err instanceof Error ? err.message : String(err);
      this.setState({
        restarting: false,
        errorMessage: `重启侧车失败：${msg}`,
      });
    }
  };

  render(): ReactNode {
    if (!this.state.hasError) {
      return this.props.children;
    }

    return (
      <div className="flex flex-1 flex-col items-center justify-center bg-[#090C11] px-6 text-center text-zinc-100">
        <div className="w-full max-w-md space-y-4 rounded-xl border border-red-500/35 bg-[#10141D] p-6 shadow-2xl">
          <div className="mx-auto flex h-12 w-12 items-center justify-center rounded-xl border border-red-500/35 bg-red-500/15 text-red-300">
            <AlertOctagon className="h-6 w-6" />
          </div>
          <div className="space-y-1.5">
            <h2 className="text-base font-semibold text-white">
              界面渲染遇到意外错误
            </h2>
            <p className="text-xs leading-relaxed text-zinc-400">
              窗口控制栏仍可正常使用。您可以重新加载界面或重启 Java 侧车以恢复运行。
            </p>
          </div>

          {this.state.errorMessage && (
            <div className="rounded-lg border border-white/10 bg-black/45 px-3 py-2 text-left font-mono text-[11px] text-red-200 break-words select-text">
              {this.state.errorMessage}
            </div>
          )}

          <div className="flex flex-wrap items-center justify-center gap-2.5 pt-1">
            <button
              type="button"
              onClick={this.handleReloadUi}
              className="inline-flex items-center gap-1.5 rounded-lg bg-sky-500 px-4 py-2 text-xs font-semibold text-zinc-950 hover:bg-sky-400"
            >
              <RefreshCw className="h-3.5 w-3.5" />
              <span>重新加载界面</span>
            </button>
            <button
              type="button"
              disabled={this.state.restarting}
              onClick={() => void this.handleRestartSidecar()}
              className="inline-flex items-center gap-1.5 rounded-lg border border-amber-500/40 bg-amber-500/15 px-4 py-2 text-xs font-medium text-amber-200 hover:bg-amber-500/25 disabled:opacity-45"
            >
              <RotateCcw
                className={`h-3.5 w-3.5 ${this.state.restarting ? "animate-spin" : ""}`}
              />
              <span>{this.state.restarting ? "正在重启侧车…" : "重启侧车"}</span>
            </button>
          </div>
        </div>
      </div>
    );
  }
}
