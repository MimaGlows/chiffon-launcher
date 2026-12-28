import type { RpcError, ServerStatusOfflineReason } from "../types/ipc";

export type ErrorSeverity = "info" | "warning" | "error" | "security";

export interface ErrorMessageDescriptor {
  title: string;
  guidance: string;
  severity: ErrorSeverity;
}

export interface ResolvedErrorMessage extends ErrorMessageDescriptor {
  code: string;
  retryable: boolean;
  isSecurity: boolean;
  rawMessage: string;
}

export const SECURITY_ERROR_CODES = new Set<string>([
  "SIGNATURE_INVALID",
  "STAGE_REPLAY_DETECTED",
  "PACK_ID_MISMATCH",
]);

export function isSecurityErrorCode(code: string | null | undefined): boolean {
  return Boolean(code && SECURITY_ERROR_CODES.has(code));
}

const ERROR_CATALOG: Record<string, ErrorMessageDescriptor> = {
  // JSON-RPC 2.0 protocol codes
  PARSE_ERROR: {
    title: "IPC 消息解析失败",
    guidance: "侧车收到了格式错误的请求，请尝试重试或重启侧车。",
    severity: "error",
  },
  INVALID_REQUEST: {
    title: "无效的 IPC 请求",
    guidance: "请求结构不符合协议规范，请查看诊断日志了解详情。",
    severity: "error",
  },
  METHOD_NOT_FOUND: {
    title: "侧车不支持此操作",
    guidance: "前端与侧车版本可能不一致，请检查启动器安装完整性。",
    severity: "error",
  },
  INVALID_PARAMS: {
    title: "参数格式无效",
    guidance: "请检查输入的地址、公钥或选项参数后重新提交。",
    severity: "warning",
  },
  INTERNAL_ERROR: {
    title: "侧车内部异常",
    guidance: "后台执行时发生未预期错误，请查看诊断日志或重启侧车。",
    severity: "error",
  },

  // M1.2 Source management & trust verification
  INVALID_URL: {
    title: "URL 地址不合法或不受信任",
    guidance: "仅允许使用 https:// 地址（或本地回环开发地址），且禁止包含 userinfo@。",
    severity: "warning",
  },
  INVALID_STAGE_ID: {
    title: "舞台 ID 不符合规范",
    guidance: "舞台 ID 须为小写字母、数字、连字符或下划线，且不得使用系统保留名称。",
    severity: "warning",
  },
  NETWORK_ERROR: {
    title: "网络连接失败",
    guidance: "无法连接远端更新源，请检查网络、代理或服务器状态后重试。",
    severity: "warning",
  },
  MANIFEST_INVALID: {
    title: "发布清单格式无效",
    guidance: "远端 release.json 缺少必要字段或格式损坏，请联系服主核查发布产物。",
    severity: "error",
  },
  SIGNATURE_INVALID: {
    title: "Ed25519 数字签名校验失败",
    guidance: "远端内容与本地信任公钥不匹配或缺少 .sig 签名文件，存在篡改或劫持风险，已拒绝应用。",
    severity: "security",
  },
  TRUST_FINGERPRINT_MISMATCH: {
    title: "公钥指纹校验不一致",
    guidance: "再次拉取时验证得到的公钥指纹与预览阶段不符，请重新探测并核对服主官方指纹。",
    severity: "security",
  },
  KEY_ROTATION_REQUIRES_CONFIRM: {
    title: "检测到签名公钥轮换",
    guidance: "此服务器更换了签名密钥，请通过独立渠道向服主核实新指纹并勾选显式确认。",
    severity: "warning",
  },
  STAGE_ALREADY_EXISTS: {
    title: "舞台 ID 已被占用",
    guidance: "请更换一个未使用的本地舞台 ID，或先移除冲突的旧订阅源。",
    severity: "warning",
  },
  STAGE_NOT_FOUND: {
    title: "未找到目标舞台",
    guidance: "该服务器源可能已被移除，请刷新状态后重试。",
    severity: "warning",
  },
  IO_ERROR: {
    title: "本地磁盘读写失败",
    guidance: "请检查数据目录权限、磁盘空间及杀毒软件拦截情况，并查看诊断日志。",
    severity: "error",
  },

  // M1.3 / M1.4 Sync & concurrency
  TASK_NOT_FOUND: {
    title: "同步任务已结束或不存在",
    guidance: "该任务可能已完成或被取消，状态将在刷新后自动同步。",
    severity: "info",
  },
  STAGE_BUSY: {
    title: "该舞台正在同步中",
    guidance: "同一服务器源一次只能运行一个同步任务，请等待当前任务完成或取消后再操作。",
    severity: "warning",
  },
  SYNC_CONCURRENCY_LIMIT: {
    title: "全局同步队列已满",
    guidance: "排队任务数已达上限，请等待部分任务完成或取消闲置任务后重试。",
    severity: "warning",
  },
  PLAN_STALE: {
    title: "远端整合包已发布新版本",
    guidance: "当前演练结果已过期，请点击「重新演练」获取最新变更清单后再同步。",
    severity: "warning",
  },
  OPTIONAL_SELECTION_REQUIRED: {
    title: "需先确认可选包配置",
    guidance: "该整合包包含尚未确认的可选内容组，请打开「演练与可选包」完成勾选。",
    severity: "info",
  },
  INVALID_OPTIONAL_SELECTION: {
    title: "可选包参数无效",
    guidance: "包含无效的可选内容组 ID，请重新演练后再次保存选项。",
    severity: "warning",
  },
  SYNC_FAILED: {
    title: "整合包同步失败",
    guidance: "文件下载、校验或提交未完成，已自动保护原有实例目录，请检查网络后重试。",
    severity: "error",
  },
  PACK_ID_MISMATCH: {
    title: "整合包身份标识不匹配",
    guidance: "远端签名清单声明的 pack_id 与本地信任锚点不一致，已阻止潜在跨源替换攻击。",
    severity: "security",
  },
  SHUTTING_DOWN: {
    title: "侧车正在优雅退出",
    guidance: "启动器正在结束后台任务，暂不接受新请求。",
    severity: "info",
  },

  // M2.1 Stage protocol & asset validation
  STAGE_MANIFEST_INVALID: {
    title: "舞台清单格式不符合规范",
    guidance: "远端 stage.json 超出 5 槽位契约、地址不合法或字段损坏，请联系服主检查。",
    severity: "warning",
  },
  STAGE_REPLAY_DETECTED: {
    title: "检测到舞台清单防重放告警",
    guidance: "远端 stage.json 版本号回退或同版本号内容被篡改，已拦截此次更新。",
    severity: "security",
  },
  STAGE_ASSET_INVALID: {
    title: "舞台图片资源未通过安全校验",
    guidance: "仅支持静态 PNG / JPEG / WebP 位图（1–8192px），不支持 SVG、GIF 或动图。",
    severity: "warning",
  },
  STAGE_ASSET_TOO_LARGE: {
    title: "舞台图片体积超出限制",
    guidance: "徽标上限 2 MB、背景图单张上限 10 MB，请联系服主压缩资源。",
    severity: "warning",
  },
  STAGE_ASSET_HASH_MISMATCH: {
    title: "舞台资源哈希校验失败",
    guidance: "下载或本地缓存的图片 SHA-256 与签名清单不一致，请重试拉取或查看诊断日志。",
    severity: "security",
  },

  // M2.3 Server status SLP & anti-abuse
  RATE_LIMITED: {
    title: "服务器状态刷新过于频繁",
    guidance: "手动刷新有 5 秒冷却保护，请稍候片刻再试。",
    severity: "info",
  },
  INVALID_SERVER_ADDRESS: {
    title: "服务器地址无效",
    guidance: "舞台清单中的 server_address 格式不合法或包含禁用地址。",
    severity: "warning",
  },

  // Rust supervisor & frontend wrapper errors
  SIDECAR_CRASHED: {
    title: "Java 侧车意外退出",
    guidance: "后台进程已中止，系统将尝试自动恢复；若多次失败请手动重启侧车或查看日志。",
    severity: "error",
  },
  SIDECAR_NOT_READY: {
    title: "Java 侧车尚未就绪",
    guidance: "后台进程正在启动或重启中，请稍候就绪后再试。",
    severity: "warning",
  },
  METHOD_NOT_ALLOWED: {
    title: "操作被安全策略拦截",
    guidance: "该内部接口不允许从界面直接调用。",
    severity: "error",
  },
  RPC_TIMEOUT: {
    title: "侧车响应超时",
    guidance: "后台操作耗时超出上限，请检查网络连接或查看诊断日志后重试。",
    severity: "warning",
  },
  SIDECAR_IO_ERROR: {
    title: "侧车通信管道异常",
    guidance: "外壳与侧车之间的数据传输失败，请尝试重启侧车。",
    severity: "error",
  },
  CLIENT_ERROR: {
    title: "界面调用发生异常",
    guidance: "请重试或查看诊断日志获取更多信息。",
    severity: "error",
  },
};

export function resolveErrorMessage(error: RpcError): ResolvedErrorMessage {
  const entry = ERROR_CATALOG[error.code] ?? {
    title: `操作失败 (${error.code})`,
    guidance: "请查看诊断日志了解详细错误上下文。",
    severity: "error" as const,
  };
  return {
    ...entry,
    code: error.code,
    retryable: Boolean(error.retryable),
    isSecurity: isSecurityErrorCode(error.code),
    rawMessage: error.message,
  };
}

const OFFLINE_REASON_ZH: Record<string, string> = {
  TIMEOUT: "连接超时（服务器未在限定时间内响应）",
  CONNECTION_REFUSED: "连接被拒绝（服务器可能未启动或端口未开放）",
  DNS_FAILED: "域名解析失败（无法解析服务器主机名）",
  RESPONSE_TOO_LARGE: "服务器状态响应超出 512 KB 安全上限",
  INVALID_RESPONSE: "服务器返回了无效的 Minecraft SLP 协议数据",
  NETWORK_ERROR: "网络通信异常（无法到达目标主机）",
};

export function formatOfflineReasonZh(
  reason: ServerStatusOfflineReason | null | undefined,
): string {
  if (!reason) return "无法连接到服务器";
  return OFFLINE_REASON_ZH[reason] ?? `连接异常 (${reason})`;
}
