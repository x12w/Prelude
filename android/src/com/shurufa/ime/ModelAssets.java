package com.shurufa.ime;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/** Access to packaged resources only. User-selected documents have separate size limits. */
final class ModelAssets {
    private ModelAssets() {}

    /** The APK packs the large tables to stay within the old updater's 64 MiB
     * limit. Every loader goes through here, so each sees the original bytes. */
    static InputStream open(Context c,String name) throws IOException {
        File cache=cache(c,name);
        return BundledData.open(c.getAssets().open(name),cache);
    }

    static InputStream optional(Context c,String name) {
        try { return open(c,name); }
        catch (IOException absent) { return null; }
    }

    /** For loaders that need the complete file. Packed assets are not copied again. */
    static byte[] bytes(Context c,String name) throws IOException {
        File cache=cache(c,name);
        return BundledData.bytes(c.getAssets().open(name),cache);
    }

    /** For loaders that accept either form. Takes the complete array out of an
     * unread stream from open() if decoding already produced one, else null and
     * the stream is still to be read. The caller closes the stream either way. */
    static byte[] claim(InputStream opened) { return BundledData.claim(opened); }

    /** Only the exact-word index is slow enough to rebuild to merit a copy in
     * the private cache. */
    private static File cache(Context c,String name) {
        if (!PredictionSpec.EXACT.asset.equals(name)) return null;
        try { return c.getCacheDir(); }
        catch (SecurityException unavailable) { return null; }
    }

    static Neural builtin(Context c) throws Exception {
        return new Neural(bytes(c,"model.onnx"),new String(bytes(c,"vocab.txt"),StandardCharsets.UTF_8));
    }
}
