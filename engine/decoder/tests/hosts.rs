//! Public learning and reading contracts with no product resources.
use shurufa_decoder::learning::{selection_weight, valid_reading, MONTH_SECONDS};

#[test]
fn confirmed_selections_preserve_word_boundaries() {
    for reading in ["yu yin hua bu", "yu yin/hua bu", "yu/yin/hua/bu"] {
        assert!(valid_reading("语音画布", reading), "{reading}");
    }
    for reading in [
        "yu yin/hua",
        "yu yin hhua bu",
        "yu yin//hua bu",
        "yu yin/ hua bu",
        "yu yin hua bu/",
    ] {
        assert!(!valid_reading("语音画布", reading), "{reading}");
    }
}

#[test]
fn confirmed_weights_preserve_the_profile_scale_and_pending_sentinel() {
    for count in [1, 2, 7, 64, 511, 512, 65_535, u32::MAX] {
        for age in [
            0,
            1,
            86_400,
            MONTH_SECONDS - 1,
            MONTH_SECONDS,
            14 * MONTH_SECONDS,
            u64::MAX,
        ] {
            // The previous desktop profile rounded log counts after decay.
            let base = (1.0 + f64::from(count)).log2() * 256.0;
            let expected = base * (-(age as f64) / (30.0 * 86_400.0)).exp2();
            assert_eq!(
                selection_weight(count, age),
                expected.round().clamp(1., 8192.) as u16
            );
        }
    }
    assert_eq!(selection_weight(1, MONTH_SECONDS), 128);
    assert_eq!(selection_weight(1, u64::MAX), 1);
}
