import { useEffect, useState } from "react";
import { toAssetSrc } from "../lib/tauriApi";
import { getStageInitials } from "../utils/format";
import { resolveStageTheme } from "../utils/themeColor";

interface StageLogoProps {
  localPath: string | null | undefined;
  name: string;
  themeColor?: string | null;
  size?: "sm" | "lg";
  className?: string;
}

export function StageLogo({
  localPath,
  name,
  themeColor,
  size = "sm",
  className = "",
}: StageLogoProps) {
  const src = toAssetSrc(localPath);
  const [failedSrc, setFailedSrc] = useState<string | null>(null);

  useEffect(() => {
    setFailedSrc(null);
  }, [src]);

  const theme = resolveStageTheme(themeColor);
  const initials = getStageInitials(name);
  const sizeClass =
    size === "lg"
      ? "h-14 w-14 rounded-xl text-lg"
      : "h-9 w-9 rounded-lg text-xs";

  if (src && failedSrc !== src) {
    return (
      <div
        className={`relative shrink-0 overflow-hidden border border-white/15 bg-black/40 ${sizeClass} ${className}`}
      >
        <img
          src={src}
          alt={name}
          draggable={false}
          decoding="async"
          onError={() => setFailedSrc(src)}
          className="h-full w-full object-cover"
        />
      </div>
    );
  }

  return (
    <div
      className={`relative shrink-0 flex items-center justify-center font-semibold tracking-wider border ${sizeClass} ${className}`}
      style={{
        backgroundColor: `rgba(${theme.accentRgb}, 0.16)`,
        borderColor: `rgba(${theme.accentRgb}, 0.36)`,
        color: theme.accent,
      }}
      aria-label={name}
    >
      {initials}
    </div>
  );
}
