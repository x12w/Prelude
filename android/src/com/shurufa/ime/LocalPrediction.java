package com.shurufa.ime;

import android.content.Context;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.util.concurrent.atomic.AtomicLong;

/** A replaceable data component owns its file, parser and engine binding.
 * No picker, Android view or composition state is involved in loading it. */
abstract class LocalPrediction<T> implements PredictionDelivery.Component<T> {
    static final String BUNDLED = "", DAMAGED = "!";
    final String key;
    final int limit;
    final PredictionSpec spec;
    private volatile String status;
    private WeakReference<T> bundled = new WeakReference<>(null);
    private WeakReference<T> installed = new WeakReference<>(null);
    private String installedHash;
    private final AtomicLong revision = new AtomicLong();

    LocalPrediction(PredictionSpec spec) {
        this.spec = spec;
        this.key = spec.key;
        this.limit = spec.limit;
    }

    abstract T decode(InputStream input) throws IOException;

    // Imported snapshots and freshly decoded assets already have a bounded byte
    // array. Backends which consume the whole buffer can avoid allocating
    // another copy in Java. Import keeps its array, so do not modify it.
    T decode(byte[] bytes) throws IOException { return decode(new ByteArrayInputStream(bytes)); }

    /** Import the validated snapshot. The provider can change after preview. */
    final class Preview {
        private final byte[] bytes;
        private final T value;
        final String digest, format;

        private Preview(byte[] bytes, T value, String digest) {
            this.bytes = bytes;
            this.value = value;
            this.digest = digest;
            format = new String(bytes, 0, 4, java.nio.charset.StandardCharsets.US_ASCII);
        }

        void install(Context context) throws IOException {
            synchronized (LocalPrediction.this) {
                ExtensionFiles.replace(file(context), digest, bytes);
                cache(digest, value);
                publish(digest, value);
            }
        }
    }

    private File file(Context context) { return new File(context.getFilesDir(), key + ".local"); }

    private T checked(byte[] bytes) throws IOException {
        if (bytes.length < 4 || bytes.length > limit) throw new IOException(spec.invalid);
        try { return decode(bytes); }
        catch (IOException malformed) { throw new IOException(spec.invalid, malformed); }
    }

    Preview read(InputStream input) throws IOException {
        return parse(ExtensionFiles.read(input, limit));
    }

    // Internal callers transfer ownership of a newly read, bounded buffer.
    Preview parse(byte[] bytes) throws IOException {
        return new Preview(bytes, checked(bytes), ExtensionFiles.hash(bytes));
    }

    private void cache(String digest, T value) {
        installedHash = digest;
        installed = new WeakReference<>(value);
    }

    private T builtin(Context context) throws IOException {
        T value = bundled.get();
        if (value == null) {
            try (InputStream input = ModelAssets.open(context,spec.asset)) {
                // Only a freshly decoded asset is in memory. Plain files and
                // cache hits stay streams, without a whole-file buffer here.
                byte[] whole = ModelAssets.claim(input);
                value = whole != null ? decode(whole) : decode(input);
            }
            bundled = new WeakReference<>(value);
        }
        return value;
    }

    private T local(Context context) {
        File file = file(context);
        if (!file.exists()) { status = BUNDLED; return null; }
        try (DataInputStream input = new DataInputStream(new FileInputStream(file))) {
            String expected = input.readUTF();
            byte[] bytes = ExtensionFiles.read(input, limit);
            String actual = ExtensionFiles.hash(bytes);
            if (!actual.equals(expected)) throw new IOException(spec.invalid);
            T value = actual.equals(installedHash) ? installed.get() : null;
            if (value == null) {
                value = checked(bytes);
                cache(actual, value);
            }
            status = actual;
            return value;
        } catch (IOException | SecurityException failure) {
            status = DAMAGED;
            return null;
        }
    }

    String status() { return status; }
    long revision() { return revision.get(); }
    synchronized void inspect(Context c) { if (status == null) local(c); }

    synchronized long attach(Context c, Engine target) {
        T value = local(c);
        try { apply(target, value == null ? builtin(c) : value); }
        catch (IOException unavailable) { /* Optional packaged component. */ }
        return revision.get();
    }

    synchronized void restore(Context c) throws IOException {
        T value = builtin(c);
        Files.deleteIfExists(file(c).toPath());
        cache(null, null);
        publish(BUNDLED, value);
    }

    private void publish(String digest, T value) {
        status = digest;
        revision.incrementAndGet();
        PredictionDelivery.component(this, value);
    }
}
