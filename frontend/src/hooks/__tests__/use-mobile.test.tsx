// Should read the rules before creating/updating the test files
import { describe, it, expect, afterEach, vi } from 'vitest';
import { renderHook, act } from '@testing-library/react';
import { useIsMobile } from '../use-mobile';

function mockViewport(initialWidth: number) {
  let width = initialWidth;
  let onChange: (() => void) | undefined;
  const removeEventListener = vi.fn();
  const matchMedia = vi.fn((query: string) => ({
    get matches() { return width >= 768; },
    media: query,
    addEventListener: vi.fn((event: string, callback: () => void) => {
      if (event === 'change') onChange = callback;
    }),
    removeEventListener,
  }));
  vi.stubGlobal('matchMedia', matchMedia);
  return {
    matchMedia,
    removeEventListener,
    resize(nextWidth: number) {
      width = nextWidth;
      onChange?.();
    },
  };
}

describe('useIsMobile Hook', () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it('[Happy] matches mobile width and uses the same breakpoint as Tailwind md', () => {
    const viewport = mockViewport(500);
    const { result } = renderHook(() => useIsMobile());
    expect(result.current).toBe(true);
    expect(viewport.matchMedia).toHaveBeenCalledWith('(min-width: 768px)');
  });

  it('[Negative] reports desktop at the exact 768px breakpoint', () => {
    mockViewport(768);
    const { result } = renderHook(() => useIsMobile());
    expect(result.current).toBe(false);
  });

  it('[Edge] fractional width does not strand the mobile trigger and drawer', () => {
    const viewport = mockViewport(767.5);
    const closeDrawer = vi.fn();
    const { result, unmount } = renderHook(() => useIsMobile(closeDrawer));
    expect(result.current).toBe(true);
    expect(closeDrawer).not.toHaveBeenCalled();

    act(() => viewport.resize(768));
    expect(result.current).toBe(false);
    expect(closeDrawer).toHaveBeenCalledOnce();

    act(() => viewport.resize(767.5));
    expect(result.current).toBe(true);
    expect(closeDrawer).toHaveBeenCalledOnce();

    unmount();
    expect(viewport.removeEventListener).toHaveBeenCalledWith('change', expect.any(Function));
  });
});
