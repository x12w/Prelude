package com.shurufa.ime;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/** PCT1/PCT2. Extra senses and sparse topic evidence for authenticated Chinese selections.
 *  Not an overlay: no additions to direct spelling, learning or the automatic beam. */
final class TopicIndex {
    private static final Pattern ID=Pattern.compile("[a-z][a-z0-9]*(?:-[a-z0-9]+)*");
    private final Map<String,Profile> profiles=new HashMap<>();
    private final float[] firstKey=new float[33], secondKey=new float[33];

    final PrefixModel prefix;

    private static void check(boolean ok) throws IOException {
        if (!ok) throw new IOException("invalid topic index");
    }

    private static String string(DataInputStream in,int limit) throws IOException {
        int size=in.readUnsignedShort();
        check(size>0 && size<=limit);
        byte[] bytes=new byte[size];
        in.readFully(bytes);
        String s=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        for (int i=0;i<s.length();i++) check(!Character.isISOControl(s.charAt(i)));
        return s;
    }

    private static boolean han(int c) { return c>='一' && c<='鿿'; }

    private static final class Cues {
        private final int[] keys;
        private final byte[] affinity;
        // Keys are unsigned 16-bit characters or two packed characters.
        // Bias them once so API 23 can use a signed binary search.
        Cues(DataInputStream in,int count) throws IOException {
            check(count<=512);
            keys=new int[count];
            affinity=new byte[count];
            for (int i=0;i<count;i++) {
                int key=in.readInt();
                check(han(key&65535) && (key>>>16==0 || han(key>>>16)));
                keys[i]=key^Integer.MIN_VALUE;
                affinity[i]=in.readByte();
                check(affinity[i]!=0 && (i==0 || keys[i]>keys[i-1]));
            }
        }

        private int lookup(int key) {
            int i=Arrays.binarySearch(keys,key^Integer.MIN_VALUE);
            return i<0 ? 0 : affinity[i]&255;
        }

        // The single most specific association avoids counting the same
        // word once as a pair and twice as its component characters.
        double related(String left) {
            int best=0,c=0;
            for (int j=left.length()-1;j>=0;j--) {
                int first=left.charAt(j);
                if (han(first)) {
                    best=Math.max(best,lookup(first));
                    if (c!=0) best=Math.max(best,lookup((first<<16)|c));
                    c=first;
                } else c=0;
            }
            return best/255.;
        }

        // A bare character shared with another topic is weaker than a
        // distinctive phrase. Do not let repeated characters cast extra votes.
        double specific(String left) {
            int pair=0, single=0, last=0;
            for (int i=left.length()-1;i>=0;i--) {
                int c=left.charAt(i);
                if (!han(c)) { last=0; continue; }
                single=Math.max(single,lookup(c));
                if (last!=0) pair=Math.max(pair,lookup((c<<16)|last));
                last=c;
            }
            return (.35*single+.84*pair)/16.;
        }

        double evidence(String left) {
            double best=0, second=0;
            int last=0;
            for (int i=left.length()-1;i>=0;i--) {
                int c=left.charAt(i);
                if (!han(c)) { last=0; continue; }
                int pair=last==0 ? 0 : lookup((c<<16)|last);
                double amount=Math.max(lookup(c),pair)/(16.+.6*(left.length()-1-i));
                if (amount>best) { second=best;best=amount; }
                else if (amount>second) second=amount;
                last=c;
            }
            return best+.5*second;
        }
    }

    private static final class Profile {
        final String digest;
        final WordPack.Term[] extra;
        final Cues[] cues;
        final Cues anchors;
        final int subject, offset;

        double typed(String left,PrefixModel.Clues clues,double[] dense,boolean multiple) {
            double strongest=0, association=0;
            for (int i=0;i<cues.length;i++) {
                dense[i]=clues.evidence(offset+i);
                strongest=Math.max(strongest,dense[i]);
                if (multiple) association=Math.max(association,cues[i].related(left));
            }
            // Normalize the maximum over many senses. A large vocabulary
            // has more chances to match a short clue even on unrelated input.
            double scale=1+.07*Math.log1p(cues.length);
            return anchors.specific(left)+.4*clues.evidence(subject)
                    +1.4*(strongest+.65*Math.min(4,13*association))/scale;
        }

        // A cue can evoke a subject without repeating a dictionary headword.
        // Use only the strongest association; several senses often describe
        // the same idea. Keep this distinct from literal mentions.
        double context(String left,boolean multiple) {
            double direct=anchors.evidence(left);
            if (!multiple) return direct;
            double best=0;
            for (Cues c:cues) best=Math.max(best,c.related(left));
            return direct+Math.min(3.5,14*Math.max(0,best-.07));
        }

        Profile(DataInputStream in,String tag,String[] words,String[] readings,int subject,int offset) throws IOException {
            this.subject=subject;
            this.offset=offset;
            byte[] sha=new byte[32];
            in.readFully(sha);
            StringBuilder hex=new StringBuilder();
            for (byte b:sha) hex.append(Integer.toHexString(256|(b&255)).substring(1));
            digest=hex.toString();
            int count=in.readUnsignedShort(), n=in.readUnsignedShort();
            check(count<=512 && count<=words.length && n<=176);
            extra=new WordPack.Term[count];
            cues=new Cues[count];
            for (int i=0;i<count;i++) {
                int id=in.readUnsignedShort();
                check(id<words.length && (i==0 || words[id].compareTo(extra[i-1].word)>0));
                WordPack.Term t=new WordPack.Term(words[id],readings[id],1);
                t.topic=tag;
                t.gloss=string(in,512);
                extra[i]=t;
                cues[i]=new Cues(in,in.readUnsignedShort());
            }
            anchors=new Cues(in,n);
        }
    }

    TopicIndex(InputStream stream) throws IOException {
        DataInputStream source=new DataInputStream(new BufferedInputStream(stream));
        int magic=source.readInt();
        check(magic==0x50435431 || magic==0x50435432);
        int size=source.readInt(), checksum=source.readInt();
        check(size>0 && size<=2*1024*1024);
        byte[] data=new byte[size];
        source.readFully(data);
        CRC32 crc=new CRC32();
        crc.update(data);
        check(source.read()==-1 && (int)crc.getValue()==checksum);
        DataInputStream in=new DataInputStream(new ByteArrayInputStream(data));
        int count=in.readUnsignedShort(), n=in.readUnsignedShort();
        check(count>0 && count<=1024 && n<=8192);
        for (float[] coef:new float[][]{firstKey,secondKey}) for (int j=0;j<coef.length;j++) {
            coef[j]=in.readFloat();
            check(Math.abs(coef[j])<16);
        }
        String[] words=new String[n], readings=new String[n];
        for (int i=0;i<n;i++) {
            String w=words[i]=string(in,24);
            String py=readings[i]=string(in,56);
            check(w.length()>=2 && w.length()<=8 && WordPack.validReading(w,py));
            for (int j=0;j<w.length();j++) check(han(w.charAt(j)));
            check(i==0 || w.compareTo(words[i-1])>0 || w.equals(words[i-1]) && py.compareTo(readings[i-1])>0);
        }
        int offset=count;
        for (int i=0;i<count;i++) {
            String id=string(in,64);
            check(ID.matcher(id).matches() && !profiles.containsKey(id));
            Profile profile=new Profile(in,id,words,readings,i,offset);
            profiles.put(id,profile);
            offset+=profile.extra.length;
        }
        prefix=magic==0x50435432 ? new PrefixModel(in,offset) : null;
        check(in.read()==-1);
    }

    // Binary log odds for one of the existing choices. The first two
    // positions contribute to the normalizer but are never moved.
    double logOdds(int index,boolean nine,Engine.Candidate c,DailyWords.Scores scores,
                   double support,long frequency,boolean repeated,double semantic) {
        double n=Math.log(Math.max(1,scores.length));
        double pos=Math.log(index+1);
        double p=Math.log(.00003+scores.weight(c.text));
        double raw=Math.log(.00003+scores.probability(c.text));
        double score=Math.max(-14,Math.min(0,c.score));
        double lm=Math.max(-13,Math.min(0,c.lmPart));
        double freq=Math.min(15,Math.log1p(frequency));
        double ev=Math.max(0,p+7);
        float[] w=c.consumed==2 ? secondKey : firstKey;
        double v=w[0]+w[2]*pos+w[3]*n+w[4]*p+w[5]*raw+w[6]*score+w[7]*lm+w[8]*freq
                +(c.reserveThird ? w[10] : 0)+(repeated ? w[11] : 0)+w[12]*semantic+w[13]*support
                +w[14]*ev+w[15]*Math.max(0,freq-10)+w[16]*Math.max(0,score+8)+(index==2 ? w[17] : 0)
                +w[27]*n*p+w[29]*ev*support+w[30]*ev*freq+w[31]*freq*support+w[32]*p*score;
        if (nine) v+=w[1]+w[19]*p+w[20]*support;
        if (c.text.length()>1) v+=w[9]+(nine?w[18]:0)+w[21]*p+w[22]*raw+w[23]*pos
                +w[24]*support+w[25]*score+(repeated?w[26]:0)+w[28]*n;
        return v;
    }

    static final class Match {
        final WordPack.Topic topic;
        final Profile profile;
        final double[] common;
        final double[] likeness;
        double interest, spellSimilarity;
        int compatible;
        double lexical;
        double typedScore;
        double alias;
        double evidence;
        boolean mentioned;

        Match(WordPack.Topic topic,Profile profile) {
            this.topic=topic;
            this.profile=profile;
            common=profile==null ? null : new double[profile.extra.length];
            likeness=profile==null ? null : new double[profile.extra.length];
        }
    }

    static final class Posting {
        final Match match;
        final WordPack.Term term;

        final Cues words;
        final int index;
        Posting(Match match,WordPack.Term term,Cues words,int index) {
            this.index=index;
            this.match=match;
            this.term=term;
            this.words=words;
        }
        double related(String left) { return words.related(left); }
        double strength() { return match.common[index]; }
        double likeness() { return match.likeness[index]; }
    }

    static boolean starts(String spelling,String code,boolean nine) {
        if (code.length()>spelling.length()) return false;
        if (!nine) return spelling.startsWith(code);
        for (int i=0;i<code.length();i++) {
            if (KeyGeometry.t9Digit(spelling.charAt(i))!=code.charAt(i)) return false;
        }
        return true;
    }

    private static int pair(char a,char b) {
        if (a>='a' && a<='z' && b>='a' && b<='z') return (a-'a')*26+b-'a';
        if (a>='2' && a<='9' && b>='2' && b<='9') return 26*26+(a-'2')*8+b-'2';
        return -1;
    }

    private static int bin(char c) {
        return c>='a' && c<='z' ? c-'a' : c>='2' && c<='9' ? c-'2'+26 : -1;
    }

    // Worker-confined. Build postings once per install, only for the
    // verified selection. The two key maps point to the same senses.
    static final class Selection {
        private final List<Match> enabled=new ArrayList<>();
        private final Map<String,Match> topics=new HashMap<>();
        private final Map<String,List<Posting>> owners=new HashMap<>();
        private final List<List<Posting>> byKey=new ArrayList<>(34);
        private final List<Posting> all=new ArrayList<>();

        final PrefixModel prefix;

        private final List<List<WordPack.Term>> literals=new ArrayList<>();

        // Only materialize the two-stroke lookup on broad selections.
        // Store references to the verified catalog, never the editor text.
        private void index() {
            for (int i=0;i<26*26+8*8;i++) literals.add(new ArrayList<>());
            for (Match m:enabled) if (m.profile!=null) {
                for (WordPack.Term term:m.topic.entries) {
                    if (term.full.length()<2) continue;
                    char a=term.full.charAt(0),b=term.full.charAt(1);
                    literals.get(pair(a,b)).add(term);
                    literals.get(pair(KeyGeometry.t9Digit(a),KeyGeometry.t9Digit(b))).add(term);
                }
            }
        }

        Selection(PrefixModel prefix) {
            this.prefix=prefix;
            for (int i=0;i<34;i++) byKey.add(new ArrayList<>());
        }

        void add(WordPack.Topic topic,Profile p) {
            Match match=new Match(topic,p);
            enabled.add(match);
            topics.put(topic.id,match);
            if (p==null) return;
            for (int j=0;j<p.extra.length;j++) {
                WordPack.Term term=p.extra[j];
                Posting posting=new Posting(match,term,p.cues[j],j);
                all.add(posting);
                char c=term.initials.charAt(0);
                byKey.get(bin(c)).add(posting);
                byKey.get(bin(KeyGeometry.t9Digit(c))).add(posting);
                List<Posting> postings=owners.get(term.word);
                if (postings==null) owners.put(term.word,postings=new ArrayList<>());
                postings.add(posting);
            }
        }

        boolean verified(WordPack.Term term) {
            Match m=topics.get(term.topic);
            return m!=null && m.profile!=null;
        }

        // Only a verified catalog can contribute to the ambiguity of
        // this particular numeric shortcut. Never count full readings.
        private boolean shortcut(WordPack.Term term,int n) {
            return !term.official && term.topic!=null && term.full.length()>n && verified(term);
        }

        double crowding(List<WordPack.Term> matches,int n) {
            if (prefix==null || enabled.size()<=8 || matches.size()<=8) return 0;
            int count=0;
            String first=null;
            boolean mixed=false;
            for (WordPack.Term t:matches) if (shortcut(t,n)) {
                if (first==null) first=t.topic;
                else if (!first.equals(t.topic)) mixed=true;
                count++;
            }
            // Many terms from a single chosen subject are not evidence of
            // cross-pack interference. Keep the usual prior in that case.
            return !mixed || count<=8 ? 0 : Math.min(3.,2.2*Math.log((1.+count)/9.));
        }

        boolean ambiguous(WordPack.Term term,int n,String left) {
            return shortcut(term,n) && !owners.containsKey(term.word) && SemanticOffers.lexical(left,term)==0;
        }

        // Use the same evidence threshold as for admitting a subject
        // in a moderate selection. A recent literal mention also counts.
        boolean topical(WordPack.Term term) {
            Match m=topics.get(term.topic);
            return m!=null && (m.mentioned || m.evidence>=1.15);
        }

        boolean hasShared() { return !all.isEmpty(); }

        List<Posting> shared(String code) {
            if (code.isEmpty()) return all;
            int i=bin(code.charAt(0));
            return i<0 ? Collections.emptyList() : byKey.get(i);
        }

        // A recent complete term identifies its topic more reliably than
        // individual characters. Count only the most recent hit per topic.
        private void identify(WordPack pack,String left,Focus focus) {
            for (int end=left.length();end>1;end--) {
                for (int start=Math.max(0,end-8);start+1<end;start++) {
                    String s=left.substring(start,end);
                    WordPack.Term t=pack.byWord(s);
                    List<Posting> senses=owners.get(s);
                    if ((t==null && senses==null) || WordPack.suppressedWords.contains(s)) continue;
                    double weight=(1.5+Math.min(5,s.length()))/(1.+.05*(left.length()-end));
                    if (t!=null && t.topic!=null) {
                        focus.anchored=true;
                        mark(topics.get(t.topic),weight);
                    }
                    if (senses!=null) for (Posting alias:senses) mark(alias.match,weight);
                }
            }
        }

        private static void mark(Match match,double weight) {
            if (match==null || match.mentioned) return;
            match.mentioned=true;
            match.evidence+=weight;
        }

        void clearEvidence() {
            for (Match m:enabled) {
                m.mentioned=false;
                m.compatible=0;
                m.typedScore=m.lexical=m.alias=m.evidence=m.spellSimilarity=0;
                m.interest=0;
                if (m.common!=null) { Arrays.fill(m.common,0); Arrays.fill(m.likeness,0); }
            }
        }

        Focus focus(WordPack pack,String left) {
            return focus(pack,left,true);
        }

        Focus focus(WordPack pack,String left,boolean typed) {
            return focus(pack,left,typed,null);
        }

        Focus focus(WordPack pack,String left,boolean typed,SemanticModel.Query q) {
            Focus result=new Focus(this,typed);
            PrefixModel.Clues clues=typed && prefix!=null ? prefix.new Clues(left) : null;
            if (clues!=null) result.continuation=prefix.continuation(left);
            else if (prefix!=null) clearEvidence();
            for (Match m:enabled) {
                m.mentioned=false;
                if (m.profile==null) { m.evidence=0; continue; }
                m.evidence=clues==null ? m.profile.context(left,enabled.size()>1)
                        : m.profile.typed(left,clues,m.common,enabled.size()>1);
                if (clues!=null) {
                    m.interest=prefix.project(q,m.profile.subject);
                    double strongest=0;
                    for (int j=0;j<m.likeness.length;j++) {
                        m.likeness[j]=prefix.project(q,m.profile.offset+j);
                        strongest=Math.max(strongest,m.likeness[j]);
                    }
                    m.evidence+=.44*m.interest+.32*strongest;
                }
            }
            identify(pack,left,result);
            for (Match m:enabled) {
                // Cap searches through ordinary pack entries. Independently
                // keep keyed access to every declared sense in the selection.
                if (enabled.size()>8 && m.evidence<(enabled.size()>32 ? 2.2 : 1.15)) continue;
                result.offer(m);
            }
            return result;
        }
    }

    static final class Focus {
        final Match[] best=new Match[8];
        final Selection selection;
        final int active;
        boolean anchored;
        double continuation;

        final boolean typed;
        Focus(Selection s,boolean typed) { selection=s;active=s.enabled.size();this.typed=typed; }

        // Rerank subjects with actual matching spellings, without losing
        // the independent evidence from committed text in best[]. A posting
        // can refine the subject only when its full reading still fits.
        Match[] route(String code,boolean nine,SemanticModel.Query q,String left) {
            if (!typed || selection.prefix==null || code.length()<2 || active<2) return best;
            int group=pair(code.charAt(0),code.charAt(1));
            if (group<0) return best;
            for (Match m:selection.enabled) {
                m.compatible=0;
                m.typedScore=m.alias=m.lexical=m.spellSimilarity=0;
            }
            if (selection.literals.isEmpty()) selection.index();
            for (WordPack.Term t:selection.literals.get(group)) {
                if (!starts(t.full,code,nine) || WordPack.suppressedWords.contains(t.word)) continue;
                Match m=selection.topics.get(t.topic);
                if (m==null || m.profile==null) continue;
                m.compatible++;
                if (q!=null) {
                    m.lexical=Math.max(m.lexical,SemanticOffers.lexical(left,t));
                    // Bound word-vector work even when hundreds of packs
                    // are active. The normal candidate pass reuses these vectors.
                    if (selection.literals.get(group).size()<=160)
                        m.spellSimilarity=Math.max(m.spellSimilarity,q.topic(t));
                }
            }
            for (Posting p:selection.shared(code)) {
                if (!starts(p.term.full,code,nine) || WordPack.suppressedWords.contains(p.term.word)) continue;
                Match m=p.match;
                double value=0;
                if (q!=null) {
                    double affinity=q.topic(p.term);
                    if (!Double.isFinite(affinity)) continue;
                    value=.62*Math.max(-2,Math.min(4,affinity))
                            +.70*Math.min(4,13*p.related(left))+.9*p.strength()
                            +.55*SemanticOffers.lexical(left,p.term)+.54*p.likeness();
                }
                m.alias=Math.max(m.alias,3.25+value);
            }
            Match[] order=new Match[best.length];
            for (Match m:selection.enabled) {
                if (m.compatible==0 && m.alias==0) continue;
                // A positive cue for this particular reading is more
                // informative than a large dictionary with many matches.
                double prior=Math.max(0,Math.min(6,m.evidence));
                double concentration=Math.log1p(m.compatible/(1.+m.topic.entries.size()/64.));
                m.typedScore=.4*prior+m.alias+(m.alias>0 ? .2 : 1.)*concentration+.7*m.lexical
                        +(m.alias==0 ? .64*Math.max(0,m.spellSimilarity-.5*Math.log1p(m.compatible)) : 0);
                int i=0;
                while (i<order.length && order[i]!=null && order[i].typedScore>=m.typedScore) i++;
                if (i==order.length) continue;
                System.arraycopy(order,i,order,i+1,order.length-i-1);
                order[i]=m;
            }
            return order[0]==null ? best : order;
        }

        // A high scoring shared sense can displace a subject in
        // the keyed list. Keep up to two text-supported subjects in the
        // native search on very ambiguous prefixes.
        Match[] nativeSubjects(Match[] routed) {
            if (active<=8 || best[0]==null || routed==best) return routed;
            Match[] nativeOrder=new Match[routed.length];
            int size=0;
            for (int i=0;i<2;i++) {
                Match m=best[i];
                if (m!=null && m.compatible!=0) nativeOrder[size++]=m;
            }
            for (Match m:routed) {
                if (m==null || size==nativeOrder.length) break;
                if (m.compatible!=0 && m!=best[0] && m!=best[1]) nativeOrder[size++]=m;
            }
            return nativeOrder;
        }

        void offer(Match m) {
            int at=0;
            while (at<best.length && best[at]!=null && best[at].evidence>=m.evidence) at++;
            if (at==best.length) return;
            System.arraycopy(best,at,best,at+1,best.length-at-1);
            best[at]=m;
        }
    }

    // The package ID alone is insufficient. A newer download can change
    // its meanings. Unmatched profiles get no extra senses or learned cues.
    Selection bind(WordPack pack) {
        if (pack.selectedTopics.isEmpty()) return null;
        Selection selection=new Selection(prefix);
        boolean matched=false;
        for (WordPack.Topic topic:pack.selectedTopics) {
            Profile p=profiles.get(topic.id);
            if (p!=null && !p.digest.equals(topic.digest)) p=null;
            matched|=p!=null;
            selection.add(topic,p);
        }
        return matched ? selection : null;
    }
}
