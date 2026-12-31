# Aato Long-Term Android Automation Memory
- Normalized coordinates run 0..1000 on both axes (`0,0` top-left to `1000,1000` bottom-right).
- `phone scroll down` moves content upward (revealing lower items); `phone swipe up` is the equivalent finger gesture.
- Horizontal carousels require targeting a ref inside the carousel (`phone scroll @ref right` or `phone swipe @ref left`) so outer vertical feeds do not hijack the gesture.
- Pure Canvas controls have zero accessibility nodes; take `phone screenshot` once and tap visual normalized `0..1000` coordinates directly.
- Auto-hiding overlays (PiP, video controls) close in one chained command (`phone tap @ePip && phone wait 350 && phone tap_text "Close" --snap`), or by dragging PiP to bottom-center (`500 920`).
