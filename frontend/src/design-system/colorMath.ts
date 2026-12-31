export type HslComponents = {
  h: number;
  s: number;
  l: number;
};

const HSL_COMPONENTS_PATTERN =
  /^(-?\d+(?:\.\d+)?)\s+(-?\d+(?:\.\d+)?)%\s+(-?\d+(?:\.\d+)?)%$/;

function clamp(value: number, min: number, max: number): number {
  return Math.min(max, Math.max(min, value));
}

export function parseHslComponents(value: string): HslComponents {
  const trimmed = value.trim();
  const match = trimmed.match(HSL_COMPONENTS_PATTERN);
  if (!match) {
    throw new Error(`Invalid HSL components: "${value}"`);
  }
  return {
    h: Number(match[1]),
    s: Number(match[2]),
    l: Number(match[3]),
  };
}

export function formatHslComponents({ h, s, l }: HslComponents): string {
  const hue = ((h % 360) + 360) % 360;
  const saturation = clamp(Math.round(s * 10) / 10, 0, 100);
  const lightness = clamp(Math.round(l * 10) / 10, 0, 100);
  return `${hue} ${saturation}% ${lightness}%`;
}

/** WCAG 2.2 sRGB relative luminance for opaque HSL colors. */
export function relativeLuminance(color: string): number {
  const { h, s, l } = parseHslComponents(color);
  const hue = ((h % 360) + 360) % 360;
  const saturation = clamp(s / 100, 0, 1);
  const lightness = clamp(l / 100, 0, 1);
  const amplitude = saturation * Math.min(lightness, 1 - lightness);
  const channel = (offset: number) => {
    const k = (offset + hue / 30) % 12;
    const srgb = lightness - amplitude * Math.max(-1, Math.min(k - 3, 9 - k, 1));
    return srgb <= 0.04045 ? srgb / 12.92 : ((srgb + 0.055) / 1.055) ** 2.4;
  };
  return 0.2126 * channel(0) + 0.7152 * channel(8) + 0.0722 * channel(4);
}

export const NORMAL_TEXT_MIN_CONTRAST = 4.5;

export function contrastRatio(first: string, second: string): number {
  const a = relativeLuminance(first);
  const b = relativeLuminance(second);
  return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
}

/** Prefer brand ink when readable; black/white guarantee AA on opaque sRGB surfaces. */
export function selectReadableForeground(
  background: string,
  preferred: readonly string[],
): string {
  const candidates = [...preferred].sort(
    (a, b) => contrastRatio(background, b) - contrastRatio(background, a),
  );
  const readable = candidates.find(
    (color) => contrastRatio(background, color) >= NORMAL_TEXT_MIN_CONTRAST,
  );
  if (readable) return readable;

  const black = '0 0% 0%';
  const white = '0 0% 100%';
  return contrastRatio(background, black) >= contrastRatio(background, white) ? black : white;
}

export type ColorMode = 'light' | 'dark';

export function resolveColorMode(): ColorMode {
  if (typeof document === 'undefined') return 'light';
  return document.documentElement.classList.contains('dark') ? 'dark' : 'light';
}
