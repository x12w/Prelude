package com.shurufa.ime;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** One process-local publication point. Files are read and written on the
 * serial worker. Views observe immutable catalogs on the main queue only. */
final class KeyboardExtensions {
    interface Listener { void changed(KeyboardShelf layouts, KeyboardShelf styles); }
    interface Completion { void finished(boolean success); }

    private final Set<Listener> listeners = Collections.newSetFromMap(new WeakHashMap<>());
    private final Executor io = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final File root;
    private KeyboardShelf layouts, styles;
    private boolean writing;
    private static KeyboardExtensions current;

    static KeyboardExtensions get(Context context) {
        if (current == null) current = new KeyboardExtensions(context.getFilesDir());
        return current;
    }

    private KeyboardExtensions(File root) {
        this.root = root;
        io.execute(new Runnable() { public void run() {
            KeyboardShelf keys = KeyboardShelf.read(root, KeyboardExtension.Kind.LAYOUT);
            KeyboardShelf colors = KeyboardShelf.read(root, KeyboardExtension.Kind.STYLE);
            main.post(new Runnable() { public void run() {
                layouts = keys;
                styles = colors;
                notifyViews();
            } });
        } });
    }

    void observe(Listener listener) {
        listeners.add(listener);
        if (layouts != null) listener.changed(layouts, styles);
    }

    void detach(Listener listener) { listeners.remove(listener); }

    private void notifyViews() {
        for (Listener listener : new ArrayList<>(listeners))
            if (listener != null) listener.changed(layouts, styles);
    }

    // Never let a stale dialog replace a newer choice or publish a failed write.
    void replace(KeyboardShelf expected, KeyboardShelf next, Completion completion) {
        if (writing || expected == null || expected.kind != next.kind ||
                expected != (next.kind == KeyboardExtension.Kind.LAYOUT ? layouts : styles)) {
            completion.finished(false);
            return;
        }
        writing = true;
        io.execute(new Runnable() { public void run() {
            try { next.save(root); }
            catch (IOException | SecurityException failure) {
                main.post(new Runnable() { public void run() { writing = false; completion.finished(false); } });
                return;
            }
            main.post(new Runnable() { public void run() {
                if (next.kind == KeyboardExtension.Kind.LAYOUT) layouts = next;
                else styles = next;
                writing = false;
                notifyViews();
                completion.finished(true);
            } });
        } });
    }
}
