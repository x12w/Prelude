package com.shurufa.ime;

import android.content.Context;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.Executor;

/** One process-wide record owner for the IME, settings, imports and maintenance. */
final class LocalRecords {
    private static volatile UserModel chinese;
    private static volatile EnglishEngine english;
    private static boolean loadFailed;
    private static final PendingSave chineseEdits=new PendingSave();
    private static final PendingSave englishEdits=new PendingSave();

    private LocalRecords() {}

    static File userFile(Context c) { return new File(c.getFilesDir(),"user.tsv"); }
    static File enUserFile(Context c) { return new File(c.getFilesDir(),"en_user.tsv"); }
    static RecordTransfer transfers(Context c) { return new RecordTransfer(userFile(c),enUserFile(c)); }

    static synchronized UserModel userStore(Context c) {
        if (chinese==null) {
            chinese=new UserModel();
            try { transfers(c).load(chinese); }
            catch (IOException ex) { loadFailed=true; }
        }
        return chinese;
    }

    static synchronized boolean loadFailed() { return loadFailed; }

    // Settings can open before the first editor. Loading the learned counts
    // must not publish a half-loaded dictionary to the keyboard.
    static synchronized EnglishEngine englishStore(Context c) {
        userStore(c);
        if (english==null) {
            english=new EnglishEngine();
            english.loadUser(enUserFile(c));
        }
        return english;
    }

    static void changedChinese() { if (chinese!=null) chineseEdits.changed(); }
    static void changedEnglish() { if (english!=null) englishEdits.changed(); }

    static void save(Context c,Executor worker) {
        if (chineseEdits.pending()) {
            File file=userFile(c);
            chineseEdits.enqueue(worker,new PendingSave.Write() {
                public void save() throws IOException { chinese.save(file); }
            });
        }
        if (englishEdits.pending()) {
            File file=enUserFile(c);
            englishEdits.enqueue(worker,new PendingSave.Write() {
                public void save() throws IOException { english.save(file); }
            });
        }
    }
}
