import { CheckCircle2, ShieldAlert, ShieldCheck, X } from "lucide-react";
import { useEffect, useState, type FormEvent } from "react";
import { useSidecarStore } from "../store/sidecarStore";
import { ErrorNotice } from "./ErrorNotice";

interface AddSourceModalProps {
  open: boolean;
  onClose: () => void;
  onOpenDiagnostics: () => void;
}

export function AddSourceModal({
  open,
  onClose,
  onOpenDiagnostics,
}: AddSourceModalProps) {
  const inspectResult = useSidecarStore((s) => s.inspectResult);
  const inspectError = useSidecarStore((s) => s.inspectError);
  const pendingActions = useSidecarStore((s) => s.pendingActions);
  const isReady = useSidecarStore((s) => s.lifecycle?.state === "READY");
  const inspectSource = useSidecarStore((s) => s.inspectSource);
  const trustSource = useSidecarStore((s) => s.trustSource);
  const clearInspectResult = useSidecarStore((s) => s.clearInspectResult);

  const [releaseUrl, setReleaseUrl] = useState("");
  const [publicKey, setPublicKey] = useState("");
  const [stageUrl, setStageUrl] = useState("");
  const [displayName, setDisplayName] = useState("");
  const [stageIdInput, setStageIdInput] = useState("");
  const [confirmKeyRotation, setConfirmKeyRotation] = useState(false);

  useEffect(() => {
    if (inspectResult) {
      setConfirmKeyRotation(false);
      setStageIdInput(
        inspectResult.existing_stage_id ?? inspectResult.suggested_stage_id,
      );
      if (!displayName.trim()) {
        setDisplayName(inspectResult.display_name);
      }
    }
  }, [inspectResult]);

  if (!open) return null;

  const needsRotationConfirm = inspectResult?.trust_status === "KEY_ROTATED";

  const handleClose = () => {
    clearInspectResult();
    onClose();
  };

  const handleInspect = async (e: FormEvent) => {
    e.preventDefault();
    await inspectSource({
      release_url: releaseUrl.trim(),
      public_key: publicKey.trim(),
      stage_url: stageUrl.trim() || undefined,
    });
  };

  const handleTrust = async () => {
    if (!inspectResult) return;
    const ok = await trustSource({
      release_url: inspectResult.release_url,
      public_key: inspectResult.public_key,
      expected_public_key_fingerprint: inspectResult.public_key_fingerprint,
      stage_url: stageUrl.trim() || null,
      stage_id: stageIdInput.trim() || undefined,
      display_name: displayName.trim() || undefined,
      allow_key_rotation: confirmKeyRotation,
    });
    if (ok) {
      setReleaseUrl("");
      setPublicKey("");
      setStageUrl("");
      setDisplayName("");
      setStageIdInput("");
      setConfirmKeyRotation(false);
      onClose();
    }
  };

  return (
    <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4">
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="add-source-title"
        className="flex max-h-[86vh] w-full max-w-xl flex-col overflow-hidden rounded-xl border border-white/12 bg-[#10141D] shadow-2xl"
      >
        <div className="flex items-center justify-between border-b border-white/[0.08] px-5 py-3.5">
          <div className="flex items-center gap-2">
            <ShieldCheck className="h-4 w-4 text-sky-400" />
            <h2
              id="add-source-title"
              className="text-sm font-semibold text-zinc-100"
            >
              添加服务器源与信任确认
            </h2>
          </div>
          <button
            type="button"
            onClick={handleClose}
            aria-label="关闭弹窗"
            className="rounded-md p-1 text-zinc-400 hover:bg-white/10 hover:text-zinc-100"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        <div className="flex-1 space-y-4 overflow-y-auto p-5 text-xs">
          <form onSubmit={(e) => void handleInspect(e)} className="space-y-3">
            <div className="space-y-1">
              <label className="block text-[11px] font-medium text-zinc-400">
                发布清单地址 (`release_url`) *
              </label>
              <input
                type="text"
                required
                placeholder="https://pack.example.com/pack/release.json"
                value={releaseUrl}
                onChange={(e) => setReleaseUrl(e.target.value)}
                className="w-full rounded-lg border border-white/12 bg-[#090C11] px-3 py-2 text-zinc-100 placeholder:text-zinc-600 focus:border-sky-500/60 focus:outline-none select-text"
              />
            </div>

            <div className="space-y-1">
              <label className="block text-[11px] font-medium text-zinc-400">
                Ed25519 公钥 (`public_key`) *
              </label>
              <input
                type="text"
                required
                placeholder="SPKI Base64 / 32B Raw Base64 / Base64URL"
                value={publicKey}
                onChange={(e) => setPublicKey(e.target.value)}
                className="w-full rounded-lg border border-white/12 bg-[#090C11] px-3 py-2 font-mono text-zinc-100 placeholder:text-zinc-600 focus:border-sky-500/60 focus:outline-none select-text"
              />
            </div>

            <div className="grid grid-cols-1 gap-3 sm:grid-cols-2">
              <div className="space-y-1">
                <label className="block text-[11px] font-medium text-zinc-400">
                  自定义舞台清单 (`stage_url`，可选)
                </label>
                <input
                  type="text"
                  placeholder="留空则自动探测同级 stage.json"
                  value={stageUrl}
                  onChange={(e) => setStageUrl(e.target.value)}
                  className="w-full rounded-lg border border-white/12 bg-[#090C11] px-3 py-2 text-zinc-100 placeholder:text-zinc-600 focus:border-sky-500/60 focus:outline-none select-text"
                />
              </div>

              <div className="space-y-1">
                <label className="block text-[11px] font-medium text-zinc-400">
                  显示名称 (`display_name`，可选)
                </label>
                <input
                  type="text"
                  placeholder="默认取自清单"
                  value={displayName}
                  onChange={(e) => setDisplayName(e.target.value)}
                  className="w-full rounded-lg border border-white/12 bg-[#090C11] px-3 py-2 text-zinc-100 placeholder:text-zinc-600 focus:border-sky-500/60 focus:outline-none select-text"
                />
              </div>
            </div>

            <div className="flex items-center justify-between pt-1">
              <span className="text-[11px] text-zinc-500">
                探测阶段仅校验签名，不向本地数据目录写入任何文件。
              </span>
              <button
                type="submit"
                disabled={!isReady || Boolean(pendingActions.inspect)}
                className="rounded-lg bg-sky-500 px-4 py-2 text-xs font-semibold text-zinc-950 transition-colors hover:bg-sky-400 disabled:cursor-not-allowed disabled:opacity-45"
              >
                {pendingActions.inspect ? "正在探测…" : "探测签名"}
              </button>
            </div>
          </form>

          {inspectError && (
            <ErrorNotice
              error={inspectError}
              variant="inline"
              onRetry={
                inspectError.retryable && releaseUrl.trim() && publicKey.trim()
                  ? () =>
                      void inspectSource({
                        release_url: releaseUrl.trim(),
                        public_key: publicKey.trim(),
                        stage_url: stageUrl.trim() || undefined,
                      })
                  : undefined
              }
              retryDisabled={!isReady || Boolean(pendingActions.inspect)}
              onOpenDiagnostics={onOpenDiagnostics}
            />
          )}

          {inspectResult && (
            <div className="space-y-3 rounded-xl border border-white/12 bg-[#0A0D13] p-4">
              <div className="flex flex-wrap items-center gap-2">
                <span
                  className={`inline-flex items-center gap-1 rounded-md border px-2 py-0.5 text-[11px] font-semibold ${
                    inspectResult.trust_status === "KEY_ROTATED"
                      ? "border-amber-500/50 bg-amber-500/15 text-amber-300"
                      : inspectResult.trust_status === "TRUSTED"
                        ? "border-emerald-500/40 bg-emerald-500/15 text-emerald-300"
                        : "border-sky-500/40 bg-sky-500/15 text-sky-300"
                  }`}
                >
                  {inspectResult.trust_status === "KEY_ROTATED" ? (
                    <ShieldAlert className="h-3 w-3" />
                  ) : (
                    <CheckCircle2 className="h-3 w-3" />
                  )}
                  {inspectResult.trust_status}
                </span>
                <strong className="text-sm text-zinc-100">
                  {inspectResult.pack_id}
                </strong>
                <span className="text-zinc-400">v{inspectResult.version}</span>
                {inspectResult.mc_version && (
                  <span className="rounded bg-white/[0.06] px-1.5 py-0.5 text-[11px] text-zinc-300">
                    MC {inspectResult.mc_version}
                    {inspectResult.loader ? ` · ${inspectResult.loader}` : ""}
                  </span>
                )}
              </div>

              <div className="space-y-1.5 rounded-lg border border-white/[0.08] bg-black/50 p-3 select-text">
                <div className="text-[11px] font-medium text-zinc-400">
                  Ed25519 公钥 SHA-256 指纹（请与服主官方公布指纹逐字核对）
                </div>
                <div className="break-all font-mono text-[11px] leading-relaxed text-emerald-300 select-all">
                  {inspectResult.public_key_fingerprint}
                </div>
                {inspectResult.previous_fingerprint && (
                  <div className="border-t border-white/[0.08] pt-2">
                    <div className="text-[11px] font-medium text-amber-300">
                      本地已信任的旧指纹
                    </div>
                    <div className="mt-0.5 break-all font-mono text-[11px] leading-relaxed text-amber-200/80 select-all">
                      {inspectResult.previous_fingerprint}
                    </div>
                  </div>
                )}
              </div>

              <div className="space-y-1">
                <label className="block text-[11px] font-medium text-zinc-400">
                  本地舞台 ID (`stage_id`)
                </label>
                <input
                  type="text"
                  value={stageIdInput}
                  disabled={Boolean(inspectResult.existing_stage_id)}
                  onChange={(e) => setStageIdInput(e.target.value)}
                  className="w-full rounded-lg border border-white/12 bg-[#10141D] px-3 py-1.5 font-mono text-xs text-zinc-100 disabled:opacity-55 select-text"
                />
              </div>

              {needsRotationConfirm && (
                <label className="flex items-start gap-2.5 rounded-lg border border-amber-500/40 bg-amber-950/40 p-3 text-amber-100 cursor-pointer">
                  <input
                    type="checkbox"
                    checked={confirmKeyRotation}
                    onChange={(e) => setConfirmKeyRotation(e.target.checked)}
                    className="mt-0.5 accent-amber-500"
                  />
                  <span className="leading-relaxed">
                    <strong className="block text-amber-200">
                      检测到签名公钥轮换 (`KEY_ROTATED`)
                    </strong>
                    我已通过独立渠道向服主核实上述新指纹，并显式确认允许替换本地信任锚点（旧舞台缓存将自动失效）。
                  </span>
                </label>
              )}

              <div className="flex items-center justify-end gap-2 pt-1">
                <button
                  type="button"
                  onClick={clearInspectResult}
                  className="rounded-lg border border-white/12 px-3 py-1.5 text-zinc-300 hover:bg-white/[0.06]"
                >
                  取消预览
                </button>
                <button
                  type="button"
                  disabled={
                    !isReady ||
                    Boolean(pendingActions.trust) ||
                    (needsRotationConfirm && !confirmKeyRotation)
                  }
                  onClick={() => void handleTrust()}
                  className="rounded-lg bg-emerald-500 px-4 py-1.5 font-semibold text-zinc-950 hover:bg-emerald-400 disabled:cursor-not-allowed disabled:opacity-45"
                >
                  {pendingActions.trust ? "正在保存…" : "确认信任并添加"}
                </button>
              </div>
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
