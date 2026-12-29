import {
  Check,
  Copy,
  ExternalLink,
  Info,
  KeyRound,
  Loader2,
  LogOut,
  ShieldCheck,
  UserCheck,
  X,
} from "lucide-react";
import { useEffect, useState } from "react";
import { openExternalUrl } from "../lib/tauriApi";
import { useSidecarStore } from "../store/sidecarStore";
import { formatDateLabel } from "../utils/format";
import { ErrorNotice } from "./ErrorNotice";

interface AuthModalProps {
  open: boolean;
  onClose: () => void;
  onOpenDiagnostics?: () => void;
}

export function AuthModal({
  open,
  onClose,
  onOpenDiagnostics,
}: AuthModalProps) {
  const authStatus = useSidecarStore((s) => s.authStatus);
  const isReady = useSidecarStore((s) => s.lifecycle?.state === "READY");
  const isPkcePending = useSidecarStore((s) =>
    Boolean(s.pendingActions["auth:pkce"]),
  );
  const isDevicePending = useSidecarStore((s) =>
    Boolean(s.pendingActions["auth:device"]),
  );
  const isLogoutPending = useSidecarStore((s) =>
    Boolean(s.pendingActions["auth:logout"]),
  );
  const fetchAuthStatus = useSidecarStore((s) => s.fetchAuthStatus);
  const loginPkce = useSidecarStore((s) => s.loginPkce);
  const loginDeviceCode = useSidecarStore((s) => s.loginDeviceCode);
  const cancelLogin = useSidecarStore((s) => s.cancelLogin);
  const logoutAuth = useSidecarStore((s) => s.logoutAuth);

  const [copiedCode, setCopiedCode] = useState(false);

  useEffect(() => {
    if (open) {
      setCopiedCode(false);
      void fetchAuthStatus();
    }
  }, [open, fetchAuthStatus]);

  if (!open) return null;

  const configured = authStatus?.configured ?? false;
  const loggedIn = Boolean(authStatus?.logged_in && authStatus.active_account);
  const loginInProgress = Boolean(authStatus?.login_in_progress);
  const loginMode = authStatus?.login_mode ?? null;
  const devicePrompt = authStatus?.device_code_prompt ?? null;
  const activeAccount = authStatus?.active_account ?? null;
  const lastError = authStatus?.last_error ?? null;

  const handleCopyUserCode = async () => {
    if (!devicePrompt?.user_code) return;
    try {
      await navigator.clipboard.writeText(devicePrompt.user_code);
      setCopiedCode(true);
      window.setTimeout(() => setCopiedCode(false), 2000);
    } catch {
      // Clipboard API may fail in restricted webviews; text remains selectable
    }
  };

  const handleOpenVerificationUri = () => {
    if (!devicePrompt?.verification_uri) return;
    void openExternalUrl(devicePrompt.verification_uri).catch(() => {
      // Rust URL guard validates https:// strictly
    });
  };

  return (
    <div
      className="fixed inset-0 z-50 flex items-center justify-center bg-black/65 p-4 backdrop-blur-[2px]"
      onClick={(e) => {
        if (e.target === e.currentTarget) onClose();
      }}
    >
      <div
        role="dialog"
        aria-modal="true"
        aria-labelledby="auth-modal-title"
        className="w-full max-w-md overflow-hidden rounded-xl border border-white/12 bg-[#10141D] text-zinc-100 shadow-2xl"
      >
        {/* Header */}
        <div className="flex items-center justify-between border-b border-white/[0.08] px-5 py-3.5">
          <div className="flex items-center gap-2">
            <ShieldCheck
              className="h-4 w-4"
              style={{ color: "var(--stage-accent, #4F8EF7)" }}
            />
            <h2 id="auth-modal-title" className="text-sm font-semibold">
              微软正版账号
            </h2>
          </div>
          <button
            type="button"
            onClick={onClose}
            aria-label="关闭账号弹窗"
            className="rounded-md p-1 text-zinc-400 transition-colors hover:bg-white/10 hover:text-zinc-100"
          >
            <X className="h-4 w-4" />
          </button>
        </div>

        {/* Body */}
        <div className="space-y-4 p-5 text-xs">
          {lastError && (
            <ErrorNotice
              error={lastError}
              variant="inline"
              onOpenDiagnostics={onOpenDiagnostics}
            />
          )}

          {loggedIn && activeAccount ? (
            <div className="space-y-4">
              <div className="rounded-xl border border-emerald-500/30 bg-emerald-950/25 p-4 space-y-2.5">
                <div className="flex items-center gap-2.5">
                  <div className="flex h-9 w-9 shrink-0 items-center justify-center rounded-lg border border-emerald-400/30 bg-emerald-500/15 text-emerald-300">
                    <UserCheck className="h-4 w-4" />
                  </div>
                  <div className="min-w-0 flex-1">
                    <div className="flex items-center gap-2">
                      <span className="truncate text-sm font-semibold text-white">
                        {activeAccount.username}
                      </span>
                      <span className="rounded border border-emerald-400/35 bg-emerald-500/15 px-1.5 py-0.5 text-[10px] font-medium text-emerald-200">
                        正版已登录
                      </span>
                    </div>
                    <p className="mt-0.5 truncate font-mono text-[11px] text-zinc-400 select-text">
                      {activeAccount.uuid}
                    </p>
                  </div>
                </div>

                <div className="flex items-center justify-between border-t border-white/[0.07] pt-2 text-[11px] text-zinc-400">
                  <span>凭据由系统安全托管（仅内存持有访问令牌）</span>
                  <span>{formatDateLabel(activeAccount.last_login_at)}</span>
                </div>
              </div>

              <div className="flex items-center justify-end gap-2">
                <button
                  type="button"
                  onClick={onClose}
                  className="rounded-lg border border-white/12 bg-white/[0.05] px-3.5 py-2 text-xs font-medium text-zinc-200 hover:bg-white/10"
                >
                  完成
                </button>
                <button
                  type="button"
                  disabled={isLogoutPending}
                  onClick={() => void logoutAuth()}
                  className="inline-flex items-center gap-1.5 rounded-lg border border-red-500/35 bg-red-500/15 px-3.5 py-2 text-xs font-medium text-red-200 hover:bg-red-500/25 disabled:opacity-45"
                >
                  <LogOut className="h-3.5 w-3.5" />
                  <span>{isLogoutPending ? "正在退出…" : "退出登录"}</span>
                </button>
              </div>
            </div>
          ) : !configured ? (
            <div className="space-y-4">
              <div className="flex items-start gap-2.5 rounded-xl border border-amber-500/30 bg-amber-950/30 p-4 text-amber-100">
                <Info className="mt-0.5 h-4 w-4 shrink-0 text-amber-300" />
                <div className="space-y-1.5 leading-relaxed">
                  <p className="font-semibold">当前构建未配置微软正版登录</p>
                  <p className="text-[11px] text-amber-100/85">
                    未检测到有效的{" "}
                    <code className="rounded bg-black/40 px-1 py-0.5 font-mono text-[10px]">
                      CHIFFON_MSA_CLIENT_ID
                    </code>
                    。请使用官方发行版，或在本地启动前通过环境变量注入有效的 Azure
                    应用 GUID 后重启启动器。
                  </p>
                </div>
              </div>

              <div className="flex justify-end">
                <button
                  type="button"
                  onClick={onClose}
                  className="rounded-lg border border-white/12 bg-white/[0.06] px-4 py-2 text-xs font-medium text-zinc-200 hover:bg-white/12"
                >
                  知道了
                </button>
              </div>
            </div>
          ) : loginInProgress && loginMode === "device_code" && devicePrompt ? (
            <div className="space-y-4">
              <div className="rounded-xl border border-white/10 bg-[#0A0D13] p-4 space-y-3">
                <p className="text-zinc-300 leading-relaxed">
                  请在浏览器中打开验证页面，并输入以下一次性设备代码完成微软账号授权：
                </p>

                <div className="flex items-center justify-between gap-2 rounded-lg border border-white/12 bg-black/50 px-3.5 py-2.5">
                  <span className="font-mono text-lg font-bold tracking-[0.18em] text-white select-all">
                    {devicePrompt.user_code}
                  </span>
                  <button
                    type="button"
                    onClick={() => void handleCopyUserCode()}
                    className="inline-flex items-center gap-1 rounded-md border border-white/15 bg-white/10 px-2.5 py-1.5 text-[11px] font-medium text-zinc-100 hover:bg-white/15"
                  >
                    {copiedCode ? (
                      <>
                        <Check className="h-3.5 w-3.5 text-emerald-300" />
                        <span>已复制</span>
                      </>
                    ) : (
                      <>
                        <Copy className="h-3.5 w-3.5" />
                        <span>复制代码</span>
                      </>
                    )}
                  </button>
                </div>

                <div className="flex flex-wrap items-center justify-between gap-2">
                  <span className="truncate font-mono text-[11px] text-zinc-400 select-text">
                    {devicePrompt.verification_uri}
                  </span>
                  <button
                    type="button"
                    onClick={handleOpenVerificationUri}
                    className="inline-flex shrink-0 items-center gap-1.5 rounded-lg px-3 py-1.5 text-xs font-semibold transition-opacity hover:opacity-95"
                    style={{
                      backgroundColor: "var(--stage-accent, #4F8EF7)",
                      color: "var(--stage-accent-fg, #090C10)",
                    }}
                  >
                    <ExternalLink className="h-3.5 w-3.5" />
                    <span>打开验证页面</span>
                  </button>
                </div>
              </div>

              <div className="flex items-center justify-between gap-2">
                <span className="inline-flex items-center gap-1.5 text-[11px] text-zinc-400">
                  <Loader2 className="h-3.5 w-3.5 animate-spin text-sky-400" />
                  <span>正在等待浏览器授权确认…</span>
                </span>
                <button
                  type="button"
                  onClick={() => void cancelLogin()}
                  className="rounded-lg border border-white/12 bg-white/[0.06] px-3.5 py-1.5 text-xs font-medium text-zinc-200 hover:bg-white/12"
                >
                  取消
                </button>
              </div>
            </div>
          ) : loginInProgress && loginMode === "pkce" ? (
            <div className="space-y-4">
              <div className="flex flex-col items-center gap-3 rounded-xl border border-white/10 bg-[#0A0D13] px-5 py-6 text-center">
                <Loader2
                  className="h-6 w-6 animate-spin"
                  style={{ color: "var(--stage-accent, #4F8EF7)" }}
                />
                <div className="space-y-1">
                  <p className="text-sm font-medium text-zinc-100">
                    请在系统浏览器中完成登录
                  </p>
                  <p className="text-[11px] leading-relaxed text-zinc-400">
                    授权完成后浏览器将自动回调本地回环端口并关闭。如系统浏览器无法拉起，可取消后改用设备代码登录。
                  </p>
                </div>
              </div>

              <div className="flex justify-end">
                <button
                  type="button"
                  onClick={() => void cancelLogin()}
                  className="rounded-lg border border-white/12 bg-white/[0.06] px-4 py-2 text-xs font-medium text-zinc-200 hover:bg-white/12"
                >
                  取消登录
                </button>
              </div>
            </div>
          ) : (
            <div className="space-y-4">
              <p className="leading-relaxed text-zinc-300">
                使用拥有{" "}
                <strong className="font-medium text-zinc-100">
                  Minecraft: Java Edition
                </strong>{" "}
                的微软正版账号登录。刷新令牌将通过系统安全凭据库加密保存，绝不明文落盘。
              </p>

              <div className="space-y-2.5">
                <button
                  type="button"
                  disabled={!isReady || isPkcePending || isDevicePending}
                  onClick={() => void loginPkce()}
                  className="flex w-full items-center justify-center gap-2 rounded-lg px-4 py-2.5 text-xs font-semibold transition-opacity hover:opacity-95 disabled:cursor-not-allowed disabled:opacity-45"
                  style={{
                    backgroundColor: "var(--stage-accent, #4F8EF7)",
                    color: "var(--stage-accent-fg, #090C10)",
                  }}
                >
                  {isPkcePending ? (
                    <Loader2 className="h-4 w-4 animate-spin" />
                  ) : (
                    <ExternalLink className="h-4 w-4" />
                  )}
                  <span>使用浏览器登录（推荐 · PKCE）</span>
                </button>

                <button
                  type="button"
                  disabled={!isReady || isPkcePending || isDevicePending}
                  onClick={() => void loginDeviceCode()}
                  className="flex w-full items-center justify-center gap-2 rounded-lg border border-white/12 bg-white/[0.05] px-4 py-2.5 text-xs font-medium text-zinc-200 transition-colors hover:border-white/20 hover:bg-white/10 disabled:cursor-not-allowed disabled:opacity-45"
                >
                  {isDevicePending ? (
                    <Loader2 className="h-4 w-4 animate-spin" />
                  ) : (
                    <KeyRound className="h-4 w-4 text-zinc-400" />
                  )}
                  <span>使用设备代码登录（无回调兜底）</span>
                </button>
              </div>

              {!isReady && (
                <p className="text-center text-[11px] text-amber-300/90">
                  等待 Java 侧车就绪后即可登录…
                </p>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}
