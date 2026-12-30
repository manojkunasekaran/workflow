import { describe, expect, it } from 'vitest';
import stylesheet from '../../index.css?raw';
import { contrastRatio } from '../colorMath';

describe('shipped semantic token contrast', () => {
  for (const selector of [':root', '.dark']) {
    const block = stylesheet.slice(stylesheet.indexOf(selector + ' {')).split('}')[0];
    const token = (name: string) => {
      const value = block.match(new RegExp('--' + name + ':\\s*([^;]+);'))?.[1];
      if (!value) throw new Error(`Missing ${name} in ${selector}`);
      return value;
    };
    for (const status of ['success', 'warning', 'info', 'danger', 'destructive']) {
      it(`${selector} ${status} fill and status text meet WCAG AA`, () => {
        const surfaces = ['background', 'card', ...(status === 'destructive' ? [] : [status + '-muted'])];
        for (const surface of surfaces) {
          expect(contrastRatio(token(status), token(surface))).toBeGreaterThanOrEqual(4.5);
        }
        expect(contrastRatio(token(status), token(status + '-foreground'))).toBeGreaterThanOrEqual(4.5);
      });
    }
  }
});
