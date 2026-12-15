package com.shurufa.ime;

import java.io.File;
import java.io.IOException;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.shurufa.ime.RecordArchive.*;

/** A non-destructive merge for the three visible record collections. The preview contains
 * counts only in the UI. Local approvals and words always take precedence. */
final class RecordTransfer {
    static final class Changed extends IOException { }

    static RecordArchive snapshot(UserModel user,EnglishEngine en,int sections) throws IOException {
        RecordArchive data=new RecordArchive();
        synchronized (user) {
            synchronized (en) {
                user.exportRecords(data,sections);
                if ((sections&ENGLISH)!=0) en.exportRecords(data);
            }
        }
        if (data.sections()==0) throw new Invalid();
        return data;
    }

    static final class Plan {
        final RecordArchive source;
        final RecordArchive additions=new RecordArchive();
        final BitSet included=new BitSet();
        int overLimit;

        private Plan(RecordArchive source) { this.source=source; }
        int skipped(int section) { return source.count(section)-additions.count(section); }

        private static String key(ReviewHistory.Row row) { return row.reading+"\u0000"+row.text; }

        private void history(List<ReviewHistory.Row> local,int limit) {
            if (source.history.isEmpty()) return;
            // Match occurrences, not just unique text. Repeated phrases in a real conversation survive.
            HashMap<String,Integer> counts=new HashMap<>();
            for (ReviewHistory.Row row:local) {
                String id=key(row);
                counts.put(id,counts.getOrDefault(id,0)+1);
            }
            int room=Math.max(0,limit-local.size());
            for (int i=source.history.size()-1;i>=0;i--) {
                String id=key(source.history.get(i));
                int n=counts.getOrDefault(id,0);
                if (n>0) counts.put(id,n-1);
                else if (room>0) { included.set(i); room--; }
                else overLimit++;
            }
            for (int i=included.nextSetBit(0);i>=0;i=included.nextSetBit(i+1)) {
                ReviewHistory.Row r=source.history.get(i);
                boolean follows=r.follows && i>0 && included.get(i-1)
                        && ReviewHistory.eligible(r.text) && ReviewHistory.eligible(source.history.get(i-1).text);
                // Even a transfer from this same device cannot grant training permission.
                additions.history.add(new ReviewHistory.Row(r.text,r.reading,0,follows));
            }
        }

        private boolean same(Plan current,int sections) {
            return ((sections&HISTORY)==0 || included.equals(current.included))
                    && ((sections&CHINESE)==0 || additions.chinese.keySet().equals(current.additions.chinese.keySet()))
                    && ((sections&ENGLISH)==0 || additions.english.keySet().equals(current.additions.english.keySet()));
        }
    }

    static Plan preview(UserModel user,EnglishEngine en,RecordArchive source) {
        Plan plan=new Plan(source);
        synchronized (user) {
            synchronized (en) {
                if (!source.history.isEmpty()) plan.history(user.records(),user.maxHistory);
                int cn=user.wordCount(), english=en.userWordCount();
                for (Map.Entry<String,Word> e:source.chinese.entrySet()) {
                    if (user.knows(e.getKey()) || user.isPhrase(e.getKey())) continue;
                    if (cn>=MAX_WORDS) { plan.overLimit++; continue; }
                    plan.additions.chinese.put(e.getKey(),e.getValue());
                    cn++;
                }
                for (Map.Entry<String,Double> e:source.english.entrySet()) {
                    if (en.hasUserWord(e.getKey())) continue;
                    if (english>=MAX_WORDS) { plan.overLimit++; continue; }
                    plan.additions.english.put(e.getKey(),e.getValue());
                    english++;
                }
            }
        }
        return plan;
    }

    private final File userFile,englishFile,userNext,englishNext,previous;

    RecordTransfer(File user,File english) {
        userFile=user;
        englishFile=english;
        userNext=new File(user.getPath()+".incoming");
        englishNext=new File(english.getPath()+".incoming");
        previous=new File(user.getPath()+".before");
    }
    private static void move(File source,File destination) throws IOException {
        if (!source.renameTo(destination)) throw new IOException("record transaction");
    }
    private static void discard(File file) throws IOException {
        if (file.exists() && (!file.isFile() || !file.delete())) throw new IOException("record cleanup");
    }

    // Cleanup failure must never make an existing user's history look empty. If a
    // rollback itself was blocked, .before is still the last committed snapshot.
    void load(UserModel user) throws IOException {
        try { recover(); }
        catch (IOException failure) {
            user.load(rollbackPending() ? previous : userFile);
            throw failure;
        }
        user.load(userFile);
    }
    private boolean rollbackPending() { return previous.isFile() && englishNext.isFile(); }

    // In a two-file update the last rename (English) is the commit point. Before it,
    // .before plus .incoming means roll back the first file. After it only .before remains.
    void recover() throws IOException {
        if (rollbackPending()) move(previous,userFile);
        discard(previous);
        discard(userNext); discard(englishNext);
        discard(new File(userNext.getPath()+".tmp"));
        discard(new File(englishNext.getPath()+".tmp"));
    }

    int apply(UserModel user,EnglishEngine en,Plan plan,int sections) throws IOException {
        synchronized (user) {
            synchronized (en) {
                if (sections==0 || (sections&~plan.additions.sections())!=0) throw new Invalid();
                Plan current=preview(user,en,plan.source);
                if (!plan.same(current,sections)) throw new Changed();
                RecordArchive data=current.additions;
                if ((sections&HISTORY)==0) data.history.clear();
                if ((sections&CHINESE)==0) data.chinese.clear();
                if ((sections&ENGLISH)==0) data.english.clear();
                boolean cn=(sections&(HISTORY|CHINESE))!=0, english=(sections&ENGLISH)!=0;
                recover();
                if (cn && userFile.exists() && !userFile.isFile()
                        || english && englishFile.exists() && !englishFile.isFile()) throw new IOException("record file");
                ReviewHistory next=null;
                try {
                    if (cn) next=user.stageImport(userNext,data);
                    if (english) en.stageImport(englishNext,data.english);
                    if (cn && english) {
                        if (userFile.exists()) move(userFile,previous);
                        else if (!previous.createNewFile()) throw new IOException("record staging");
                    }
                    if (cn) move(userNext,userFile);
                    if (english) move(englishNext,englishFile);
                } catch (IOException | RuntimeException e) {
                    recover();
                    throw e;
                }
                if (cn) user.publishImport(next,data);
                if (english) en.publishImport(data.english);
                previous.delete();
                return data.history.size()+data.chinese.size()+data.english.size();
            }
        }
    }
}
