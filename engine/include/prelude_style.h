// Plain render data, also used by the toolkit client without a Rust runtime.
// Palettes contain 0xRRGGBB values in the order specified by PreludeStyle1.
#pragma once
#include <stdint.h>
typedef struct PreKeyStyle {
    uint32_t enabled;
    uint32_t light[6], dark[6]; // base, key, modifier, ink, accent, onAccent
    uint32_t radius, border;
} PreKeyStyle;
