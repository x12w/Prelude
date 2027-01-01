package com.shurufa.ime;

import android.content.Context;
import java.io.IOException;
import java.io.InputStream;

/**
 * Shared by trial typing and the system keyboard. A synchronous accessor
 * never starts I/O. The load methods publish only a fully initialized table.
 */
final class ShapeResources {
    private static volatile WubiTable wubi;
    private static volatile StrokeTable strokes;
    private static volatile Handwriting.Readings handReadings;
    private static volatile HwCnn cnn;
    private static volatile Handwriting backup;

    private ShapeResources() {}

    static WubiTable wubi() { return wubi; }
    static StrokeTable strokes() { return strokes; }
    static HwCnn handModel() { return cnn; }
    static Handwriting fallback() { return backup; }
    static boolean hasHandwriting() { return cnn!=null || backup!=null; }

    static WubiTable loadWubi(Context source) throws IOException {
        synchronized (WubiTable.class) {
            if (wubi == null) {
                WubiTable t = new WubiTable();
                try (InputStream data = source.getAssets().open("wubi.tsv")) { t.load(data); }
                wubi = t;
            }
            return wubi;
        }
    }

    static HwCnn loadHandModel(Context source) throws Exception {
        synchronized (HwCnn.class) {
            // Both recognition backends and the isolated trial share these
            // labels. A missing optional table must not disable recognition.
            if (handReadings == null) {
                try (InputStream data = source.getAssets().open("hand-readings.tsv")) {
                    handReadings = Handwriting.Readings.read(data);
                } catch (IOException ignore) { handReadings = Handwriting.Readings.EMPTY; }
            }
            if (cnn == null) cnn = new HwCnn(ModelAssets.bytes(source,"hwcnn.onnx"),
                    new String(ModelAssets.bytes(source,"hwcnn_chars.txt"), "UTF-8"));
            return cnn;
        }
    }

    static Handwriting.Readings readings() {
        Handwriting.Readings table = handReadings;
        return table == null ? Handwriting.Readings.EMPTY : table;
    }

    static StrokeTable loadStrokes(Context source) throws IOException {
        synchronized (StrokeTable.class) {
            if (strokes==null) try (InputStream data=source.getAssets().open("strokes.tsv")) { strokes=StrokeTable.load(data); }
            return strokes;
        }
    }

    static void prepareHandwriting(Context source) throws IOException {
        if (hasHandwriting()) return;
        try { loadHandModel(source); }
        catch (Exception | LinkageError error) { loadFallback(source); }
    }

    private static synchronized void loadFallback(Context source) throws IOException {
        if (hasHandwriting()) return;
        Handwriting model=new Handwriting();
        try (InputStream data=ModelAssets.open(source,"hw.bin")) { model.load(data); }
        backup=model;
    }
}
