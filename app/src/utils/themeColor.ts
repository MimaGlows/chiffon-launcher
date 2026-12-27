import type { CSSProperties } from "react";

export const DEFAULT_STAGE_ACCENT = "#4F8EF7";
const HEX_COLOR_RE = /^#[0-9A-Fa-f]{6}$/;

export interface StageThemeTokens {
  accent: string;
  accentRgb: string;
  accentForeground: "#090C10" | "#F8FAFC";
  relativeLuminance: number;
  isFallback: boolean;
  cssVariables: CSSProperties;
}

export function isValidHexThemeColor(
  value: string | null | undefined,
): value is string {
  return typeof value === "string" && HEX_COLOR_RE.test(value);
}

function srgbChannelToLinear(channel255: number): number {
  const c = channel255 / 255;
  return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
}

/**
 * Computes WCAG 2.1 relative luminance for a `#RRGGBB` color.
 */
export function computeRelativeLuminance(
  r: number,
  g: number,
  b: number,
): number {
  return (
    0.2126 * srgbChannelToLinear(r) +
    0.7152 * srgbChannelToLinear(g) +
    0.0722 * srgbChannelToLinear(b)
  );
}

/**
 * Validates `theme_color` against `^#[0-9A-Fa-f]{6}$`, falling back to the
 * default stage accent when absent or malformed, and derives CSS custom
 * properties (`--stage-accent`, `--stage-accent-rgb`, `--stage-accent-fg`)
 * with contrast-safe black/white foreground ink.
 */
export function resolveStageTheme(
  rawColor: string | null | undefined,
): StageThemeTokens {
  const valid = isValidHexThemeColor(rawColor);
  const accent = valid ? rawColor.toUpperCase() : DEFAULT_STAGE_ACCENT;

  const r = parseInt(accent.slice(1, 3), 16);
  const g = parseInt(accent.slice(3, 5), 16);
  const b = parseInt(accent.slice(5, 7), 16);
  const accentRgb = `${r}, ${g}, ${b}`;

  const lum = computeRelativeLuminance(r, g, b);
  const whiteContrast = 1.05 / (lum + 0.05);
  const darkLum = computeRelativeLuminance(9, 12, 16);
  const darkContrast = (lum + 0.05) / (darkLum + 0.05);
  const accentForeground: "#090C10" | "#F8FAFC" =
    darkContrast >= whiteContrast ? "#090C10" : "#F8FAFC";

  const cssVariables = {
    "--stage-accent": accent,
    "--stage-accent-rgb": accentRgb,
    "--stage-accent-fg": accentForeground,
  } as CSSProperties;

  return {
    accent,
    accentRgb,
    accentForeground,
    relativeLuminance: lum,
    isFallback: !valid,
    cssVariables,
  };
}
