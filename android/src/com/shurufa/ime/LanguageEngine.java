package com.shurufa.ime;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Worker-only language model. No Android dependencies, editor access or storage. */
final class LanguageEngine {
    static final int LIMIT = 28;
    static final class Entry implements Comparable<Entry> {
        final int id, count;
        final String word, key, reading, initials;
        Entry(int id, String code, String word, String reading, int count) {
            this.id = id;
            this.word = word;
            this.reading = reading;
            this.count = count;
            String key = ScriptInput.fold(code,reading);
            this.key = key.equals(reading) ? reading : key;
            initials = code.equals("ko") ? ScriptInput.initials(word) : "";
        }
        public int compareTo(Entry other) {
            int cmp = key.compareTo(other.key);
            return cmp == 0 ? Integer.compare(id, other.id) : cmp;
        }
    }

    final String code, alphabet;
    final LanguageNetwork candidates, keyNet;
    final Entry[] entries;
    private final byte[] initialKeys;
    private final Entry[] order, byInitials;
    private final Map<String,Integer> lookup = new HashMap<>();
    private final Map<String,Entry> shortReadings = new HashMap<>();
    private final Map<String,List<String>> emoji = new HashMap<>();
    private final int[][] pairs;
    private final Map<Integer,int[]> dialog = new HashMap<>();
    private int[] hints;
    private final int[] mass;
    private final long total;
    private int[] lastContext;
    private float[] probs;

    synchronized void clearContext() {
        lastContext=null;
        probs=null;
        hints=null;
        candidates.clear();
        keyNet.clear();
    }

    LanguageEngine(LanguageArchive a) throws IOException {
        code = a.code; alphabet = a.alphabet;
        ArrayList<Entry> words = new ArrayList<>();
        words.add(null);
        words.add(null);
        long count = 0;
        try (BufferedReader in = rows(a.words)) {
            String line;
            int prev = Integer.MAX_VALUE;
            while ((line=in.readLine()) != null) {
                int l = line.indexOf('\t'), r = line.lastIndexOf('\t');
                if (l <= 0 || r <= l || words.size() >= 60002) throw new IOException("word fields");
                String w = line.substring(0,l), k = line.substring(l+1,r);
                int n = number(line,r+1,line.length());
                if (!LanguageProfile.safe(w,32) || !LanguageProfile.safe(k,32) || n > prev || n < 1)
                    throw new IOException("word");
                prev = n;
                count += n;
                int id = words.size();
                Entry entry = new Entry(id,code,w,k,n);
                if (entry.key.isEmpty()) throw new IOException("reading");
                words.add(entry);
                if (code.equals("ja") && entry.key.length() >= 5 && !w.equals(k)) {
                    String shortKey = entry.key.replace("ou","o").replace("oo","o")
                            .replace("uu","u").replace("aa","a");
                    if (!shortKey.equals(entry.key) && !shortReadings.containsKey(shortKey))
                        shortReadings.put(shortKey,entry);
                }
                String lower = w.toLowerCase(Locale.ROOT);
                if (!lookup.containsKey(lower)) lookup.put(lower, id);
            }
        }
        total = count;
        entries = words.toArray(new Entry[0]);
        order = Arrays.copyOfRange(entries,2,entries.length);
        Arrays.sort(order);
        // Initial-only (초성) lookups must not walk every Korean word on each keystroke.
        byInitials = code.equals("ko") ? Arrays.copyOfRange(entries,2,entries.length) : null;
        if (byInitials != null) Arrays.sort(byInitials,new java.util.Comparator<Entry>() {
            public int compare(Entry a, Entry b) {
                return a.initials.compareTo(b.initials);  // stable: preserve frequency on ties
            }
        });
        candidates = new LanguageNetwork(a.candidates, order.length, false);
        keyNet = new LanguageNetwork(a.keys,alphabet.length(),true);
        // Word IDs and folded keyboard readings share a fixed order in a
        // pack. Store alphabet indices, not profile-specific physical keys.
        initialKeys = candidates.window>8 ? new byte[candidates.size-2] : null;
        if (initialKeys!=null) for (int j=0;j<initialKeys.length;j++) {
            char first=Character.toLowerCase(entries[j+2].key.charAt(0));
            initialKeys[j]=(byte)alphabet.indexOf(first);
        }
        pairs = new int[entries.length][];
        mass = new int[entries.length];
        try (BufferedReader in = rows(a.pairs)) {
            String line;
            int last = 0, used = 0, records = 0;
            int[] row = new int[40];
            while ((line = in.readLine()) != null) {
                int l = line.indexOf('\t'), r = line.lastIndexOf('\t');
                if (l <= 0 || r <= l || ++records > 130000) throw new IOException("pair fields");
                boolean prior=line.charAt(0)=='@';
                int x = number(line,prior ? 1 : 0,l), y = number(line,l+1,r), n = number(line,r+1,line.length());
                if (prior) {
                    int[] old=dialog.get(x);
                    if (x==1 || x>=entries.length || y<2 || y>=entries.length || n<1 || n>1000
                            || old!=null && old.length>=8 || old==null && dialog.size()>=1024)
                        throw new IOException("dialog id");
                    int[] values=old==null ? new int[2] : Arrays.copyOf(old,old.length+2);
                    for (int j=0; j<values.length-2; j+=2)
                        if (values[j]==y) throw new IOException("duplicate dialog entry");
                    values[values.length-2]=y;
                    values[values.length-1]=n;
                    dialog.put(x,values);
                    continue;
                }
                if (x < Math.max(2,last) || y < 2 || x >= entries.length || y >= entries.length
                        || n < 1 || n > 10000000) throw new IOException("pair id");
                if (x != last) {
                    if (last > 0) pairs[last] = Arrays.copyOf(row,used);
                    last = x;
                    used = 0;
                }
                if (used >= row.length || (used > 0 && y <= row[used-2])) throw new IOException("pair order");
                row[used++] = y;
                row[used++] = n;
                mass[x] += n;
            }
            if (last > 0) pairs[last] = Arrays.copyOf(row,used);
        }
        try (BufferedReader in = rows(a.emoji)) {
            String line;
            while ((line = in.readLine()) != null) {
                int l = line.indexOf('\t');
                if (l < 1 || l > 32 || line.length() > 80 || emoji.size() > 40000) throw new IOException("emoji");
                String k = ScriptInput.fold(code,line.substring(0,l)), g = line.substring(l+1);
                if (g.isEmpty() || g.indexOf('\t') >= 0) throw new IOException("emoji value");
                List<String> values = emoji.get(k);
                if (values == null) emoji.put(k,values = new ArrayList<>());
                if (values.size() < 48 && !values.contains(g)) values.add(g);
            }
        }
    }

    private static int number(String s, int i, int end) throws IOException {
        int n = 0;
        if (i >= end || end-i > 9) throw new IOException("integer");
        for (; i < end; i++) {
            int d = s.charAt(i)-'0';
            if (d < 0 || d > 9) throw new IOException("digit");
            n = n*10+d;
        }
        return n;
    }

    private static BufferedReader rows(byte[] data) {
        return new BufferedReader(new InputStreamReader(new ByteArrayInputStream(data),
                StandardCharsets.UTF_8.newDecoder()),32768);
    }

    int wordId(String word) {
        Integer i = lookup.get(word.toLowerCase(Locale.ROOT));
        return i == null ? 1 : i;
    }

    int[] context(String[] previous) {
        int[] ids = new int[Math.min(candidates.window,previous.length)];
        for (int i=0; i<ids.length; i++) ids[i] = wordId(previous[previous.length-ids.length+i]);
        return ids;
    }

    private static final class Segment {
        final String word;
        final int id;
        final double score;
        final Segment previous, alternative;
        Segment(String word, int id, double score, Segment previous, Segment alternative) {
            this.word=word;
            this.id=id;
            this.score=score;
            this.previous=previous;
            this.alternative=alternative;
        }
    }

    // The Japanese conversion dictionary also contains whole phrases. Greedy
    // longest-match loses particles in e.g. 私の or は好きです, while the model
    // was trained on individual words. Recover boundaries with a small Viterbi
    // search using the existing unigram and pair tables, on the language worker.
    private Segment japaneseTail(String text) {
        int offset=Math.max(0,text.length()-WordContext.CHARACTERS);
        Segment[] paths=new Segment[text.length()-offset+1];
        paths[0]=new Segment("",0,0,null,null);
        for (int end=1; end<paths.length; end++) {
            for (int start=Math.max(0,end-10); start<end; start++) {
                String word=text.substring(offset+start,offset+end);
                int id=wordId(word);
                if (id==1 && end-start>1) continue;
                int count=id==1 ? 0 : entries[id].count;
                // Conversion-only phrases have no observed followers. Prefer
                // ordinary tokens but retain a one-character escape everywhere.
                double prior=Math.log((count+.06)/total)+(mass[id]>0 || end-start==1 ? 4 : 0);
                Segment best=null;
                double value=Double.NEGATIVE_INFINITY;
                for (Segment p=paths[start]; p!=null; p=p.alternative) {
                    double score=p.score+prior;
                    if (id>=2 && p.id>=2) {
                        int n=pair(p.id,id), sum=mass[p.id];
                        double expected=sum*(double)count/total;
                        score+=.55*(Math.log1p(n/(2+expected))-Math.log1p(sum/200.));
                    }
                    if (score>value) { value=score; best=p; }
                }
                paths[end]=new Segment(word,id,value,best,paths[end]);
            }
        }
        Segment best=paths[paths.length-1];
        for (Segment p=best.alternative;p!=null;p=p.alternative) if (p.score>best.score) best=p;
        return best;
    }

    // Preserve previously selected words. All temporary paths are local to
    // this call and no new text is kept in the engine after segmentation.
    String[] japaneseContext(String[] previous) {
        ArrayList<String> pieces=new ArrayList<>();
        int limit=candidates.window;
        for (int i=previous.length-1; i>=0 && pieces.size()<limit; --i) {
            String text=previous[i];
            if (text.length()<=1 || wordId(text)>1) { pieces.add(0,text); continue; }
            for (Segment p=japaneseTail(text);p.id!=0 && pieces.size()<limit;p=p.previous)
                pieces.add(0,p.word);
        }
        return pieces.toArray(new String[0]);
    }

    private int lower(String prefix) {
        return lower(prefix, false);
    }

    private int lower(String prefix, boolean initials) {
        int lo=0, hi=order.length;
        while (lo<hi) {
            int mid = (lo+hi) >>> 1;
            String key = initials ? byInitials[mid].initials : order[mid].key;
            if (key.compareTo(prefix) < 0) lo = mid+1; else hi = mid;
        }
        return lo;
    }

    private int pair(int last, int id) {
        int[] row = pairs[last];
        if (row != null) for (int j=0; j<row.length && row[j]<=id; j+=2)
            if (row[j] == id) return row[j+1];
        return 0;
    }

    private double dialogWeight(int id) {
        if (hints!=null) for (int j=0; j<hints.length; j+=2)
            if (hints[j]==id) return .001*hints[j+1];
        return 0;
    }

    private double chance(Entry e, int last, boolean typed) {
        double unigram = (double)e.count / total;
        double neural = probs!=null && e.id < candidates.size ? probs[e.id-2] : 0;
        int count = pair(last,e.id);
        double linked = count > 0 ? count / (80. + mass[last]) : 0;
        double chat = dialogWeight(e.id);
        // With no preceding word, a typed prefix need not begin a greeting.
        // Use the broader dictionary prior until context is available.
        if (last == 0 && typed)
            return candidates.window>8 ? unigram + .02 * chat : .88 * unigram + .12 * neural + .02 * chat;
        // A single greeting has explicit replies in the pack. With several
        // words, let the compact model use the entire phrase instead.
        if (!typed && probs!=null && candidates.compact() && lastContext.length>1)
            return .03 * unigram + .90 * neural + .07 * linked;
        // Keep a greeting available without letting the fixed opening phrases
        // occupy the front of the strip in every Korean conversation.
        if (last == 0 && code.equals("ko")) chat *= .15;
        if (last != 0 && probs!=null && candidates.window>8)
            return .06 * unigram + .83 * neural + .11 * linked + (typed ? .12 : 1) * chat;
        return .16 * unigram + .65 * neural + .19 * linked + (typed ? .12 : 1) * chat;
    }

    static final class Result {
        final ArrayList<String> words = new ArrayList<>();
        final List<String> emojis = new ArrayList<>();
        final Map<String,String> known = new HashMap<>();
        // Conversion for Space never accepts a longer prefix completion.
        String conversion = "";
        float[] prior;
        int emojiPosition = 2;
        String symbol;

        boolean literal(String word) { return word.equals(symbol) || emojis.contains(word); }

        void placeEmoji() {
            int pos=emojiPosition;
            if (symbol!=null) pos=Math.max(pos,words.indexOf(symbol)+4);
            for (int i=0; i<Math.min(2,emojis.size()); i++) {
                if ((i>0 || symbol!=null) && pos>words.size()) break;
                insert(words,emojis.get(i),pos);
                pos=words.indexOf(emojis.get(i))+4;
            }
        }
    }

    private static final class Top {
        final double[] scores = new double[LIMIT];
        final Entry[] best = new Entry[LIMIT];
        int count;
        void add(Entry e, double v) {
            if (count == LIMIT && v <= scores[LIMIT-1]) return;
            int pos = count;
            while (pos > 0 && scores[pos-1] < v) pos--;
            if (count < LIMIT) count++;
            if (pos < count-1) {
                System.arraycopy(scores,pos,scores,pos+1,count-1-pos);
                System.arraycopy(best,pos,best,pos+1,count-1-pos);
            }
            scores[pos] = v;
            best[pos] = e;
        }
    }

    private static boolean unresolved(String kana) {
        for (int i=0; i<kana.length(); i++) if (kana.charAt(i) < 128) return true;
        return false;
    }

    private static String casing(String word, String raw) {
        if (raw.isEmpty() || !Character.isUpperCase(raw.charAt(0))) return word;
        if (raw.length() > 1 && raw.toUpperCase(Locale.ROOT).equals(raw)) return word.toUpperCase(Locale.ROOT);
        return word.substring(0,1).toUpperCase(Locale.ROOT) + word.substring(1);
    }

    // Keep marks the user entered deliberately. An omitted accent may still be supplied
    // by the dictionary. For transposed letters also allow the mark to move with its key.
    private static boolean marked(String s, int i) {
        char c = s.charAt(i);
        return c > 127 && (c < 'а' || c > 'я');
    }

    private static boolean marksMatch(String raw, String reading, boolean transposed) {
        for (int i=0; i<raw.length(); i++) {
            if (!marked(raw,i)) continue;
            char mark = raw.charAt(i);
            if (i < reading.length() && reading.charAt(i) == mark) continue;
            if (!transposed || !((i > 0 && i-1 < reading.length() && reading.charAt(i-1)==mark)
                    || (i+1 < reading.length() && reading.charAt(i+1)==mark))) return false;
        }
        return true;
    }

    private static boolean near(String a, String b) {
        int diff = a.length()-b.length();
        if (Math.abs(diff)>1) return false;
        if (diff>0) return near(b,a);
        int j=0;
        while (j<a.length() && a.charAt(j)==b.charAt(j)) j++;
        if (j==a.length()) return diff<0;
        if (diff<0) return a.regionMatches(j,b,j+1,a.length()-j);
        return a.regionMatches(j+1,b,j+1,a.length()-j-1)
                || (j+1<a.length() && a.charAt(j+1)==b.charAt(j) && a.charAt(j)==b.charAt(j+1)
                && a.regionMatches(j+2,b,j+2,a.length()-j-2));
    }

    private static void insert(List<String> words, String value, int at) {
        if (value.isEmpty()) return;
        int i = words.indexOf(value);
        if (i >= 0 && i <= at) return;
        if (i >= 0) words.remove(i);
        words.add(Math.min(words.size(), at),value);
    }

    /** Complete spans only. Keeping the kana fallback prevents loss of an unrecognized tail. */
    private String convert(String kana) {
        int n = kana.length();
        if (n < 2 || n > 36) return "";
        String[] paths = new String[n+1];
        double[] score = new double[n+1];
        int[] end = new int[n+1];
        Arrays.fill(score, Double.NEGATIVE_INFINITY);
        paths[0] = "";
        score[0] = 0;
        for (int i=0; i<n; i++) {
            if (score[i]-12 > score[i+1]) {
                score[i+1] = score[i]-12;
                paths[i+1] = paths[i] + kana.charAt(i);
                end[i+1] = 0;
            }
            for (int j=i+1; j<=Math.min(i+16,n); j++) {
                String r = kana.substring(i,j), k = ScriptInput.roma(r);
                for (int id=lower(k); id<order.length && order[id].key.equals(k); id++) {
                    Entry e = order[id];
                    if (!e.reading.equals(r)) continue;
                    double v = score[i]+Math.log((double)e.count/total)+.6*Math.log1p(pair(end[i],e.id));
                    if (v > score[j]) {
                        score[j] = v;
                        paths[j] = paths[i] + e.word;
                        end[j] = e.id;
                    }
                }
            }
        }
        return paths[n];
    }

    private static double boost(String word, Map<String,Integer> learned) {
        if (learned.isEmpty()) return 1;
        Integer count = learned.get(word);
        return count == null ? 1 : 1 + Math.min(90, count*12);
    }

    private double exactWeight(int length, boolean japanese, boolean korean) {
        // A two-letter word is also a common start of a longer word. Keep completions
        // competitive until enough keys have arrived to disambiguate a full spelling.
        if (japanese) return length < 4 ? 2 : length < 6 ? 6 : 20;
        if (korean) return length < 4 ? 1.4 : length < 6 ? 3.5 : candidates.window > 8 ? 13 : 9;
        return length < 3 ? 1.15 : length < 4 ? 2.4 : length < 5 ? 5 : 10;
    }

    /** The dialog and keystroke context are bounded to the current field. */
    synchronized Result predict(LanguageProfile profile, String raw, String[] previous, Map<String,Integer> learned,
                   boolean correction, boolean allowEmoji, boolean wantKeys) {
        return predict(profile,raw,previous,learned,correction,allowEmoji,wantKeys,true);
    }

    synchronized Result predict(LanguageProfile profile, String raw, String[] previous, Map<String,Integer> learned,
                   boolean correction, boolean allowEmoji, boolean wantKeys, boolean complete) {
        return predict(profile,raw,previous,learned,correction,allowEmoji,wantKeys,complete,true,true);
    }

    synchronized Result predict(LanguageProfile profile,String raw,String[] previous,Map<String,Integer> learned,
                    boolean correction,boolean allowEmoji,boolean wantKeys,boolean complete,
                    boolean useDictionary,boolean useModel) {
        return predict(profile,raw,previous,learned,correction,allowEmoji,wantKeys,complete,useDictionary,useModel,
                InterestLexicon.EMPTY);
    }

    synchronized Result predict(LanguageProfile profile,String raw,String[] previous,Map<String,Integer> learned,
                    boolean correction,boolean allowEmoji,boolean wantKeys,boolean complete,
                    boolean useDictionary,boolean useModel,InterestLexicon interests) {
        if (!profile.code.equals(code)) throw new IllegalArgumentException("profile mismatch");
        if (!useDictionary) {
            Result plain=new Result();
            plain.conversion=ScriptInput.compose(code,raw);
            if (wantKeys) {
                int[] unknown=new int[previous.length];
                plain.prior=profile.priors(alphabet,keyProbabilities(unknown,previous,ScriptInput.strokes(code,raw),new Top(),null));
            }
            return plain;
        }
        String lastWord=previous.length==0 ? null : previous[previous.length-1];
        if (profile.japanese()) previous=japaneseContext(previous);
        int[] ids = context(previous);
        int last = ids.length == 0 ? 0 : ids[ids.length-1];
        if (!Arrays.equals(lastContext,ids) || useModel!=(probs!=null)) {
            hints = dialog.get(last);
            probs = useModel ? candidates.next(ids) : null;
            lastContext = ids;
        }
        Result result = new Result();
        Top top = new Top();
        String typed = ScriptInput.compose(code, raw), prefix = ScriptInput.strokes(code,raw);
        boolean japanese = profile.japanese(), ko = profile.korean(), latin = !ko && !japanese;
        String plain = latin ? raw.toLowerCase(Locale.ROOT) : "";
        boolean deliberate = latin && !prefix.equals(plain);
        boolean exact = false;
        double bestFull = -1;
        result.conversion = typed;
        int length = prefix.length();
        if (length == 0) {
            for (int i=2; i<candidates.size; i++) {
                Entry e = entries[i];
                top.add(e,chance(e,last,false)*boost(e.word,learned));
            }
            int[] next = pairs[last];
            if (next != null) for (int j=0; j<next.length; j+=2) {
                if (next[j] < candidates.size) continue;
                Entry e = entries[next[j]];
                top.add(e,chance(e,last,false)*boost(e.word,learned));
            }
            if (hints!=null) for (int j=0; j<hints.length; j+=2) {
                int id=hints[j];
                if (id<candidates.size || pair(last,id)>0) continue;
                Entry e=entries[id];
                top.add(e,chance(e,last,false)*boost(e.word,learned));
            }
            for (String w : learned.keySet()) {
                int i = wordId(w);
                if (i >= candidates.size && pair(last,i)==0 && dialogWeight(i)==0)
                    top.add(entries[i],chance(entries[i],last,false)*boost(w,learned));
            }
        } else {
            boolean closedN = japanese && (profile.kana() || raw.endsWith("nn") || raw.endsWith("n'"));
            for (int i=lower(prefix); i<order.length && order[i].key.startsWith(prefix); i++) {
                Entry e = order[i];
                if (closedN && !e.reading.startsWith(typed)) continue;
                if (deliberate && !marksMatch(plain,e.reading,false)) continue;
                boolean full = e.key.length()==length;
                if (!full && !complete) continue;
                double personal = boost(e.word,learned);
                double value = chance(e,last,true);
                if (full) {
                    exact = true;
                    // A Hangul syllable may still change when the next vowel moves
                    // its final consonant. Avoid a large exact-match bonus mid-word.
                    if (ko && length < 6 && personal == 1) {
                        if (last == 0) value *= length <= 2 ? .4 : length == 3 ? 1.1 : 1.5;
                        // Longer-context packs assign more mass to continuations.
                        // Restore complete spellings once the onset is unambiguous.
                        else value *= length <= 3 ? .9 : candidates.window > 8 ? 3.5 : 2;
                    } else value = (value + (length < 4 ? .000005 : .00004))*exactWeight(length,japanese,ko);
                    if (latin && e.word.equalsIgnoreCase(typed)) value *= 1.45;
                } else if (latin && e.word.regionMatches(true,0,typed,0,typed.length())) value *= 1.3;
                if (personal > 1) value = Math.max(.0003,value)*personal;
                if (japanese && full && value > bestFull) {
                    bestFull = value;
                    result.conversion = e.word;
                }
                top.add(e,value);
            }
            if (ko && length >= 2 && length <= 9 && ScriptInput.initialsOnly(prefix)) {
                for (int i=lower(prefix,true); i<byInitials.length; i++) {
                    Entry e = byInitials[i];
                    if (!e.initials.startsWith(prefix)) break;
                    if ((complete || e.initials.length()==length) && !e.key.startsWith(prefix))
                        top.add(e, chance(e,last,true)*boost(e.word,learned)
                                * (e.initials.length()==length ? 3 : 1));
                }
            }
            if (correction && latin && !exact && length >= 3 && length <= 25 && top.count < 8) {
                for (int i=2; i<entries.length; i++) {
                    Entry e = entries[i];
                    if (near(prefix,e.key) && !e.key.startsWith(prefix)
                            && (!deliberate || marksMatch(plain,e.reading,true)))
                        top.add(e,Math.min(.00065,chance(e,last,true)*.22)*boost(e.word,learned));
                }
            }
        }
        for (int j=0; j<top.count; j++) {
            Entry e = top.best[j];
            String w = latin ? casing(e.word, raw) : e.word;
            if (!result.known.containsKey(w)) result.known.put(w,e.word);
            if (!result.words.contains(w)) result.words.add(w);
        }
        if (japanese) {
            // If part of a romaji syllable is still visible, keep every key intact.
            // A short reading with a stronger completion can be selected explicitly.
            if (exact && length <= 3 && !result.words.isEmpty()
                    && !result.words.get(0).equals(result.conversion)) result.conversion=typed;
            if (!exact && length > 1 && !unresolved(typed)) {
                Entry abbreviated = length >= 4 ? shortReadings.get(prefix) : null;
                String converted = abbreviated == null ? convert(typed) : abbreviated.word;
                if (!converted.isEmpty() && !converted.equals(typed)) {
                    result.conversion = converted;
                    // Multiword conversion is useful on a complete phrase. Avoid letting
                    // a speculative segmentation eclipse a strong prefix suggestion.
                    insert(result.words,converted,abbreviated != null || top.count == 0
                            || top.scores[0] < .00015 ? 0 : 2);
                }
            }
            insert(result.words,typed,1);
            insert(result.words,ScriptInput.kana(typed,true),3);
        } else {
            // A transient jongseong or a few consonants are often just an unfinished
            // syllable. Keep the literal selectable and leave Space entirely literal.
            boolean fragment = ko && !exact && complete && !typed.isEmpty();
            char tail = fragment ? typed.charAt(typed.length()-1) : 0;
            boolean jamo = tail >= 'ㄱ' && tail <= 'ㅣ';
            insert(result.words,typed,jamo ? 5 : fragment && length <= 3 ? 4 : 1);
        }
        if (code.equals(interests.language)) {
            if (prefix.isEmpty()) {
                List<InterestLexicon.Entry> following=interests.after(lastWord);
                if (following.isEmpty() && japanese && previous.length>0)
                    following=interests.after(previous[previous.length-1]);
                int at=1;
                for (InterestLexicon.Entry term:following) {
                    insert(result.words,term.word,at);
                    result.known.put(term.word,term.word);
                    if ((at+=2)>5) break;
                }
            } else {
                int added=0;
                for (InterestLexicon.Hit hit:interests.lookup(prefix,lastWord,complete)) {
                    InterestLexicon.Entry term=hit.entry;
                    if (deliberate && !marksMatch(plain,term.reading,false)) continue;
                    if (japanese && raw.endsWith("n'") && !term.reading.startsWith(typed)) continue;
                    String w=latin ? casing(term.word,raw) : term.word;
                    // No speculative completion can replace a Space conversion. A
                    // known reading keeps its conversion unless explicitly learned.
                    boolean convert=japanese && hit.exact && !unresolved(typed)
                            && !exact && added==0 && length>2;
                    int at=convert || hit.exact && w.equals(typed) && length>=3 ? 0
                            : hit.exact || hit.related || boost(term.word,learned)>1 ? 1 : length>=3 ? 2 : 4;
                    if (convert) result.conversion=w;
                    insert(result.words,w,at+2*added);
                    result.known.put(w,term.word);
                    if (++added==3) break;
                }
            }
            while (result.words.size()>LIMIT+2) result.words.remove(result.words.size()-1);
        }
        if (allowEmoji && length > 0 && (!latin || length >= 2)) {
            List<String> values = emoji.get(prefix);
            if (values != null) {
                result.emojis.addAll(values);
                Collections.sort(result.emojis, new java.util.Comparator<String>() {
                    public int compare(String a,String b) {
                        return Double.compare(boost(b,learned),boost(a,learned));
                    }
                });
                result.emojiPosition=boost(result.emojis.get(0),learned)>1 ? 1
                        : ko && length<4 && complete ? 5 : 2;
                result.placeEmoji();
            }
        }
        if (wantKeys) result.prior = profile.priors(alphabet,keyProbabilities(ids,previous,prefix,top,probs));
        return result;
    }

    private float[] keyProbabilities(int[] ids, String[] previous, String prefix, Top top, float[] words) {
        StringBuilder history = new StringBuilder();
        for (int i=0; i<ids.length; i++) {
            if (ids[i] >= 2) history.append(entries[ids[i]].key);
            else history.append(ScriptInput.fold(code,previous[previous.length-ids.length+i]));
            if (!code.equals("ja")) history.append(' ');
        }
        String strokes = history.append(prefix).toString().toLowerCase(Locale.ROOT);
        int[] codes = new int[Math.min(strokes.length(),keyNet.window)];
        for (int i=0; i<codes.length; i++)
            codes[i] = alphabet.indexOf(strokes.charAt(strokes.length()-codes.length+i)) + 2;
        float[] p = keyNet.next(codes);
        if (prefix.isEmpty()) {
            // Only use probabilities already computed for this context. In
            // particular, a dictionary-off request must not use cached words.
            if (ids.length>0 && initialKeys!=null && words!=null) {
                float[] first=new float[p.length];
                float sum=0;
                for (int i=0;i<initialKeys.length;i++) {
                    int k=initialKeys[i];
                    if (k<0) continue;
                    first[k]+=words[i];
                    sum+=words[i];
                }
                float w=code.equals("ko") ? .60f : .80f;
                if (sum>0) for (int k=0;k<p.length;k++)
                    p[k]=(1-w)*p[k]+w*first[k]/sum;
            }
            return p;
        }
        float[] lex = new float[p.length];
        double sum = 0;
        for (int i=0; i<top.count; i++) {
            Entry e = top.best[i];
            if (e.key.length() <= prefix.length() || !e.key.startsWith(prefix)) continue;
            int k = alphabet.indexOf(Character.toLowerCase(e.key.charAt(prefix.length())));
            if (k < 0) continue;
            double v = top.scores[i];
            lex[k] += v;
            sum += v;
        }
        if (sum>0) for (int j=0; j<p.length; j++) p[j] = (float)(.76*p[j]+.24*lex[j]/sum);
        return p;
    }
}
