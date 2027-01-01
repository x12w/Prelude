package com.shurufa.ime;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Host check. Use exactly the loader compiled into the app, on the final ZIP entries.
 * The content checks need only java.base and always run. The copy limit is an
 * extra regression check for JVMs with a usable allocation counter. */
public final class VerifyAssets {
    private static final int HEADER = 13;
    // Taking the bytes of a decoded asset may cost wrappers, never another copy.
    private static final long SPARE = 128 << 10;

    /** Bytes allocated by this thread. The counter is a vendor extension in an
     * optional module, so look it up at run time. */
    private static final class Allocations {
        static Object sink; // keeps the trial arrays from being optimized away
        private final MethodHandle counter;

        private Allocations(MethodHandle counter) { this.counter = counter; }

        long now() {
            try { return (long)counter.invokeExact(); }
            catch (Throwable e) { throw new AssertionError("allocation counter failed", e); }
        }

        static Allocations find() throws Unavailable {
            Allocations found;
            try {
                Class<?> type = Class.forName("com.sun.management.ThreadMXBean");
                Object bean = Class.forName("java.lang.management.ManagementFactory")
                        .getMethod("getThreadMXBean").invoke(null);
                if (!type.isInstance(bean)) throw new Unavailable("not implemented by this JVM");
                if (!(boolean)type.getMethod("isThreadAllocatedMemorySupported").invoke(bean))
                    throw new Unavailable("not supported by this JVM");
                if (!(boolean)type.getMethod("isThreadAllocatedMemoryEnabled").invoke(bean))
                    throw new Unavailable("disabled in this JVM");
                MethodHandle read = MethodHandles.publicLookup().findVirtual(type, "getThreadAllocatedBytes",
                        MethodType.methodType(long.class, long.class));
                found = new Allocations(MethodHandles.insertArguments(read, 0, bean, Thread.currentThread().getId()));
            } catch (ReflectiveOperationException | LinkageError | UnsupportedOperationException | SecurityException e) {
                throw new Unavailable(e.toString());
            }
            // Some counters advance only per allocation buffer, too coarse for SPARE.
            found.now();
            for (int size : new int[]{1 << 10, 1 << 20}) {
                long start = found.now();
                sink = new byte[size];
                long used = found.now() - start;
                sink = null;
                if (start < 0 || used < size || used > size + SPARE)
                    throw new Unavailable("imprecise, " + used + " bytes counted for " + size);
            }
            return found;
        }
    }

    private static final class Unavailable extends Exception {
        Unavailable(String reason) { super(reason); }
    }

    /** An asset stream with short reads, an optional I/O failure and visible closing. */
    private static final class Source extends ByteArrayInputStream {
        private final int step, failAt;
        boolean closed;

        Source(byte[] data) { this(data, Integer.MAX_VALUE, Integer.MAX_VALUE); }
        Source(byte[] data, int step, int failAt) {
            super(data);
            this.step = step;
            this.failAt = failAt;
        }

        @Override public synchronized int read() {
            if (pos >= failAt) throw new Failure();
            return super.read();
        }
        @Override public synchronized int read(byte[] out, int from, int length) {
            if (pos >= failAt) throw new Failure();
            return super.read(out, from, Math.min(length, Math.min(step, failAt - pos)));
        }
        @Override public void close() { closed = true; }
    }

    // ByteArrayInputStream.read cannot declare IOException. The adapter below
    // turns this into the checked error an AssetManager stream would raise.
    private static final class Failure extends RuntimeException {}

    private static InputStream failing(Source source) {
        return new InputStream() {
            @Override public int read() throws IOException {
                try { return source.read(); }
                catch (Failure e) { throw new IOException("storage", e); }
            }
            @Override public int read(byte[] out, int from, int length) throws IOException {
                try { return source.read(out, from, length); }
                catch (Failure e) { throw new IOException("storage", e); }
            }
            @Override public void close() { source.close(); }
        };
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3) throw new IllegalArgumentException("apk assets directory + packed names");
        Path root = Paths.get(args[1]);
        Allocations memory = null;
        try {
            memory = Allocations.find();
            System.out.println("Allocation check: measuring, at most " + (SPARE >> 10) + " KiB over one decode");
        } catch (Unavailable e) {
            System.out.println("Allocation check: SKIPPED, counter unavailable (" + e.getMessage()
                    + "). Content checks still run.");
        }
        for (int i = 0; i < 4; i++) verify(Arrays.copyOf(new byte[]{'P', 'B', 'A'}, i));
        verify(new byte[]{'P', 'B', 'A', '2', 1, 2, 3});
        verify(new byte[200000]);
        try (ZipFile zip = new ZipFile(args[0])) {
            for (int i = 2; i < args.length; i++) {
                String name = args[i];
                ZipEntry entry = zip.getEntry("assets/" + name);
                if (entry == null || entry.getMethod() != ZipEntry.STORED)
                    throw new IOException("packed asset missing or recompressed: " + name);
                byte[] raw = Files.readAllBytes(root.resolve(name));
                byte[] encoded;
                try (InputStream in = zip.getInputStream(entry)) { encoded = in.readAllBytes(); }
                if (encoded.length >= raw.length || encoded[0]!='P' || encoded[1]!='B'
                        || encoded[2]!='A' || encoded[3]!='1') throw new IOException("packing skipped: " + name);
                try {
                    decoded(raw, encoded);
                    claimed(raw, encoded);
                    String cost = memory == null ? "allocation not measured" : allocated(memory, raw, encoded);
                    verify(raw);
                    if (name.equals("exact-zh.bin")) verifyCache(raw, encoded);
                    else uncached(raw, encoded);
                    rejected(encoded);
                    System.out.printf("Verified %s (%d -> %d bytes, %s)%n", name, raw.length, encoded.length, cost);
                } catch (Exception | AssertionError e) { throw new IOException("asset " + name, e); }
            }
        }
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static void same(byte[] raw, InputStream in) throws IOException {
        check(Arrays.equals(raw, in.readAllBytes()), "stream changed");
    }

    /** Both entry points on one packed asset. */
    private static void decoded(byte[] raw, byte[] encoded) throws IOException {
        Source source = new Source(encoded);
        try (InputStream in = BundledData.open(source)) {
            check(source.closed, "packed source left open");
            same(raw, in);
        }
        source = new Source(encoded);
        byte[] bytes = BundledData.bytes(source, null);
        check(source.closed, "packed source left open by bytes");
        check(Arrays.equals(raw, bytes), "bytes changed");
    }

    /** Only an unread decoded stream gives up its array, and only once. */
    private static void claimed(byte[] raw, byte[] encoded) throws IOException {
        try (InputStream in = BundledData.open(new Source(encoded))) {
            check(Arrays.equals(raw, BundledData.claim(in)), "claimed bytes changed");
            check(BundledData.claim(in) == null, "array claimed twice");
            check(in.read() == -1, "claimed stream still readable");
            in.reset();
            check(in.read() == -1 && BundledData.claim(in) == null, "claimed stream rewound");
        }
        try (InputStream in = BundledData.open(new Source(encoded))) {
            check(in.read() == (raw[0] & 255), "first byte changed");
            unclaimed(Arrays.copyOfRange(raw, 1, raw.length), in);
            check(BundledData.claim(in) == null, "finished stream claimed");
        }
    }

    /** A refused claim must not consume, replace or close anything. */
    private static void unclaimed(byte[] rest, InputStream in) throws IOException {
        check(BundledData.claim(in) == null, "stream claimed");
        same(rest, in);
    }

    /** What both entry points allocate. Returns a summary for the build log. */
    private static String allocated(Allocations memory, byte[] raw, byte[] encoded) throws IOException {
        Source source = new Source(encoded);
        long start = memory.now();
        InputStream in = BundledData.open(source);
        long open = memory.now() - start;
        in.close();

        source = new Source(encoded);
        start = memory.now();
        byte[] bytes = BundledData.bytes(source, null);
        long whole = memory.now() - start;
        check(bytes.length == raw.length && open >= raw.length, "allocation counter missed the decoded array");
        check(whole <= open + SPARE, "decoded array copied: " + open + " -> " + whole);
        return "allocated KiB: open " + (open >> 10) + ", bytes " + (whole >> 10);
    }

    /** Unpacked input passes through both entry points and stays open until closed. */
    private static void verify(byte[] plain) throws IOException {
        Source source = new Source(plain);
        try (InputStream in = BundledData.open(source)) {
            check(!source.closed, "plain source closed early");
            unclaimed(plain, in);
            check(!source.closed, "plain source closed by claim");
        }
        check(source.closed, "plain source left open");
        source = new Source(plain, 4093, Integer.MAX_VALUE);
        check(Arrays.equals(plain, BundledData.bytes(source, null)), "plain bytes changed");
        check(source.closed, "plain source left open by bytes");
        if (plain.length < 8) return;
        source = new Source(plain, Integer.MAX_VALUE, plain.length / 2);
        fails(failing(source), null);
        check(source.closed, "failed plain source left open");
    }

    /** Short reads, and no cache entry for anything but the exact-word index. */
    private static void uncached(byte[] raw, byte[] encoded) throws IOException {
        Path dir = Files.createTempDirectory("prelude-asset-test");
        try {
            Source source = new Source(encoded, 4093, Integer.MAX_VALUE);
            try (InputStream in = BundledData.open(source, dir.toFile())) { same(raw, in); }
            check(dir.toFile().list().length == 0, "unexpected cache entry");
        } finally {
            clear(dir);
        }
    }

    private static void hit(byte[] raw, byte[] header, File dir) throws IOException {
        Source source = new Source(header);
        try (InputStream in = BundledData.open(source, dir)) {
            check(source.closed, "source left open on a cache hit");
            unclaimed(raw, in);
        }
        source = new Source(header);
        check(Arrays.equals(raw, BundledData.bytes(source, dir)), "cached bytes changed");
        check(source.closed, "source left open by cached bytes");
    }

    private static void verifyCache(byte[] raw, byte[] data) throws IOException {
        Path dir = Files.createTempDirectory("prelude-asset-test");
        Path saved = dir.resolve("prelude-exact-zh.bin");
        File cache = dir.toFile();
        // A valid hit needs only this APK's header.
        byte[] header = Arrays.copyOf(data, HEADER);
        try {
            fails(new Source(header), cache);
            fails(new Source(changed(data, 12)), cache);
            check(cache.list().length == 0, "damaged asset cached");
            byte[] owned = BundledData.bytes(new Source(data, 4093, Integer.MAX_VALUE), cache);
            check(Arrays.equals(raw, owned), "cache miss");
            check(Arrays.equals(raw, Files.readAllBytes(saved)), "cache write");
            // The caller may change its array without reaching the cache.
            owned[owned.length / 2] ^= 1;
            hit(raw, header, cache);
            // Same length, stale contents.
            Files.write(saved, owned);
            fails(new Source(header), cache);
            try (InputStream in = BundledData.open(new Source(data), cache)) { same(raw, in); }
            hit(raw, header, cache);
            // The first load: decoded, saved, then handed over without a copy.
            Files.delete(saved);
            try (InputStream in = BundledData.open(new Source(data), cache)) {
                byte[] first = BundledData.claim(in);
                check(Arrays.equals(raw, first), "claim after a cache miss");
                first[0] ^= 1;
            }
            hit(raw, header, cache);
            Files.write(saved, new byte[]{0});
            check(Arrays.equals(raw, BundledData.bytes(new Source(data), cache)), "short cache entry");
            hit(raw, header, cache);
            check(cache.list().length == 1, "temporary cache file left behind");
            // A regular file cannot contain a cache entry.
            check(Arrays.equals(raw, BundledData.bytes(new Source(data), saved.toFile())), "unwritable cache");
        } finally {
            clear(dir);
        }
    }

    private static void clear(Path dir) throws IOException {
        for (File file : dir.toFile().listFiles()) Files.delete(file.toPath());
        Files.delete(dir);
    }

    private static byte[] changed(byte[] data, int at) {
        byte[] copy = data.clone();
        copy[at] ^= 1;
        return copy;
    }

    private static void rejected(byte[] encoded) throws IOException {
        for (int length : new int[]{4, 5, 9, 12, HEADER, 28, encoded.length / 2, encoded.length - 1})
            damaged(Arrays.copyOf(encoded, length));
        damaged(Arrays.copyOf(encoded, encoded.length + 1)); // trailing input
        damaged(changed(encoded, 12)); // checksum
        byte[] bad = encoded.clone();
        bad[4] = 0; // type
        damaged(bad);
        bad[4] = 7;
        damaged(bad);
        bad = encoded.clone();
        bad[5] = 127; // above the size limit
        damaged(bad);
        Arrays.fill(bad, 5, 9, (byte)0);
        damaged(bad);
        for (int at : new int[]{2, 7, encoded.length / 2}) {
            Source source = new Source(encoded, Integer.MAX_VALUE, at);
            fails(failing(source), null);
            check(source.closed, "failed source left open");
        }
    }

    /** Neither entry point may return anything, and both must release the source. */
    private static void damaged(byte[] data) {
        Source source = new Source(data);
        try (InputStream in = BundledData.open(source)) {
            throw new AssertionError("accepted damaged asset");
        } catch (IOException expected) {
            // Invalid lengths and truncated blocks must fail as I/O errors.
        }
        check(source.closed, "damaged source left open");
        source = new Source(data);
        fails(source, null);
        check(source.closed, "damaged source left open by bytes");
    }

    private static void fails(InputStream source, File cache) {
        try { BundledData.bytes(source, cache); }
        catch (IOException expected) { return; }
        throw new AssertionError("accepted damaged asset");
    }
}
