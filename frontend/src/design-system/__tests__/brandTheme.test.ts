import { describe, expect, it } from 'vitest';
import { buildBrandTheme, isBaselineAppearance, primaryForegroundForPrimary } from '../brandTheme';
import { contrastRatio } from '../colorMath';
import { readFileSync } from 'node:fs';
import { resolve } from 'node:path';
import { accentPresetList, getAccentPreset } from '../presets';
import { DEFAULT_APPEARANCE_PREFERENCES } from '../types';

// Read the real shipped CSS; Vitest's CSS handling can stub raw CSS imports.
const stylesheet = readFileSync(resolve(__dirname, '../../index.css'), 'utf8');

describe('brandTheme', () => {
  it('detects baseline appearance', () => {
    expect(isBaselineAppearance(DEFAULT_APPEARANCE_PREFERENCES)).toBe(true);
    expect(
      isBaselineAppearance({
        ...DEFAULT_APPEARANCE_PREFERENCES,
        accentPresetId: 'blue',
      }),
    ).toBe(false);
  });

  it('derives accent and sidebar surfaces from primary', () => {
    const theme = buildBrandTheme(getAccentPreset('blue').light, 'light');
    expect(theme.accent).toMatch(/^\d+/);
    expect(theme.sidebarBackground).toMatch(/^\d+/);
    expect(theme.border).toMatch(/^\d+/);
  });

  it('picks readable primary foreground from relative luminance', () => {
    expect(primaryForegroundForPrimary('217 91% 42%')).toContain('98%');
    expect(primaryForegroundForPrimary('210 40% 98%')).toContain('8%');
  });
});

describe('brand preset contrast', () => {
  for (const preset of accentPresetList) {
    for (const mode of ['light', 'dark'] as const) {
      it(`${preset.id} ${mode} text pairs meet WCAG AA`, () => {
        const theme = buildBrandTheme(preset[mode], mode);
        const pairs = [
          [theme.primary, theme.primaryForeground],
          [theme.sidebarPrimary, theme.sidebarPrimaryForeground],
          [theme.accent, theme.accentForeground],
          [theme.sidebarAccent, theme.sidebarAccentForeground],
        ];
        const selector = mode === 'light' ? ':root' : '.dark';
        const start = stylesheet.indexOf(selector + ' {');
        if (start < 0) throw new Error(`Missing CSS selector ${selector}`);
        const block = stylesheet.slice(start).split('}')[0];
        for (const surface of ['background', 'card', 'muted']) {
          const value = block.match(new RegExp('--' + surface + ':\\s*([^;]+);'))?.[1];
          if (!value) throw new Error(`Missing ${surface} in ${selector}`);
          pairs.push([theme.primary, value]);
        }
        pairs.push([theme.sidebarPrimary, theme.sidebarBackground]);
        for (const [background, foreground] of pairs) {
          expect(contrastRatio(background, foreground)).toBeGreaterThanOrEqual(4.5);
        }
      });
    }
  }
});
