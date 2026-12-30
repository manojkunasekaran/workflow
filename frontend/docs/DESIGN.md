# Design system

Reference for tokens, appearance, and UI conventions.

## Theme & appearance

- **Color mode:** `themeMode` on user appearance (`light` | `dark` | `system`). Applied on `<html>` by `applyThemeModeToDocument`.
- **Brand accent:** Curated presets in `src/design-system/presets/`. Derived chrome/sidebar tokens via `buildBrandTheme` (no per-user hue/intensity).
- **Density:** `comfortable` | `compact` — CSS variables on `:root`, overridden on `html.density-compact`. Used by `components/ui/*` and `layouts/*`.
- **Apply path:** `AppearanceProvider` loads `GET /users/me/appearance` and org policy from `GET /settings/org-appearance`, then `applyAppearance` + theme classes.
- **Persistence:** Server only (`PATCH /users/me/appearance`). No localStorage appearance keys.

## APIs

| Endpoint | Purpose |
|----------|---------|
| `GET/PATCH /rest/users/me/appearance` | User theme, accent, density, radius |
| `GET /rest/settings/org-appearance` | Org accent, logo, lock (read) |
| `PUT /rest/admin/settings/org-appearance` | Org branding (admin path) |

## Tokens

Semantic colors: `success`, `warning`, `info`, `danger`, `primary`, sidebar tokens in `src/index.css`. Features use semantic Tailwind classes only (enforced by `scripts/check-feature-colors.sh`).

## Studio

Workflow canvas uses `--canvas-*` and studio-specific styles; org/user appearance does not recolor nodes or edges.

### Contrast contract

Normal text on opaque surfaces targets WCAG 2.2 AA (4.5:1). Brand foreground
selection uses sRGB relative luminance in `colorMath.ts`, preferring readable
brand ink and falling back to black/white. The primary and sidebar fill are
evaluated independently. Curated presets and semantic status colors are tested
in both themes against their intended opaque surfaces. When styling a status,
use `text-{status}` on neutral or matching muted backgrounds, and
`text-{status}-foreground` on a solid `bg-{status}` fill. Check rendered
contrast separately for translucent backgrounds, hover overlays and gradients;
token tests alone are not a full accessibility or visual sign-off.

Native date, datetime-local and time inputs use the active document theme's
`color-scheme` for browser-provided picker affordances. This intentionally
does not change the scheme of other native controls or the document globally.
The audit browser regression checks both date fields as the system theme changes.
