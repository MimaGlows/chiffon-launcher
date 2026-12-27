import { ExternalLink, FileText, Info, Scale, Shield, X } from "lucide-react";
import { useEffect, useState } from "react";
import { getLegalTexts, openExternalUrl } from "../lib/tauriApi";
import { useSidecarStore } from "../store/sidecarStore";
import type { LegalTexts } from "../types/ipc";
import { SanitizedMarkdown } from "./SanitizedMarkdown";

interface AboutModalProps {
  open: boolean;
  onClose: () => void;
}

type AboutTab = "overview" | "notices" | "privacy";

const APP_VERSION = "0.1.0";
const REPO_URL = "https://github.com/MimaGlows/chiffon-launcher";
const HMCL_REPO_URL = "https://github.com/HMCL-dev/HMCL";

export function AboutModal({ open, onClose }: AboutModalProps) {
  const systemInfo = useSidecarStore((s) => s.systemInfo);
  const lifecycle = useSidecarStore((s) => s.lifecycle);
  const [tab, setTab] = useState<AboutTab>("overview");
  const [legalTexts, setLegalTexts] = useState<LegalTexts | null>(null);
  const [legalError, setLegalError] = useState<string | null>(null);

  useEffect(() => {
    if (!open) return;
    if (!legalTexts) {
      void getLegalTexts()
        .then((texts) => {
          setLegalTexts(texts);
          setLegalError(null);
        })
        .catch((err: unknown) => {
          setLegalError(err instanceof Error ? err.message : String(err));
        });
    }
    const onKeyDown = (e: KeyboardEvent) => {
      if (e.key === "Escape") onClose();
    };
    window.addEventListener("keydown", onKeyDown);
    return () => window.removeEventListener("keydown", onKeyDown);
  }, [open, onClose, legalTexts]);

  if (!open) return null;

  const handleOpenLink = (url: string) => {
    void openExternalUrl(url).catch(() => {
      // Swallowed if rejected by guard
    });
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/75 p-4">
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="about-modal-title"
        className="flex h-[82vh] w-full max-w-3xl flex-col overflow-hidden rounded-xl border border-white/12 bg-[#10141D] shadow-2xl"
      >
        {/* Header */}
        <div className="flex items-center justify-between border-b border-white/[0.08] px-5 py-3.5">
          <div className="flex items-center gap-2">
            <Info className="h-4 w-4 text-sky-400" />
            <h2
              id="about-modal-title"
              className="text-sm font-semibold text-zinc-100"
            >
              关于 Chiffon Launcher 与开源许可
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

        {/* Navigation tabs */}
        <div className="flex shrink-0 items-center gap-1 border-b border-white/[0.08] bg-[#0B0E14] px-5 py-2 text-xs">
          <button
            type="button"
            onClick={() => setTab("overview")}
            className={`inline-flex items-center gap-1.5 rounded-md px-3 py-1.5 font-medium transition-colors ${
              tab === "overview"
                ? "bg-white/12 text-white"
                : "text-zinc-400 hover:bg-white/[0.05] hover:text-zinc-200"
            }`}
          >
            <Scale className="h-3.5 w-3.5" />
            <span>版本与开源致谢</span>
          </button>
          <button
            type="button"
            onClick={() => setTab("notices")}
            className={`inline-flex items-center gap-1.5 rounded-md px-3 py-1.5 font-medium transition-colors ${
              tab === "notices"
                ? "bg-white/12 text-white"
                : "text-zinc-400 hover:bg-white/[0.05] hover:text-zinc-200"
            }`}
          >
            <FileText className="h-3.5 w-3.5" />
            <span>THIRD-PARTY-NOTICES</span>
          </button>
          <button
            type="button"
            onClick={() => setTab("privacy")}
            className={`inline-flex items-center gap-1.5 rounded-md px-3 py-1.5 font-medium transition-colors ${
              tab === "privacy"
                ? "bg-white/12 text-white"
                : "text-zinc-400 hover:bg-white/[0.05] hover:text-zinc-200"
            }`}
          >
            <Shield className="h-3.5 w-3.5" />
            <span>隐私政策 (PRIVACY)</span>
          </button>
        </div>

        {/* Body */}
        <div className="flex-1 overflow-y-auto p-5 text-xs select-text">
          {tab === "overview" && (
            <div className="space-y-4">
              {/* App & Sidecar version info */}
              <section className="rounded-xl border border-white/10 bg-[#0A0D13] p-4 space-y-3">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div>
                    <h3 className="text-base font-bold tracking-tight text-white">
                      Chiffon Launcher
                    </h3>
                    <p className="mt-0.5 text-zinc-400">
                      面向社区服务器的跨平台 Minecraft 声明式多源启动器
                    </p>
                  </div>
                  <span className="rounded-md border border-white/12 bg-white/[0.06] px-2.5 py-1 font-mono text-xs font-semibold text-zinc-100">
                    v{APP_VERSION}
                  </span>
                </div>

                <div className="grid grid-cols-1 gap-2 border-t border-white/[0.07] pt-3 sm:grid-cols-2">
                  <div className="rounded-lg bg-white/[0.03] px-3 py-2">
                    <div className="text-[10px] text-zinc-500">Java 侧车</div>
                    <div className="mt-0.5 font-mono text-zinc-200">
                      {systemInfo
                        ? `${systemInfo.name} ${systemInfo.version}`
                        : `状态: ${lifecycle?.state ?? "未知"}`}
                    </div>
                  </div>
                  <div className="rounded-lg bg-white/[0.03] px-3 py-2">
                    <div className="text-[10px] text-zinc-500">
                      chiffon-core / HMCL Headless
                    </div>
                    <div className="mt-0.5 font-mono text-zinc-200">
                      {systemInfo
                        ? `core ${systemInfo.chiffon_core_version ?? "unknown"} · headless=${String(systemInfo.hmcl_headless)}`
                        : "--"}
                    </div>
                  </div>
                  <div className="rounded-lg bg-white/[0.03] px-3 py-2 sm:col-span-2">
                    <div className="text-[10px] text-zinc-500">
                      数据目录 ({lifecycle?.data_dir_mode ?? "--"})
                    </div>
                    <div className="mt-0.5 break-all font-mono text-[11px] text-zinc-300">
                      {lifecycle?.data_dir ?? systemInfo?.data_dir ?? "--"}
                    </div>
                  </div>
                </div>
              </section>

              {/* AGPL-3.0-or-later declaration */}
              <section className="rounded-xl border border-white/10 bg-[#0A0D13] p-4 space-y-2">
                <div className="flex items-center justify-between gap-2">
                  <h3 className="text-xs font-semibold text-zinc-100">
                    开源许可声明 · GNU AGPL-3.0-or-later
                  </h3>
                  <button
                    type="button"
                    title={REPO_URL}
                    onClick={() => handleOpenLink(REPO_URL)}
                    className="inline-flex items-center gap-1 text-[11px] text-sky-400 hover:underline"
                  >
                    <span>项目仓库</span>
                    <ExternalLink className="h-3 w-3" />
                  </button>
                </div>
                <p className="leading-relaxed text-zinc-300">
                  Chiffon Launcher 整体依据{" "}
                  <strong className="text-zinc-100">
                    GNU Affero General Public License v3.0 or later (AGPL-3.0-or-later)
                  </strong>{" "}
                  公开发布。本软件按「现状」提供，不附带任何明示或默示担保；您可以依据许可证条款自由运行、学习、修改与再分发。
                </p>
                <p className="text-[11px] text-zinc-500">
                  NOT AN OFFICIAL MINECRAFT PRODUCT. NOT APPROVED BY OR ASSOCIATED WITH MOJANG OR MICROSOFT.
                </p>
              </section>

              {/* Prominent HMCL GPL-3.0 + Additional Terms attribution */}
              <section className="rounded-xl border border-sky-500/35 bg-sky-950/25 p-4 space-y-2.5">
                <div className="flex flex-wrap items-center justify-between gap-2">
                  <div className="flex items-center gap-2">
                    <span className="rounded bg-sky-500/20 px-2 py-0.5 font-mono text-[10px] font-semibold text-sky-300">
                      GPL-3.0-or-later WITH AdditionRef-HMCL
                    </span>
                    <h3 className="text-xs font-semibold text-white">
                      致谢 Hello Minecraft! Launcher (`HMCLCore`)
                    </h3>
                  </div>
                  <button
                    type="button"
                    title={HMCL_REPO_URL}
                    onClick={() => handleOpenLink(HMCL_REPO_URL)}
                    className="inline-flex items-center gap-1 text-[11px] text-sky-300 hover:underline"
                  >
                    <span>HMCL-dev/HMCL</span>
                    <ExternalLink className="h-3 w-3" />
                  </button>
                </div>

                <p className="leading-relaxed text-zinc-200">
                  本项目的 Java 侧车通过固定子模块（commit{" "}
                  <code className="rounded bg-black/40 px-1 py-0.5 font-mono text-[11px] text-sky-200">
                    95fefc26d3038ed7e90b73b4f8def42c3c10a352
                  </code>
                  ）集成了{" "}
                  <strong className="text-white">
                    Hello Minecraft! Launcher (HMCLCore)
                  </strong>
                  ，版权归属 The HMCL Authors（huangyuhui 及贡献者），并依据 GNU GPL-3.0 / AGPL-3.0 第 13 条兼容条款与本项目组合分发。
                </p>

                <div className="rounded-lg border border-sky-400/20 bg-black/35 p-3 space-y-1.5 text-[11px] text-zinc-300">
                  <div className="font-semibold text-sky-200">
                    HMCL GPL-3.0 第 7 条附加条款声明（Additional Terms）
                  </div>
                  <ol className="list-decimal space-y-1 pl-4">
                    <li>
                      修改版本已通过独立的软件名称（Chiffon Launcher）与版本号与原版 HMCL 作出明确区分（GPLv3 §7(c)）。
                    </li>
                    <li>
                      原版代码与本界面完整保留 HMCL 版权声明与许可文本（GPLv3 §7(b)）。
                    </li>
                    <li>
                      本地无头调度适配补丁（
                      <code className="font-mono">
                        patches/hmcl/0001-headless-scheduler.patch
                      </code>
                      ）已按 GPL-3.0 §5(a) 标明修改日期与说明，完整上游许可正文请切换至「THIRD-PARTY-NOTICES」标签页查阅。
                    </li>
                  </ol>
                </div>
              </section>
            </div>
          )}

          {tab === "notices" && (
            <div>
              {legalError ? (
                <div className="rounded-lg border border-red-500/35 bg-red-950/40 p-3 text-red-200">
                  加载 THIRD-PARTY-NOTICES.md 失败：{legalError}
                </div>
              ) : legalTexts ? (
                <SanitizedMarkdown content={legalTexts.third_party_notices} />
              ) : (
                <div className="py-10 text-center text-zinc-500">
                  正在加载第三方开源许可文本…
                </div>
              )}
            </div>
          )}

          {tab === "privacy" && (
            <div>
              {legalError ? (
                <div className="rounded-lg border border-red-500/35 bg-red-950/40 p-3 text-red-200">
                  加载 PRIVACY.md 失败：{legalError}
                </div>
              ) : legalTexts ? (
                <SanitizedMarkdown content={legalTexts.privacy_policy} />
              ) : (
                <div className="py-10 text-center text-zinc-500">
                  正在加载隐私政策文本…
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
