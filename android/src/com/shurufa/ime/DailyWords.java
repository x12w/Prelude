package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** Closed-vocabulary whole-word probabilities. The cache belongs to one active
 * context, contains dictionary IDs only and is discarded on session changes. */
final class DailyWords implements AutoCloseable {
    private final boolean chinese;
    private final RecurrentNetwork network;
    private final DailyAttention attention;
    final int window;
    final int vocabularyTag;
    private final String[] labels;
    private final byte[] vocabulary;
    private DailyLinks links;
    private DailyTails tails;
    private DailyLetters letters;
    private final HashMap<String,Integer> ids = new HashMap<>();
    private int[] last;
    private Scores scores;
    private final DailyPaths.Cache paths=new DailyPaths.Cache();
    private boolean closed;

    DailyWords(InputStream asset, boolean chinese) throws IOException {
        this.chinese = chinese;
        DataInputStream in = new DataInputStream(new BufferedInputStream(asset, 65536));
        if (in.readInt() != 0x504c5731 || in.readUnsignedShort() != (chinese ? 0x7a68 : 0x656e))
            throw new IOException("PLW1 language");
        int n = in.readInt(), size = chinese ? 16384 : 12288;
        if (n < size || n > 256*1024) throw new IOException("PLW1 labels");
        byte[] data = new byte[n];
        in.readFully(data);
        try { vocabulary=MessageDigest.getInstance("SHA-256").digest(data); }
        catch (NoSuchAlgorithmException unavailable) { throw new IOException(unavailable); }
        // A malformed UTF-8 sequence produces a replacement character which
        // cannot pass either language's vocabulary check.
        String vocabularyText=new String(data,"UTF-8");
        vocabularyTag=vocabularyText.hashCode();
        labels = vocabularyText.split("\n");
        if (labels.length != size-2 || data[n-1] != '\n' || data[n-2] == '\n')
            throw new IOException("PLW1 label count");
        Pattern word = Pattern.compile(chinese ? "[一-鿿]{1,5}" : "[a-z]+(?:'[a-z]+)?");
        for (int i=0; i<labels.length; ++i) {
            String w = labels[i];
            if (w.length()>24 || !word.matcher(w).matches() || ids.put(w,i+2)!=null)
                throw new IOException("PLW1 label");
        }
        int magic=in.readInt();
        if (magic==DailyAttention.MAGIC || magic==DailyAttention.LEXICAL || magic==DailyAttention.PATHS) {
            network=null;
            attention=new DailyAttention(in,size,magic);
            window=attention.window;
        } else {
            if (magic != RecurrentNetwork.MAGIC) throw new IOException("PLW1 model");
            network = chinese ? new RecurrentNetwork(in,size,128,192,32,false)
                              : new RecurrentNetwork(in,size,96,160,16,false);
            attention=null;
            window=network.window;
        }
        if (!chinese) letters=new DailyLetters(labels,null);
    }

    // Build the Chinese index on the decoder worker with the public readings
    // for this dictionary. Touch handling only uses the resulting small array.
    void readings(Engine han) {
        if (!closed && chinese) letters=new DailyLetters(labels,han);
    }

    synchronized void loadLinks(InputStream asset) throws IOException {
        if (closed || !chinese) throw new IOException("PLS1 needs an active Chinese vocabulary");
        links = new DailyLinks(asset,vocabulary,this);
        tails=canScorePaths() && links.wordEndings() ? new DailyTails(this) : null;
        clear();
    }

    String word(int id) { return labels[id-2]; }

    int id(String text) {
        Integer i=ids.get(text);
        return i==null ? 1 : i;
    }

    // Discard a retracted topic in both the model and distant word links.
    // Leave ordinary commas and short negations inside the sentence.
    private static final String[] REPAIRS={
        "说错了","写错了","记错了","打错了","弄错了","口误了","更正一下","纠正一下",
        "准确地说","不对，","不对,","换个话题","另外一件事"
    };

    static int topicStart(String text) {
        int start=0;
        for (String marker:REPAIRS) {
            int i=text.lastIndexOf(marker);
            if (i>=0) start=Math.max(start,i+marker.length());
        }
        int but=text.lastIndexOf("而是");
        if (but>start && text.lastIndexOf("不是",but)>=start) start=but+2;
        return start;
    }

    private static boolean digit(char c) {
        return c>='0' && c<='9' || c>='０' && c<='９';
    }

    private static boolean latin(char c) {
        return c>='a' && c<='z' || c>='A' && c<='Z';
    }

    // A short English insertion inside Chinese text acts like one unknown
    // word. Require preceding Chinese and never bridge URLs or identifiers.
    private static int insertion(String text,int start,int end) {
        int at=end;
        for (int words=0; words<3; words++) {
            int last=at;
            while (at>=start && latin(text.charAt(at))) --at;
            if (last-at>12 || end-at>20) return -1;
            int first=at+1;
            while (at>=start && text.charAt(at)==' ') --at;
            if (at<start) return -1;
            char c=text.charAt(at);
            if (c>='一' && c<='鿿') return first;
            if (!latin(c)) return -1;
        }
        return -1;
    }

    private static boolean quantity(String text, int after) {
        return after<text.length() && ("月日点分时秒天周个元年次号块倍部位条支辆岁件张台米本趟份班期层家斤包只人"
                .indexOf(text.charAt(after))>=0 || text.startsWith("小时",after) || text.startsWith("左右",after));
    }

    private int[] encode(String context) {
        int[] input = new int[chinese && links!=null ? Engine.CONTEXT_CHARS : window];
        int n = input.length;
        if (chinese) {
            boolean hasHan=false;
            int start=topicStart(context);
            for (int i=context.length()-1; i>=start && n>0; i--) {
                char c=context.charAt(i);
                if (c>='一' && c<='鿿') {
                    input[--n]=id(String.valueOf(c));
                    hasHan=true;
                } else if (latin(c)) {
                    int first=insertion(context,start,i);
                    if (first<0 || n<2) break;
                    // Two unknown character IDs, regardless of length or case.
                    // There are no literal letters in the token cache.
                    input[--n]=1;
                    input[--n]=1;
                    i=first;
                } else if (digit(c) && quantity(context,i+1)) {
                    // Retain the topic before a short time or quantity. Never
                    // put the value in our cache or span a longer identifier.
                    int end=i;
                    while (i>start && digit(context.charAt(i-1))) --i;
                    if (end-i>=2) break;
                    input[--n]=id(end==i ? "几" : "十");
                } else if ("，,、：:".indexOf(c)>=0) input[--n]=1;
                else if (" \t“”‘’「」『』《》".indexOf(c)<0) break;
            }
            if (!hasHan) return null;
        } else {
            // Input is already a bounded sequence of normalized words.
            for (int end=context.length(); end>0 && n>0;) {
                int at=context.lastIndexOf(' ',end-1)+1;
                input[--n]=id(context.substring(at,end));
                end=at-1;
            }
        }
        return n==input.length ? null : Arrays.copyOfRange(input,n,input.length);
    }

    Scores next(String context) { return next(context,true); }

    /** One preceding sentence, only within the same visible editor prefix.
     * Do not cache this text, merge sentences in the LM, or cross a newline.
     * Recompute even if the current sentence hit the ordinary score cache. */
    synchronized Map<String,Double> earlier(String text,Scores current) {
        if (current==null || current!=scores || links==null || !links.wordEndings()
                || last.length<3 || last.length>Engine.CONTEXT_CHARS-4) return null;
        int split=text.length()-last.length-1;
        if (split<3 || "。！？；?!;".indexOf(text.charAt(split))<0 || topicStart(text)>split) return null;
        int han=0;
        for (int i=split+1;i<text.length();i++) {
            char c=text.charAt(i);
            if (c>='一' && c<='鿿') han++;
            else if ("，,、".indexOf(c)<0) return null;
        }
        if (han<3) return null;
        int[] prior=encode(text.substring(0,split));
        if (prior==null || prior.length<3 || prior.length+1+last.length>Engine.CONTEXT_CHARS) return null;
        int[] joined=Arrays.copyOf(prior,prior.length+1+last.length);
        joined[prior.length]=1;
        System.arraycopy(last,0,joined,prior.length+1,last.length);
        return links.earlier(joined,prior.length,text.substring(split+1),this,current);
    }

    synchronized Scores next(String context,boolean complete) {
        if (closed || context==null || context.isEmpty()) return null;
        int[] input=encode(context);
        if (input==null) return null;
        int rows=complete && tails!=null ? tails.positions(input) : 1;
        if (!Arrays.equals(last,input) || rows>1 && scores.tail==null) {
            // Local syntax and longer-range topic evidence have different
            // useful spans. Keep the longer input as the cache key, including
            // when only the earlier topic changes.
            int keep=links==null ? input.length : links.localWindow(input.length);
            int[] local=keep==input.length ? input : Arrays.copyOfRange(input,input.length-keep,input.length);
            float[] all=rows>1 ? attention.next(local,this,rows) : null;
            float[] mass=all==null ? forward(local) :
                    Arrays.copyOfRange(all,all.length-labels.length,all.length);
            if (mass==null) return null;
            if (links!=null) links.adjust(input,this,mass);
            scores=new Scores(mass,input.length);
            if (all!=null) {
                scores.tail=tails.suggest(this,input,all,rows);
                // Same suffix rule as the lexical input. A match is a
                // boundary cue, never a hard segmentation decision.
                long[] suffix=DailyAttention.lexicalIds(input,Math.max(0,input.length-5),this);
                scores.boundary=suffix[suffix.length-1]!=input[input.length-1];
            }
            if (links!=null) links.lookup(input,this,scores);
            last=input;
        }
        return scores;
    }

    // Never start an inference from the touch path. Use only a matching
    // prediction already made for the currently displayed candidate list.
    synchronized Scores cached(String context) {
        if (closed || scores==null || context==null || context.isEmpty()) return null;
        return Arrays.equals(last,encode(context)) ? scores : null;
    }

    boolean canScorePaths() { return attention!=null && attention.paths; }

    synchronized double[] paths(String context,String[] texts,int span) {
        if (closed || attention==null || !attention.paths) return null;
        if (context.isEmpty()) return DailyPaths.score(attention,this,new int[0],texts,span,paths);
        int[] input=encode(context);
        return input==null || input.length<3 ? null : DailyPaths.score(attention,this,input,texts,span,paths);
    }

    synchronized void clear() {
        last=null;
        scores=null;
        paths.clear();
        if (network!=null) network.clear();
    }

    float[] forward(int[] input) {
        return attention==null ? network.next(input) : attention.next(input,this);
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed=true;
        clear();
        links=null;
        tails=null;
        letters=null;
        if (attention!=null) attention.close();
    }

    final class Scores {
        private final float[] p;
        final String[] top = new String[32];
        final HashMap<String,Double> near=new HashMap<>(), far=new HashMap<>();
        final HashMap<String,Double> endings=new HashMap<>();
        HashMap<String,Double> tail;
        private boolean boundary;

        final int length;

        Scores(float[] probabilities, int length) {
            this.length=length;
            p=probabilities;
            int[] at=new int[top.length];
            int count=0;
            for (int i=0; i<p.length; i++) {
                if (count==at.length && p[i]<=p[at[count-1]]) continue;
                int j=Math.min(count,at.length-1);
                while (j>0 && p[i]>p[at[j-1]]) { at[j]=at[j-1]; j--; }
                at[j]=i;
                if (count<at.length) count++;
            }
            for (int j=0; j<top.length; j++) top[j]=labels[at[j]];
        }

        // Tune on a fixed validation split. A whole multi-character selection
        // can save more keys than a highly frequent one-character alternative.
        double weight(String word) { return weight(word,1); }

        // The Chinese spelling index already stores this model's label.
        double indexedWeight(int label) {
            return weight(labels[label-2],1,p[label-2]);
        }

        private double weight(String word,double strength) {
            return weight(word,strength,probability(word));
        }

        private double weight(String word,double strength,double raw) {
            Double local=near.get(word), cue=far.get(word), ending=endings.get(word);
            double mass=raw + strength*((local==null ? 0 : .25*local) + (cue==null ? 0 : .30*cue))
                    + (ending==null ? 0 : .5*ending);
            return word.length()>1 ? 2*mass : mass;
        }

        double nextWeight(String word) {
            Double remaining=tail==null ? null : tail.get(word);
            // Discount single-character associations after a recognized
            // term unless the word model also predicts that missing letter.
            // Typed candidates keep the full strength of their evidence.
            double strength=boundary && remaining==null && word.length()==1 ? .10 : 1;
            return weight(word,strength)+(remaining==null ? 0 : remaining);
        }

        // Project probability onto the key following the actual prefix.
        // Keep the unnormalized mass so rare prefixes carry little weight.
        float[] keyMass(Engine han,String prefix,boolean nine) {
            if (length<1 || letters==null || chinese!=(han!=null)
                    || prefix.length()>=DailyLetters.WIDTH || prefix.contains("'")) return null;
            boolean abbreviated=han!=null && !nine && Engine.isPureInitials(prefix);
            boolean useInitials=abbreviated && han.enhanceIncomplete;
            boolean ambiguous=prefix.length()==1 || prefix.equals("zh") || prefix.equals("ch") || prefix.equals("sh");
            if (abbreviated && !ambiguous && !useInitials) return null;
            double share=!useInitials ? 0 : ambiguous ? .34+.48*han.initialKeyPreference : 1;
            float[] keys=letters.mass(p,prefix,nine,share,links==null ? null : links.onsets,
                    chinese && han.enhanceIncomplete);
            if (keys!=null && chinese && prefix.isEmpty()) {
                // On the first stroke many unrelated words share an onset.
                // Retain the stronger signal of the most likely continuations.
                for (int j=0;j<keys.length;j++) keys[j]*=.25f;
                for (String word:top) {
                    int j=id(word)-2;
                    letters.addFirst(keys,j,nine,.75f*p[j]);
                }
                // The cursor may already be inside a word. Use only the keys
                // of its missing suffix, with less weight than the word model.
                firstKeys(keys,tail,nine,.18f);
                firstKeys(keys,endings,nine,.135f);
                firstKeys(keys,near,nine,.05f);
                firstKeys(keys,far,nine,.05f);
            }
            // The fixed softmax omits some ordinary dictionary words. A
            // local continuation contributes only if its spelling still fits.
            if (chinese) for (Map.Entry<String,Double> entry:near.entrySet()) {
                String word=entry.getKey();
                if (id(word)>1) continue;
                int full=share<1 ? han.nextPublicKey(word,prefix,nine,false) : -1;
                int init=share>0 ? han.nextPublicKey(word,prefix,false,true) : -1;
                if (full<0 && init<0) continue;
                if (keys==null) keys=new float[nine ? 8 : 26];
                double mass=entry.getValue()*(prefix.isEmpty() ? .35 : .25);
                if (full>=0) keys[full]+=(1-share)*mass;
                if (init>=0) keys[init]+=share*mass;
            }
            return keys;
        }

        private void firstKeys(float[] keys,Map<String,Double> terms,boolean nine,float factor) {
            if (terms==null) return;
            for (Map.Entry<String,Double> item:terms.entrySet()) {
                String text=item.getKey();
                int term=id(text);
                // A displayed suffix need not have its own dictionary entry.
                if (term<2 && text.length()>1) term=id(text.substring(0,1));
                if (term>=2) letters.addFirst(keys,term-2,nine,factor*item.getValue().floatValue());
            }
        }

        double probability(String word) {
            int i=id(word);
            return i<2 ? 0 : p[i-2];
        }
    }
}
