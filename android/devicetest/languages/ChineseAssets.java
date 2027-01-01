package com.shurufa.ime;

import android.os.SystemClock;

/** Keep cold decoder startup separate from the deadline for the action being tested. */
final class ChineseAssets {
    private ChineseAssets() {}

    static long awaitDecoder() {
        return awaitReady(false);
    }

    static void awaitHandwriting() {
        awaitReady(true);
    }

    private static long awaitReady(boolean ink) {
        long start=SystemClock.uptimeMillis();
        while (!(ink ? ShapeResources.hasHandwriting() : DecoderResources.chineseReady())) {
            if (SystemClock.uptimeMillis()-start>=30000)
                throw new AssertionError(ink ? "handwriting model did not load" : "Chinese decoder did not load");
            SystemClock.sleep(40);
        }
        return SystemClock.uptimeMillis()-start;
    }
}
