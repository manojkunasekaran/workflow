# Canvas control accessibility

Design and execution canvases share a named group of native icon buttons, compact 36px desktop targets and 44px coarse-pointer targets. Semantic foreground, border and focus colors improve keyboard visibility; focus does not depend on hover or tooltip. The control panel wraps within canvas width rather than extending beyond narrow split panels. Existing zoom, fit, tidy, history and read-only behavior is unchanged. The tooltip is supplementary.

Synthetic browser regression exercises actual design and execution routes in light/dark media, focus-visible keyboard zoom, constrained canvas wrap, emulated coarse-pointer 44px touch targets, and absence of editing actions on execution canvas. No live API/provider is contacted. These checks are scoped, not WCAG or whole-device certification.
