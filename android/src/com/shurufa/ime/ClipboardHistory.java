package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.concurrent.Executor;

/**
 * Main-thread list for the panel. A timestamp and its exact text always travel
 * together. This store never accesses the system clipboard or an editor.
 */
final class ClipboardHistory extends AbstractList<String> {
    private static final int MAX_TEXT=5000, MAX_ENTRIES=500;
    private final ArrayList<Entry> rows=new ArrayList<>();
    private final SharedPreferences prefs;
    private final File file;
    private final Executor writer;
    private volatile long revision, saved;

    private static final class Entry {
        final long time;
        final String value;
        Entry(long time,String value) { this.time=time; this.value=value; }
    }

    ClipboardHistory(Context context,Executor writer) {
        prefs=context.getSharedPreferences("settings",Context.MODE_PRIVATE);
        file=path(context);
        this.writer=writer;
    }

    private static File path(Context context) { return new File(context.getFilesDir(),"clips.txt"); }
    private static File staging(File file) { return new File(file.getPath()+".tmp"); }

    // The preferences screen increments clip_clear_epoch before deleting.
    // A queued write from the previous epoch must not recreate the history.
    static synchronized void removeFile(Context context) {
        File file=path(context);
        file.delete();
        staging(file).delete();
    }

    // Estimates in Settings need timestamps only, never the decoded text.
    static ArrayList<Long> timestamps(Context context) {
        ArrayList<Long> result=new ArrayList<>();
        try (BufferedReader input=Files.newBufferedReader(path(context).toPath(),StandardCharsets.UTF_8)) {
            String line;
            while (result.size()<MAX_ENTRIES && (line=input.readLine())!=null) {
                int tab=line.indexOf('\t');
                if (tab>0) try { result.add(Long.parseLong(line.substring(0,tab))); }
                catch (NumberFormatException ignored) { }
            }
        } catch (IOException ignored) { }
        return result;
    }

    @Override public String get(int index) { return rows.get(index).value; }
    @Override public int size() { return rows.size(); }
    boolean enabled() { return prefs.getBoolean("clip_record",false); }
    long ttl() {
        int minutes=prefs.getInt("clip_ttl",60);
        return minutes<=0 ? Long.MAX_VALUE : minutes*60000L;
    }
    private int capacity() { return Math.max(1,Math.min(MAX_ENTRIES,prefs.getInt("clip_max",30))); }

    private boolean expired(int index,long now,long ttl) {
        long time=rows.get(index).time;
        return time<=0 || now-time>=ttl || time>now+60000;
    }

    String selection(int index) {
        if (!enabled() || index<0 || index>=size()) return null;
        if (!expired(index,System.currentTimeMillis(),ttl())) return get(index);
        expire();
        return null;
    }

    // FreshPaste checks run before storage. Keep spaces and face markers
    // verbatim, including control characters, in entries that pass the checks.
    private static boolean allowed(String value) {
        if (value.isEmpty() || value.length()>MAX_TEXT || FreshPaste.secret(value) || FreshPaste.shortNumber(value)) return false;
        for (int i=0;i<value.length();i++) if (!Character.isWhitespace(value.charAt(i))) return true;
        return false;
    }

    boolean record(CharSequence text,long copied) {
        if (text==null || text.length()>MAX_TEXT || !enabled()) return false;
        String value=text.toString();
        if (!allowed(value)) return false;
        int old=indexOf(value);
        if (old>=0) rows.remove(old);
        rows.add(0,new Entry(copied,value));
        int max=capacity();
        if (size()>max) rows.subList(max,size()).clear();
        save();
        return true;
    }

    @Override public void clear() { rows.clear(); save(); }

    void refresh() {
        if (saved==revision && !file.exists()) rows.clear();
        expire();
    }

    void expire() {
        int before=size(), max=enabled() ? capacity() : 0;
        if (size()>max) rows.subList(max,size()).clear();
        long now=System.currentTimeMillis(), age=ttl();
        for (int i=size()-1;i>=0;i--) if (expired(i,now,age)) rows.remove(i);
        if (size()!=before) save();
    }

    private void save() {
        final long version=++revision;
        final int epoch=prefs.getInt("clip_clear_epoch",0);
        final ArrayList<Entry> copy=new ArrayList<>(rows);
        writer.execute(new Runnable() {
            public void run() {
                synchronized (ClipboardHistory.class) {
                    if (version!=revision || epoch!=prefs.getInt("clip_clear_epoch",0)) return;
                    File temp=staging(file);
                    try {
                        if (copy.isEmpty() || !enabled()) Files.deleteIfExists(file.toPath());
                        else {
                            try (BufferedWriter output=Files.newBufferedWriter(temp.toPath(),StandardCharsets.UTF_8)) {
                                for (Entry entry:copy) {
                                    output.write(entry.time+"\t"+entry.value.replace("\\","\\\\").replace("\r","\\r")
                                            .replace("\n","\\n").replace("\t","\\t")+"\n");
                                }
                            }
                            Files.move(temp.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
                        }
                        saved=version;
                    } catch (IOException | SecurityException ignored) { }
                    finally { temp.delete(); }
                }
            }
        });
    }

    private static String decode(String line,int first) {
        StringBuilder value=new StringBuilder();
        for (int i=first;i<line.length();i++) {
            char c=line.charAt(i);
            if (c=='\\' && i+1<line.length()) {
                char escaped=line.charAt(++i);
                value.append(escaped=='n' ? '\n' : escaped=='r' ? '\r' : escaped=='t' ? '\t' : escaped);
            } else value.append(c);
        }
        return value.toString();
    }

    void load() {
        rows.clear();
        if (!enabled()) {
            if (file.exists() || staging(file).exists()) save();
            return;
        }
        boolean rewrite=false;
        try (BufferedReader input=Files.newBufferedReader(file.toPath(),StandardCharsets.UTF_8)) {
            String line;
            while ((line=input.readLine())!=null) {
                if (size()>=MAX_ENTRIES) { rewrite=true; break; }
                int tab=line.indexOf('\t');
                if (tab<=0 || line.length()>MAX_TEXT*2+24) { rewrite=true; continue; }
                try {
                    long time=Long.parseLong(line.substring(0,tab));
                    String text=decode(line,tab+1);
                    if (allowed(text)) rows.add(new Entry(time,text));
                    else rewrite=true;
                } catch (NumberFormatException ignored) { rewrite=true; }
            }
        } catch (IOException ignored) { return; }
        int before=size();
        expire();
        if (rewrite && size()==before) save();
    }
}
