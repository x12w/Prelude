package com.shurufa.ime;

import android.os.Bundle;
import android.os.Debug;
import android.os.SystemClock;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.Set;

/** Stress snapshot ownership on ART without a user profile or a running keyboard. */
final class IndexSwitchTest {
    private static final int SWAPS = 25;

    private static Set<?> tickets() throws Exception {
        Field registry = Class.forName("com.shurufa.ime.RustDecoder$Ticket").getDeclaredField("LIVE");
        registry.setAccessible(true);
        return (Set<?>)registry.get(null);
    }

    private static void await(Set<?> live, int expected) {
        // Collection and the reference queue run asynchronously. Only sample
        // after the method holding the previous snapshot has returned.
        String start = Debug.getRuntimeStat("art.gc.gc-count");
        long end = SystemClock.elapsedRealtime() + 10000;
        while (live.size() > expected && SystemClock.elapsedRealtime() < end) {
            Runtime.getRuntime().gc();
            System.runFinalization();
            SystemClock.sleep(100);
        }
        if (live.size() != expected)
            throw new AssertionError("Index cleanup pending " + live.size() + ", expected " + expected
                    + ", GC " + start + " to " + Debug.getRuntimeStat("art.gc.gc-count"));
    }

    private static void verify(ExactWords index) {
        if (index.lookup("lu'24", true).isEmpty()) throw new AssertionError("Lost snapshot");
    }

    private static void swap(Engine engine, byte[] bytes) throws Exception {
        ExactWords previous = DeviceBenchmark.currentIndex(engine);
        engine.loadExact(new ByteArrayInputStream(bytes));
        ExactWords next = DeviceBenchmark.currentIndex(engine);
        if (previous == next) throw new AssertionError("Snapshot not replaced");
        verify(previous);
        verify(next);
    }

    private static void rejectCorruption(Engine engine, byte[] bytes) throws Exception {
        ExactWords previous = DeviceBenchmark.currentIndex(engine);
        bytes[bytes.length-1] ^= 1;
        try {
            engine.loadExact(new ByteArrayInputStream(bytes));
            throw new AssertionError("Corrupt index accepted");
        } catch (IOException expected) {
            if (previous != DeviceBenchmark.currentIndex(engine))
                throw new AssertionError("Corrupt index displaced active snapshot");
            verify(previous);
        } finally {
            bytes[bytes.length-1] ^= 1;
        }
    }

    static void run(byte[] bytes, Bundle result) throws Exception {
        Engine engine = new Engine();
        engine.loadExact(new ByteArrayInputStream(bytes));
        String name = DeviceBenchmark.decoderName(engine);
        if (!"RustDecoder".equals(name)) throw new AssertionError("Rust decoder required");
        Set<?> live = tickets();
        rejectCorruption(engine, bytes);
        int peak = live.size();
        for (int i = 0; i < SWAPS; ++i) {
            swap(engine, bytes);
            peak = Math.max(peak, live.size());
        }
        result.putInt("before-collection", live.size());
        result.putString("gc-before", Debug.getRuntimeStat("art.gc.gc-count"));
        await(live, 1);
        verify(DeviceBenchmark.currentIndex(engine));
        result.putInt("active", live.size());
        engine.loadExact(null);
        await(live, 0);
        result.putString("gc-after", Debug.getRuntimeStat("art.gc.gc-count"));
        result.putInt("remaining", live.size());
        result.putInt("peak-observed", peak);
        result.putInt("swaps", SWAPS);
        result.putInt("index-bytes", bytes.length);
        result.putString("decoder", name);
    }
}
