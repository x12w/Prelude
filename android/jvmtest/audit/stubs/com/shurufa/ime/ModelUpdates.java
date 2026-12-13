package com.shurufa.ime;

import android.content.Context;

/** 审计桩：不联网，始终用内置模型 */
final class ModelUpdates {
    static final int BUILTIN_VERSION = 1, BUILTIN_BASELINE = 0;
    static byte[][] open(Context c) { WordPack.modelBaseline = BUILTIN_BASELINE; return null; }
}
