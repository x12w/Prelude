#pragma once

namespace prelude {
struct Extent {
    int width, height;
};

// A short mode indicator may grow horizontally without adding a row.
// Wayland retains the original slide offset until the next positioning.
// Leave an ordinary candidate list mapped while its text changes.
constexpr bool reanchorPopup(Extent previous, Extent panel, bool indicator) {
    return panel.height > previous.height ||
           (indicator && (panel.width != previous.width || panel.height != previous.height));
}

// Wayland clients do not know the editor's global position. When neither
// vertical direction is guaranteed to fit, let a narrow list open beside
// the caret. The compositor can flip it left or slide it along the edge.
// All sizes are in logical pixels, including at fractional output scales.
constexpr bool besideCaret(Extent panel, Extent caret, Extent work) {
    return work.height > 0 && panel.width > 0 && panel.height > 0 &&
           panel.height > (work.height - caret.height) / 2 &&
           panel.width <= (work.width - caret.width) / 2;
}
} // namespace prelude
