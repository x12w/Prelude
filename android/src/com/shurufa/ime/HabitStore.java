package com.shurufa.ime;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.concurrent.Executor;

/**
 * One set of aggregate input counters per process. Changes and resets come
 * from the main thread. The worker serializes disk writes with settings.
 */
final class HabitStore {
    interface Listener { void cleared(boolean english); }

    private static final PendingSave edits=new PendingSave();
    private static volatile InputHabits active;
    private static Listener listener;

    private HabitStore() {}

    static File file(Context c) { return new File(c.getFilesDir(),"habits.txt"); }

    static synchronized InputHabits attach(Context c,Listener observer) {
        if (active==null || !edits.pending()) active=InputHabits.load(file(c));
        listener=observer;
        return active;
    }

    static synchronized void detach(Listener observer) {
        if (listener==observer) listener=null;
    }

    static synchronized InputHabits current(Context c) {
        if (active==null) active=InputHabits.load(file(c));
        return active;
    }

    static void changed() { edits.changed(); }

    static void save(Context c,Executor worker) {
        if (!edits.pending()) return;
        final InputHabits source=active;
        if (source==null) return;
        final File target=file(c);
        edits.enqueue(worker,new PendingSave.Write() {
            public void save() throws IOException {
                synchronized (HabitStore.class) {
                    if (active==source) source.save(target);
                }
            }
        });
    }

    static boolean clearLanguage(Context c,boolean english) {
        Listener observer;
        synchronized (HabitStore.class) {
            InputHabits source=current(c);
            // Do not invalidate live receipts if the private file is read-only.
            try { source.saveCleared(file(c),english); }
            catch (IOException | SecurityException failed) { return false; }
            source.clearLanguage(english);
            edits.discard();
            observer=listener;
        }
        TouchCalibration.clearLanguage(c.getSharedPreferences("settings",Context.MODE_PRIVATE),english);
        if (observer!=null) observer.cleared(english);
        return true;
    }

    static synchronized InputHabits reset(Context c,Executor worker) {
        final File target=file(c);
        edits.discard();
        final InputHabits blank=active=new InputHabits();
        // A service can be replaced before this queued deletion runs. Keep
        // the empty counters authoritative until the reset reaches disk.
        edits.changed();
        edits.enqueue(worker,new PendingSave.Write() {
            public void save() throws IOException {
                synchronized (HabitStore.class) {
                    if (active==blank) Files.deleteIfExists(target.toPath());
                }
            }
        });
        return blank;
    }
}
