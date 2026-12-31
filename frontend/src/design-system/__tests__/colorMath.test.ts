import { describe, expect, it } from 'vitest';
import { formatHslComponents, parseHslComponents, resolveColorMode, relativeLuminance, contrastRatio, selectReadableForeground } from '../colorMath';

describe('colorMath', () => {
  it('parses and formats HSL components', () => {
    const parsed = parseHslComponents('220 13% 18%');
    expect(parsed).toEqual({ h: 220, s: 13, l: 18 });
    expect(formatHslComponents(parsed)).toBe('220 13% 18%');
  });

  it('wraps hue in formatHslComponents', () => {
    expect(formatHslComponents({ h: 370, s: 50, l: 50 })).toBe('10 50% 50%');
  });

  it('resolves color mode from document', () => {
    document.documentElement.classList.remove('dark');
    expect(resolveColorMode()).toBe('light');
    document.documentElement.classList.add('dark');
    expect(resolveColorMode()).toBe('dark');
    document.documentElement.classList.remove('dark');
  });
});

describe('WCAG contrast', () => {
  it('matches reference black, white, gray and sRGB primary luminance', () => {
    expect(relativeLuminance('0 0% 0%')).toBe(0);
    expect(relativeLuminance('0 0% 100%')).toBeCloseTo(1);
    expect(relativeLuminance('0 0% 50%')).toBeCloseTo(0.214041, 5);
    expect(relativeLuminance('0 100% 50%')).toBeCloseTo(0.2126);
    expect(relativeLuminance('120 100% 50%')).toBeCloseTo(0.7152);
    expect(relativeLuminance('240 100% 50%')).toBeCloseTo(0.0722);
    expect(contrastRatio('0 0% 0%', '0 0% 100%')).toBeCloseTo(21);
  });

  it('falls back when preferred ink is insufficient', () => {
    const background = '0 0% 46.5%';
    const foreground = selectReadableForeground(background, ['0 0% 30%', '0 0% 60%']);
    expect(contrastRatio(background, foreground)).toBeGreaterThanOrEqual(4.5);
  });
});
