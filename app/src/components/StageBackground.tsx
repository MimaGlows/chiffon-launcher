import { AnimatePresence, motion, useReducedMotion } from "motion/react";
import { useEffect, useMemo, useState } from "react";
import { toAssetSrc } from "../lib/tauriApi";
import type { StageAsset } from "../types/ipc";

interface StageBackgroundProps {
  stageId: string;
  backgrounds: StageAsset[];
  intervalMs: number;
  accentRgb: string;
}

export function StageBackground({
  stageId,
  backgrounds,
  intervalMs,
  accentRgb,
}: StageBackgroundProps) {
  const prefersReducedMotion = useReducedMotion();
  const [failedSrcs, setFailedSrcs] = useState<Record<string, boolean>>({});
  const [activeIdx, setActiveIdx] = useState(0);

  const validSrcs = useMemo(() => {
    const out: string[] = [];
    for (const bg of backgrounds) {
      const src = toAssetSrc(bg.local_path);
      if (src && !failedSrcs[src]) {
        out.push(src);
      }
    }
    return out;
  }, [backgrounds, failedSrcs]);

  // Reset slide index and error set when switching stage or background list changes
  useEffect(() => {
    setActiveIdx(0);
    setFailedSrcs({});
  }, [stageId, backgrounds]);

  const safeIdx = validSrcs.length > 0 ? activeIdx % validSrcs.length : 0;
  const currentSrc = validSrcs[safeIdx] ?? null;

  useEffect(() => {
    if (prefersReducedMotion || validSrcs.length <= 1) {
      return;
    }
    const clampedMs = Math.min(60000, Math.max(3000, intervalMs || 8000));
    const timer = window.setInterval(() => {
      setActiveIdx((prev) => (prev + 1) % validSrcs.length);
    }, clampedMs);
    return () => window.clearInterval(timer);
  }, [validSrcs.length, intervalMs, prefersReducedMotion]);

  return (
    <div
      className="pointer-events-none absolute inset-0 overflow-hidden bg-[#090C11]"
      aria-hidden="true"
    >
      {/* Atmospheric accent radial backdrop (always present as base & fallback) */}
      <div
        className="absolute inset-0"
        style={{
          backgroundImage: `radial-gradient(ellipse 75% 65% at 82% 18%, rgba(${accentRgb}, 0.22), transparent 65%), radial-gradient(ellipse 55% 50% at 15% 85%, rgba(${accentRgb}, 0.10), transparent 70%)`,
        }}
      />

      {/* Verified local raster background slideshow — animates ONLY opacity and subtle scale */}
      {currentSrc && (
        <AnimatePresence mode="sync" initial={false}>
          <motion.img
            key={currentSrc}
            src={currentSrc}
            alt=""
            draggable={false}
            decoding="async"
            onError={() =>
              setFailedSrcs((prev) => ({ ...prev, [currentSrc]: true }))
            }
            initial={
              prefersReducedMotion
                ? { opacity: 1, scale: 1 }
                : { opacity: 0, scale: 1.035 }
            }
            animate={{ opacity: 0.72, scale: 1 }}
            exit={
              prefersReducedMotion
                ? { opacity: 0 }
                : { opacity: 0, scale: 1.015 }
            }
            transition={
              prefersReducedMotion
                ? { duration: 0 }
                : { duration: 0.9, ease: "easeOut" }
            }
            className="absolute inset-0 h-full w-full object-cover will-change-transform"
          />
        </AnimatePresence>
      )}

      {/* Static dark gradient scrims for crisp readability (no animated backdrop-filter) */}
      <div className="absolute inset-0 bg-gradient-to-t from-[#090C11] via-[#090C11]/70 to-[#090C11]/35" />
      <div className="absolute inset-0 bg-gradient-to-r from-[#090C11]/90 via-[#090C11]/45 to-transparent" />
    </div>
  );
}
