package com.shurufa.ime;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import java.util.zip.CRC32;

/** Isolate the index from direct pack entries, the literal beam and the user's history. */
public final class TopicIndexTest {
    private static int checks;
    private static final String LEFT="我这两天就在练", WORD="鬼步";

    private static void check(boolean ok,String label) {
        if (!ok) throw new AssertionError(label);
        checks++;
    }

    private static byte[] bytes(String text) { return text.getBytes(StandardCharsets.UTF_8); }

    private static InterestCatalog.Content pack(String id,String word,String py,int weight) throws IOException {
        String row=word+"\t"+py+"\t"+weight+"\n";
        String terms="PreludeWords1\t1\t1\t"+WordPack.sha256(bytes(row))+"\n"+row;
        byte[] data=bytes("PreludeInterest1\t"+id+"\t"+bytes(terms).length+"\n"+terms);
        InterestCatalog.Item item=new InterestCatalog.Item(new String[]{id,"例子",id,"测试","词","1",
                "1",""+data.length,WordPack.sha256(data),word+":"+py});
        return new InterestCatalog.Content(item,data);
    }

    private static WordPack select(WordPack local,InterestCatalog.Content... topics) {
        Map<String,InterestCatalog.Content> all=new LinkedHashMap<>();
        for (InterestCatalog.Content c:topics) all.put(c.item.id,c);
        return InterestCatalog.selection(all,all.keySet()).merge(local,WordPack.EMPTY);
    }

    private static void field(DataOutputStream out,String value) throws IOException {
        byte[] b=bytes(value);
        out.writeShort(b.length);
        out.write(b);
    }

    private static void checksum(byte[] raw) {
        CRC32 crc=new CRC32();
        crc.update(raw,12,raw.length-12);
        ByteBuffer.wrap(raw).putInt(8,(int)crc.getValue());
    }

    private static byte[] fixture(InterestCatalog.Content... topics) throws IOException {
        ByteArrayOutputStream buf=new ByteArrayOutputStream();
        DataOutputStream out=new DataOutputStream(buf);
        out.writeInt(0x50435431);
        out.writeLong(0);
        out.writeShort(topics.length);
        out.writeShort(1);
        for (int i=0;i<2*33;i++) out.writeFloat(0);
        field(out,WORD);
        field(out,"gui bu");
        for (int i=0;i<topics.length;i++) {
            InterestCatalog.Item p=topics[i].item;
            field(out,p.id);
            for (int j=0;j<64;j+=2) out.write(Integer.parseInt(p.sha.substring(j,j+2),16));
            out.writeShort(1);
            out.writeShort(1);
            out.writeShort(0);
            field(out,i==0 ? "舞步练习" : "游戏操作");
            out.writeShort(1);
            out.writeInt('练');
            out.writeByte(87);
            out.writeInt(i==0 ? '跳'<<16|'舞' : '游'<<16|'戏');
            out.writeByte(130);
        }
        byte[] raw=buf.toByteArray();
        ByteBuffer.wrap(raw).putInt(4,raw.length-12);
        checksum(raw);
        return raw;
    }

    private static TopicIndex decode(byte[] data) throws IOException {
        return new TopicIndex(new ByteArrayInputStream(data));
    }

    private static void rejected(byte[] data,String why) throws IOException {
        try {
            decode(data);
            throw new AssertionError(why);
        } catch (IOException expected) { checks++; }
    }

    private static void validate(byte[] data,byte[] release) throws IOException {
        check(decode(release).bind(WordPack.EMPTY)==null,"empty selection");
        rejected(Arrays.copyOf(release,release.length-1),"truncated");
        rejected(Arrays.copyOf(release,release.length+1),"trailing bytes");
        byte[] malformed=data.clone();
        malformed[31]^=1;
        rejected(malformed,"checksum");
        ByteBuffer.wrap(malformed).putInt(4,Integer.MAX_VALUE);
        rejected(malformed,"size");
        malformed=data.clone();
        ByteBuffer.wrap(malformed).putFloat(16,Float.NaN);
        checksum(malformed);
        rejected(malformed,"nonfinite coefficient");
        malformed=data.clone();
        ByteBuffer.wrap(malformed).putFloat(16+33*4,Float.POSITIVE_INFINITY);
        checksum(malformed);
        rejected(malformed,"bad second-key coefficient");
        malformed=data.clone();
        malformed[16+2*33*4+2]=(byte)0xff;
        checksum(malformed);
        rejected(malformed,"invalid UTF-8");
        malformed=data.clone();
        malformed[malformed.length-1]=0;
        checksum(malformed);
        rejected(malformed,"zero association weight");
    }

    private static Engine.Candidate offered(List<Engine.Candidate> row,String code) {
        Engine.Candidate found=null;
        if (row!=null) for (int i=0;i<Math.min(12,row.size());i++) {
            Engine.Candidate c=row.get(i);
            if (!c.text.equals(WORD) || c.consumed!=code.length()) continue;
            check(found==null,"duplicate result");
            found=c;
        }
        return found;
    }

    private static Engine.Candidate offer(Engine e,String code) {
        e.setContext(LEFT);
        e.predictNext(12);
        List<Engine.Candidate> row=e.query(code,false);
        Engine.Candidate first=offered(row,code);
        check(first!=null && e.current(first),"initial "+code);
        // A longer spelling can already have a literal path. Keep that
        // path, including its original reading, instead of duplicating it.
        check(code.length()>1 || first.completion,"first key tap only");
        check(!first.completion || row.indexOf(first)>=2,"automatic offer "+code);
        List<Engine.Candidate> reranked=e.rerankCopy(row);
        Engine.Candidate c=reranked==null ? first : offered(reranked,code);
        check(c!=null && e.current(c) && (code.length()>1 || c.completion) && e.pinyinOf(c).equals("gui'bu"),"deferred "+code);
        return c;
    }

    private static void exercise(Engine e,byte[] data,InterestCatalog.Content dance,InterestCatalog.Content game)
            throws IOException {
        TopicIndex index=decode(data);
        WordPack single=select(WordPack.EMPTY,dance), both=select(WordPack.EMPTY,dance,game);
        WordPack changed=select(WordPack.EMPTY,pack("dance","编舞","bian wu",52));
        check(index.bind(changed)==null && index.bind(WordPack.EMPTY)==null,"changed digest or disabled");
        check(index.bind(new WordPack(1,"local",single.terms))==null,"unverified import");
        check(single.byWord(WORD)==null && single.terms.size()==1,"shared entry changed direct decoding");
        TopicIndex.Selection selection=index.bind(single);
        check(selection.shared("g").size()==1 && selection.shared("4").size()==1
                && selection.shared("h").isEmpty() && selection.shared("!").isEmpty(),"key postings");
        check(selection.shared("g").get(0).related(LEFT)>0 && selection.shared("g").get(0).related("换个说法")==0,
                "sense association");
        selection=index.bind(both);
        check(selection.shared("g").size()==2,"two senses");
        check(selection.focus(both,"一起跳舞").best[0].topic.id.equals("dance"),"high unsigned key");
        check(selection.focus(both,"手机游戏").best[0].topic.id.equals("arena"),"topic change");
        check(selection.focus(both,"开始编舞").best[0].mentioned,"recent complete term");
        check(!selection.focus(both,"还有什么").best[0].mentioned,"topic state persisted");
        TopicIndex.Match activeSubject=selection.focus(both,"一起编舞").best[0];
        check(activeSubject.evidence>0 && activeSubject.mentioned,"complete term evidence");
        selection.clearEvidence();
        check(activeSubject.evidence==0 && !activeSubject.mentioned,"clear on context boundary");

        e.install(both);
        e.loadTopics(null);
        e.setContext(LEFT);
        e.predictNext(12);
        List<Engine.Candidate> old=e.query("g",false);
        check(offered(old,"g")==null,"missing index fallback");
        e.loadTopics(new ByteArrayInputStream(data));
        List<Engine.Candidate> active=e.query("g",false);
        for (int j=0;j<2;j++) check(old.get(j).text.equals(active.get(j).text),"automatic head changed");
        check(active.removeIf(c->c.text.equals(WORD) && c.completion),"removed first-frame offer");
        check(offered(e.rerankCopy(active),"g")==null,"recreated filtered offer");
        for (boolean nine:new boolean[]{false,true}) {
            e.t9=nine;
            for (String keys:new String[]{"g","gu","gb","guib","guibu"}) {
                String code=nine ? KeyGeometry.toT9(keys) : keys;
                Engine.Candidate c=offer(e,code);
                if (c.completion) check(e.selectDeferred("x",c,false).commit==null,"wrong key accepted");
                Engine.SelectResult result=e.selectDeferred(code,c,false);
                check(WORD.equals(result.commit) && result.remaining.isEmpty() && (!c.completion || !e.current(c)),"tap "+code+" "+result.commit+" "+result.remaining);
            }
        }
        e.t9=false;
        e.setContext(LEFT);
        check(offered(e.query("gq"),"gq")==null,"unrelated second syllable");
        WordPack conflict=select(new WordPack(1,"import",Collections.singletonList(
                new WordPack.Term(WORD,"kui bu",33))),dance);
        Set<String> saved=WordPack.suppressedWords;
        try {
            for (int i=0;i<10;i++) {
                e.install(single);
                Engine.Candidate c=offer(e,"g");
                switch (i) {
                    case 0: e.install(WordPack.EMPTY); break;
                    case 1: e.install(changed); break;
                    case 2: e.install(conflict); break;
                    case 3: e.offerNext=false; break;
                    case 4: e.offerCompletions=false; break;
                    case 5: e.privacy=true; break;
                    case 6: WordPack.suppressedWords=Collections.singleton(WORD); break;
                    case 7: e.setContext("消息结束。"); break;
                    case 8: e.resetSession("another.editor"); break;
                    case 9: e.loadTopics(null); break;
                }
                check(!e.current(c) && e.selectDeferred("g",c,false).commit==null,"stale result "+i);
                check(offered(e.query("g"),"g")==null,"disabled result "+i);
                e.privacy=false;
                e.offerNext=e.offerCompletions=true;
                WordPack.suppressedWords=saved;
            }
        } finally { WordPack.suppressedWords=saved; }
        e.install(single);
        e.loadTopics(new ByteArrayInputStream(data));
        Engine.Candidate outstanding=offer(e,"g");
        try {
            e.loadTopics(new ByteArrayInputStream(Arrays.copyOf(data,data.length-1)));
            throw new AssertionError("accepted truncated replacement");
        } catch (IOException expected) { checks++; }
        check(!e.current(outstanding),"active after failed reload");
        check(offered(e.query("g"),"g")==null,"failed reload retained old index");
        check(e.user.wordCount()==0 && e.user.recordCount()==0,"passive learning");
        check(e.neural!=null && e.neural.lastError==null,"neural failure");
    }

    // Give the two feature vectors distinct coefficients. A prefix must
    // never read the intercept for the wrong keyboard or key count.
    private static void calibrations(Engine e,byte[] fixture) throws Exception {
        byte[] raw=fixture.clone();
        ByteBuffer buf=ByteBuffer.wrap(raw);
        for (int keys=1;keys<=2;keys++) {
            int start=16+(keys-1)*33*4;
            buf.putFloat(start, keys==1 ? .5f : -.5f);
            buf.putFloat(start+4, keys);
            buf.putFloat(start+9*4, .25f);
            buf.putFloat(start+12*4, .125f);
            buf.putFloat(start+17*4, -1);
        }
        checksum(raw);
        TopicIndex index=decode(raw);
        java.lang.reflect.Field field=Engine.class.getDeclaredField("daily");
        field.setAccessible(true);
        DailyWords.Scores scores=((DailyWords)field.get(e)).next(LEFT,false);
        for (int keys=1;keys<=2;keys++) for (boolean nine:new boolean[]{false,true}) {
            Engine.Candidate c=new Engine.Candidate(WORD,WORD,keys,-2,new int[0],-3,false);
            for (int slot:new int[]{2,5}) {
                double predicted=index.logOdds(slot,nine,c,scores,-1,22,false,2);
                double expected=(keys==1 ? .5 : -.5)+(nine ? keys : 0)+.5-(slot==2 ? 1 : 0);
                check(Math.abs(predicted-expected)<1e-8,"calibration "+keys+" "+nine+" "+slot);
            }
        }
    }

    // Supply small, known affine paths through both calibrators. These
    // fixtures do not depend on release weights or on an editor session.
    private static void network(DataOutputStream out,int size) throws IOException {
        for (int i=0;i<size;i++) out.writeFloat(0);
        for (int i=0;i<size;i++) out.writeFloat(1);
        for (int i=0;i<size*32;i++) out.writeFloat(i==0 || i==2 || i==31 && size==PrefixModel.Row.FEATURES ? 1 : 0);
        for (int i=0;i<32;i++) out.writeFloat(0);
        for (int i=0;i<16*32;i++) out.writeFloat(i==0 ? 2 : 0);
        for (int i=0;i<16;i++) out.writeFloat(0);
        for (int i=0;i<16;i++) out.writeFloat(i==0 ? 1 : 0);
        out.writeFloat(size==PrefixModel.Row.SHARED ? 1 : -3);
    }

    private static byte[] graded(byte[] original) throws IOException {
        return graded(original,4);
    }

    private static byte[] graded(byte[] original,int columns) throws IOException {
        ByteArrayOutputStream buf=new ByteArrayOutputStream();
        buf.write(original);
        DataOutputStream out=new DataOutputStream(buf);
        network(out,PrefixModel.Row.SHARED);
        network(out,PrefixModel.Row.FEATURES);
        out.writeShort(3);
        out.writeShort(columns);
        out.writeInt('舞');
        out.writeInt('练'<<16|'舞');
        out.writeInt('跳'<<16|'舞'); // Negative signed int, but still a pair.
        if (columns==4)out.write(new byte[]{0x11,0x21,0x37,0x40,0x42,(byte)0xf0});
        else out.write(new byte[3*((columns+1)/2)]);
        out.writeShort(2);
        out.writeInt('舞');
        out.writeByte(-30);
        out.writeInt('跳'<<16|'舞');
        out.writeByte(75);
        out.writeInt(0);
        out.write(new byte[129*columns]);
        byte[] bytes=buf.toByteArray();
        ByteBuffer.wrap(bytes).putInt(0,0x50435432).putInt(4,bytes.length-12);
        checksum(bytes);
        return bytes;
    }

    private static void checkSequence(Engine e,byte[] original,byte[] raw,WordPack pack,int encoder) throws Exception {
        TopicIndex index=decode(raw);
        check(index.prefix!=null && decode(original).prefix==null,"optional prefix model");
        int extension=original.length;
        for (int where:new int[]{extension,extension+PrefixModel.Row.SHARED*4,extension+3992}) {
            byte[] bad=raw.clone();
            ByteBuffer.wrap(bad).putFloat(where,where==extension+PrefixModel.Row.SHARED*4 ? 0 : Float.NaN);
            checksum(bad);
            rejected(bad,"coefficient range and scale");
        }
        int historyEnd=raw.length-4-129*4;
        int gradedEnd=historyEnd-12;
        java.lang.reflect.Field sem=Engine.class.getDeclaredField("semantics");
        sem.setAccessible(true);
        SemanticModel.Query query=((SemanticModel)sem.get(e)).encode(LEFT);
        byte[] calibrated=raw.clone();
        ByteBuffer.wrap(calibrated).putInt(historyEnd,encoder);
        calibrated[historyEnd+4+128]=100;
        calibrated[calibrated.length-1]=-50;
        checksum(calibrated);
        PrefixModel model=decode(calibrated).prefix;
        check(model.project(query,0)==1 && model.project(query,3)==-.5,"projection columns and signed scale");
        check(model.project(null,3)==0,"no query gives no projection");
        ByteBuffer.wrap(calibrated).putInt(historyEnd,encoder+1);
        checksum(calibrated);
        check(decode(calibrated).prefix.project(query,0)==0,"ignore weights for a different encoder");
        byte[] invalid=raw.clone();
        invalid[invalid.length-1]=Byte.MIN_VALUE;
        checksum(invalid);
        rejected(invalid,"projection range");
        check(index.prefix.continuation("练舞")==-.5,"history backs off to the final character");
        check(index.prefix.continuation("跳舞")==1.25,"history uses the literal final pair");
        check(index.prefix.continuation("跳，舞")==-.5 && index.prefix.continuation("跳舞，")==0
                && index.prefix.continuation("")==0,"history boundaries");
        byte[] badSize=raw.clone();
        ByteBuffer.wrap(badSize).putShort(gradedEnd,(short)32769);
        checksum(badSize);
        rejected(badSize,"history size");
        byte[] duplicate=raw.clone();
        ByteBuffer.wrap(duplicate).putInt(historyEnd-5,'舞');
        checksum(duplicate);
        rejected(duplicate,"duplicate history key");
        byte[] badLevel=raw.clone();
        badLevel[historyEnd-1]=121;
        checksum(badLevel);
        rejected(badLevel,"history level");
        byte[] malformed=raw.clone();
        ByteBuffer.wrap(malformed).putInt(gradedEnd-10,'练'<<16|'舞');
        checksum(malformed);
        rejected(malformed,"duplicate graded key");
        malformed=raw.clone();
        ByteBuffer.wrap(malformed).putShort(gradedEnd-20,(short)5);
        checksum(malformed);
        rejected(malformed,"graded column alignment");
        malformed=raw.clone();
        ByteBuffer.wrap(malformed).putShort(gradedEnd-22,(short)8193);
        checksum(malformed);
        rejected(malformed,"graded row bound");

        broadSelection(index);
        TopicIndex.Selection s=index.bind(pack);
        TopicIndex.Focus f=s.focus(pack,"一起跳舞");
        TopicIndex.Posting p=s.shared("g").get(0);
        check(Math.abs(p.strength()-.18*15)<1e-8,"packed pair on signed boundary");
        check(Math.abs(s.shared("g").get(1).strength()-.18*.65)<1e-8,"second nibble");
        check(f.route("gu",false,null,"一起跳舞")[0].topic.id.equals("dance"),"keyboard subject");
        check(f.route("48",true,null,"一起跳舞")[0].topic.id.equals("dance"),"keypad subject");
        check(f.route("pa",false,null,"一起跳舞")[0].topic.id.equals("arena"),"incompatible topic");
        check(f.route("g",false,null,"")==f.best && f.route("g'",false,null,"")==f.best,
                "insufficient prefix / explicit boundary");
        check(f.route("gu",false,null,"一起跳舞")[0].topic.id.equals("dance"),"backspace/re-entry");
        f=s.focus(pack,"跳，舞");
        check(Math.abs(p.strength()-.18*2*.65)<1e-8,"pair cannot cross punctuation");
        s.clearEvidence();
        check(p.strength()==0 && p.match.typedScore==0 && p.match.compatible==0,"clear transient evidence");
        f=s.focus(pack,"一起跳舞",true,query);
        f.route("gu",false,query,"一起跳舞");
        check(!s.focus(pack,"一起跳舞",false).typed,"zero key stays independent");
        check(p.strength()==0 && p.likeness()==0 && p.match.typedScore==0,"zero key resets typed evidence");
        TopicIndex.Focus noText=s.focus(pack,"");
        check(noText.route("22",true,null,"")==noText.best,"missing digit group");
        check(noText.route("g4",true,null,"")==noText.best,"mixed keyboard alphabet");
        check(noText.route("pa",false,null,"")[0].topic.id.equals("arena"),"literal native prefix");
        check(noText.route("b",false,null,"")==noText.best,"first key bypasses two-key lookup");

        java.lang.reflect.Field field=Engine.class.getDeclaredField("daily");
        field.setAccessible(true);
        DailyWords.Scores scores=((DailyWords)field.get(e)).next(LEFT,false);
        f=s.focus(pack,LEFT,true,query);
        for (boolean nine:new boolean[]{false,true}) {
            // A genuine syllable-initial path can bid after the first key.
            // The same word matched by its literal spelling stays in the full lane.
            String brief=nine ? "42" : "gb";
            String full=nine ? "48" : "gu";
            for (String code:new String[]{brief, full, brief.substring(0,1), nine ? "43" : "gf"}) {
                SemanticOffers offers=new SemanticOffers(code);
                offers.focus(f);
                offers.shared(query,scores,p,LEFT,0,false,full.startsWith(code));
                check(offers.initials(nine)==code.equals(brief),"distinguish initials "+code);
                check(!offers.initials(!nine),"initials keyboard "+code);
                check(offers.spelledShared()==full.startsWith(code),"distinguish literal prefix "+code);
                if (code.equals(full) || code.equals(brief)) {
                    // Hold the reading, the ordinary row and all other
                    // evidence fixed. Only change the context contrast.
                    Engine.Candidate c=new Engine.Candidate("好","好",2,-2,new int[0],-3,false);
                    PrefixModel.Row r=new PrefixModel.Row(2,nine,.001,.01,Arrays.asList(c,c,c),scores);
                    java.lang.reflect.Field affinity=SemanticOffers.class.getDeclaredField("affinitySupport");
                    affinity.setAccessible(true);
                    offers.continuation=.6;
                    affinity.setDouble(offers,-1.5);
                    check(offers.challenger(r,-5,.0001,false,false)==SemanticOffers.Pick.ORDINARY,
                            "a rare reading cannot override conflicting context "+code);
                    affinity.setDouble(offers,2.0);
                    check(offers.challenger(r,-5,.0001,false,false)==SemanticOffers.Pick.SHARED,
                            "supporting context can win a weak slot "+code);
                    check(offers.challenger(r,-5,.0001,false,true)==SemanticOffers.Pick.ORDINARY,
                            "keep only literal "+code);
                    check(offers.challenger(r,-.1,.01,false,false)==SemanticOffers.Pick.ORDINARY,
                            "keep reliable daily slot "+code);
                    if (code.equals(brief))
                        check(offers.challenger(r,-5,.0001,true,false)==SemanticOffers.Pick.ORDINARY,
                                "initials cannot displace a literal reading "+code);
                }
            }
        }
        // Compare the same daily completion and shared sense with
        // only the breadth of the first-key posting list changed.
        TopicIndex.Selection broad=new TopicIndex.Selection(index.prefix);
        for (int j=0;j<9;j++) broad.add(new WordPack.Topic("other-"+j,"",Collections.emptyList()),null);
        java.lang.reflect.Field signal=SemanticOffers.class.getDeclaredField("affinitySupport");
        signal.setAccessible(true);
        for (int count:new int[]{2,8,12,16,32}) {
            while (broad.shared("g").size()<count) broad.shared("g").add(p);
            for (String code:new String[]{"gu","gb","gui","48"}) {
                SemanticOffers offers=new SemanticOffers(code);
                offers.focus(new TopicIndex.Focus(broad,true));
                offers.shared(query,scores,p,LEFT,0,false,!code.equals("gb"));
                signal.setDouble(offers,0);
                check(offers.yieldsToSyllable(p.term.word,.015,.01,0)==(count>8 && code.equals("gu")),
                        "narrow spelling, initials and digits "+count+" "+code);
                check(!offers.yieldsToSyllable("别的词",.05,.01,0),"only the visible shared leader");
                check(!offers.yieldsToSyllable(p.term.word,.003,0,0),"independent language-model floor");
                check(offers.yieldsToSyllable(p.term.word,.025,.01,0)==code.equals("gu"),"stronger single");
                check(!offers.yieldsToSyllable(p.term.word,.015,.01,.0001),"keep a known daily phrase");
                check(!offers.yieldsToSyllable(p.term.word,.025,.01,.005),"keep a probable phrase");
                signal.setDouble(offers,3.1);
                check(!offers.yieldsToSyllable(p.term.word,.2,.01,0),"strong sense keeps the slot");
            }
        }
        SemanticOffers small=new SemanticOffers("gu");
        small.focus(f);
        small.shared(query,scores,p,LEFT,0,false,true);
        signal.setDouble(small,0);
        check(!small.yieldsToSyllable(p.term.word,.2,.01,0),"small selection keeps the slot");
        SemanticOffers exactOffer=new SemanticOffers("gu");
        exactOffer.focus(new TopicIndex.Focus(broad,true));
        exactOffer.shared(query,scores,p,LEFT,0,true,true);
        signal.setDouble(exactOffer,0);
        check(!exactOffer.yieldsToSyllable(p.term.word,.2,.01,0),"never move the full reading");
        for (int n=1;n<=4;n++) for (boolean nine:new boolean[]{false,true}) {
            Engine.Candidate c=new Engine.Candidate(WORD,WORD,n,-2,new int[0],-3,false);
            PrefixModel.Row r=new PrefixModel.Row(n,nine,.03,.04,Arrays.asList(c,c,c),scores);
            int base=(nine ? 2 : 0)+(n==2 ? 2 : 0);
            check(index.prefix.domain(r)==base+1,"domain calibration");
            for (boolean literal:new boolean[]{false,true}) {
                double actual=index.prefix.regular(r,2,c,scores,-2,33,literal,false,.5);
                check(actual==base-3+(literal?2:0),"ordinary calibration");
            }
            check(index.prefix.domain(r)==base+1,"stable workspace reuse");
        }
    }

    private static void broadSelection(TopicIndex index) {
        for (int count:new int[]{1,8,9,45,454}) {
            double original=.5*Math.log(Math.max(1,count/8.));
            double current=SemanticOffers.breadthPenalty(count,true);
            check(SemanticOffers.breadthPenalty(count,false)==original,"PCT1 breadth "+count);
            check(count<=8 ? current==0 : current>original,"graded breadth "+count);
        }
        TopicIndex.Selection s=new TopicIndex.Selection(index.prefix);
        TopicIndex.Match[] subjects=new TopicIndex.Match[9];
        for (int j=0;j<subjects.length;j++) {
            WordPack.Topic topic=new WordPack.Topic("topic-"+j,"",Collections.emptyList());
            s.add(topic,null);
            subjects[j]=new TopicIndex.Match(topic,null);
            subjects[j].compatible=1;
        }
        TopicIndex.Focus f=new TopicIndex.Focus(s,true);
        f.best[0]=subjects[0];
        f.best[1]=subjects[1];
        TopicIndex.Match[] routed=Arrays.copyOfRange(subjects,1,9);
        TopicIndex.Match[] nativeOrder=f.nativeSubjects(routed);
        check(nativeOrder[0]==subjects[0] && nativeOrder[1]==subjects[1],"keep context in native search");
        check(nativeOrder[2]==subjects[2] && nativeOrder[7]==subjects[7],"avoid duplicate subjects");
        check(routed[0]==subjects[1] && routed[7]==subjects[8],"independent shared routing");
        subjects[0].compatible=0;
        subjects[2].compatible=0;
        nativeOrder=f.nativeSubjects(routed);
        check(nativeOrder[0]==subjects[1] && nativeOrder[1]==subjects[3],"filter incompatible spellings");
        check(f.nativeSubjects(f.best)==f.best,"unrouted input");
    }

    private static boolean expansion(List<Engine.Candidate> row,String code,String word) {
        if (row==null) return false;
        for (Engine.Candidate c:row)
            if (c.completion && c.consumed==code.length() && word.equals(c.text)) return true;
        return false;
    }

    private static void syllableContinuity(Engine e,byte[] legacy) throws IOException {
        e.install(WordPack.EMPTY);
        String prefix="我在", code="xi", word="想";
        e.setContext(prefix);
        e.t9=true;
        String digits=frame(e,"94");
        e.t9=false;
        String direct=frame(e,code);
        e.predictNext(12);
        frame(e,"x");
        check(frame(e,code).equals(direct),"second key without a displayed first frame");
        for (String raw:new String[]{code,"xia","xian"}) {
            List<Engine.Candidate> first=e.query(raw,false);
            List<Engine.Candidate> ranked=e.rerankCopy(first);
            for (List<Engine.Candidate> row:Arrays.asList(first,ranked==null ? first : ranked)) {
                Engine.Candidate c=row.get(2);
                check(c.completion && word.equals(c.text) && c.consumed==raw.length() && e.current(c),
                        "longer syllable "+raw);
                check(!row.get(0).completion && !row.get(1).completion,"ordinary heads "+raw);
                int count=0;
                for (Engine.Candidate x:row) if (word.equals(x.text) && x.consumed==raw.length()) count++;
                check(count==1,"duplicate longer reading "+raw);
            }
        }
        check(word.equals(e.query("xiang").get(0).text),"complete reading");
        check(direct.equals(frame(e,code)),"back to complete shorter syllable");
        List<Engine.Candidate> filtered=e.query(code,false);
        filtered.remove(2);
        check(!expansion(e.rerankCopy(filtered),code,word),"recreated removed character");
        Engine.Candidate offer=e.query(code).get(2);
        check(e.selectDeferred("xu",offer,false).commit==null,"wrong keys for character");
        Engine.SelectResult tap=e.selectDeferred(code,offer,false);
        check(word.equals(tap.commit) && tap.remaining.isEmpty(),"tap longer syllable");
        e.setContext("马上就");
        List<Engine.Candidate> both=e.query("da",false);
        check(expansion(both,"da","到"),"complete cut of a longer character");
        boolean shortCut=false;
        for (Engine.Candidate c:both) if ("到".equals(c.text) && c.consumed==1 && c.alternateCut) shortCut=true;
        check(shortCut,"earlier cut must keep its separate action");
        e.setContext(prefix);
        List<Engine.Candidate> pendingRow=e.query(code,false);
        offer=pendingRow.get(2);
        Set<String> saved=WordPack.suppressedWords;
        try {
            WordPack.suppressedWords=Collections.singleton(word);
            check(!expansion(e.rerankCopy(pendingRow),code,word),"suppressed between first frame and reranking");
            check(!e.current(offer) && !expansion(e.query(code,false),code,word),"suppressed reading");
            WordPack.suppressedWords=saved;
            e.offerNext=false;
            check(!e.current(offer) && !expansion(e.query(code,false),code,word),"prediction disabled");
            e.offerNext=true;
            e.offerCompletions=false;
            check(!e.current(offer) && !expansion(e.query(code,false),code,word),"completions disabled");
            e.offerCompletions=true;
            e.privacy=true;
            check(!e.current(offer) && !expansion(e.query(code,false),code,word),"private reading");
        } finally {
            WordPack.suppressedWords=saved;
            e.privacy=false;
            e.offerCompletions=e.offerNext=true;
        }
        e.setContext("");
        check(!e.current(offer) && !expansion(e.query(code,false),code,word),"context cleared");
        check(!expansion(e.rerankCopy(pendingRow),code,word),"late rerank after clearing context");
        e.setContext(prefix);
        pendingRow=e.query(code,false);
        offer=pendingRow.get(2);
        e.loadTopics(new ByteArrayInputStream(legacy));
        check(!expansion(e.rerankCopy(pendingRow),code,word),"late rerank after index replacement");
        check(!e.current(offer) && !expansion(e.query(code,false),code,word),"old index");
        e.t9=true;
        check(frame(e,"94").equals(digits),"unchanged keypad spelling");
        e.t9=false;
        e.setContext("");
    }

    private static String frame(Engine e,String code) {
        List<Engine.Candidate> row=e.query(code,false);
        StringBuilder value=new StringBuilder();
        for (boolean ranked:new boolean[]{false,true}) {
            if (ranked) {
                List<Engine.Candidate> next=e.rerankCopy(row);
                if (next!=null) row=next;
            }
            for (int i=0;i<Math.min(3,row.size());i++) {
                Engine.Candidate c=row.get(i);
                value.append(c.text).append(':').append(c.consumed).append(c.completion).append('|');
            }
        }
        return value.toString();
    }

    private static void catalog(Engine e,InterestCatalog.Content dance,InterestCatalog.Content game)
            throws Exception {
        java.lang.reflect.Method test=Engine.class.getDeclaredMethod("catalogInitials",
                Engine.Candidate.class,String.class,DailyWords.Scores.class);
        test.setAccessible(true);
        java.lang.reflect.Field field=Engine.class.getDeclaredField("daily");
        field.setAccessible(true);
        for (boolean nine:new boolean[]{false,true}) {
            e.t9=nine;
            String brief=nine ? "29" : "bw";
            String full=nine ? "24" : "bi";
            e.install(select(WordPack.EMPTY,dance,game));
            e.setContext(LEFT);
            e.query(brief,false);
            DailyWords.Scores scores=((DailyWords)field.get(e)).next(LEFT,false);
            Engine.Candidate c=new Engine.Candidate("编舞","编舞",2,-4,new int[0],-4,false);
            check((boolean)test.invoke(e,c,brief,scores),"weak initials in verified pack "+brief);
            check(!(boolean)test.invoke(e,c,full,scores),"full syllable protected "+full);
            c.reserveThird=true;
            check(!(boolean)test.invoke(e,c,brief,scores),"promised third place "+brief);
            c.reserveThird=false;
            c.corrected=true;
            check(!(boolean)test.invoke(e,c,brief,scores),"corrected path "+brief);
            c.corrected=false;
            e.install(select(WordPack.EMPTY,pack("dance","编舞","bian wu",52),game));
            e.setContext(LEFT);
            e.query(brief,false);
            check(!(boolean)test.invoke(e,c,brief,scores),"mismatched dictionary protected "+brief);
            e.install(WordPack.EMPTY);
            check(!(boolean)test.invoke(e,c,brief,scores),"pack detached "+brief);
        }
        e.t9=false;
    }

    private static void continuous(Engine e,byte[] data,InterestCatalog.Content dance,InterestCatalog.Content game)
            throws IOException {
        e.loadTopics(new ByteArrayInputStream(data));
        e.install(select(WordPack.EMPTY,dance,game));
        for (boolean nine:new boolean[]{false,true}) {
            e.t9=nine;
            String keys=nine ? KeyGeometry.toT9("guibu") : "guibu";
            String pair=keys.substring(0,2);
            e.setContext(LEFT);
            String brief=nine ? "42" : "gb";
            String shortRow=frame(e,brief);
            frame(e,keys.substring(0,1));
            check(shortRow.equals(frame(e,brief)),"initials after re-entry "+brief);
            e.setContext(LEFT);
            String direct=frame(e,pair);
            e.setContext("玩个游戏");
            frame(e,keys.substring(0,1));
            e.setContext(LEFT);
            e.predictNext(12);
            frame(e,keys.substring(0,1));
            check(direct.equals(frame(e,pair)),"coalesced second key "+pair);
            for (int i=3;i<=keys.length();i++) frame(e,keys.substring(0,i));
            check(direct.equals(frame(e,pair)),"backspace "+pair);
            List<Engine.Candidate> row=e.query(pair,false);
            Engine.Candidate candidate=offered(row,pair);
            check(candidate!=null && e.current(candidate),"pending second key");
            e.install(select(WordPack.EMPTY,game));
            check(e.selectDeferred(pair,candidate,false).commit==null,"pack switched before commit");
            e.install(select(WordPack.EMPTY,dance,game));
            e.setContext(LEFT);
            check(direct.equals(frame(e,pair)),"rebuild active postings "+pair);
            e.privacy=true;
            try {
                check(offered(e.query(pair,false),pair)==null,"private editor second key");
            } finally { e.privacy=false; }
        }
        e.t9=false;
    }

    private static void competition() {
        double open=SemanticOffers.competition(.002,.05,true,false,1);
        check(open>0,"a weak pair leaves room for a matching phrase");
        check(SemanticOffers.competition(.35,.05,true,false,1)<0,"protect strong leading alternatives");
        check(SemanticOffers.competition(.002,.85,true,false,1)<0,"confident daily continuation");
        check(SemanticOffers.competition(.002,.05,false,false,1)<open,"single character guard");
        check(SemanticOffers.competition(.002,.05,true,true,1)<0,"allow a connector after a mention");
        check(SemanticOffers.competition(.02,.05,true,false,2)<0,"narrow spelling set");
        check(SemanticOffers.competition(.001,.05,true,false,2)>0,"weak ordinary spelling");
        for (boolean phrase:new boolean[]{false,true}) {
            double last=SemanticOffers.competition(0,0,phrase,false,1);
            check(Double.isFinite(last),"zero mass");
            for (double p:new double[]{.01,.05,.2,.5,1,2}) {
                double current=SemanticOffers.competition(p,p,phrase,false,1);
                check(Double.isFinite(current) && current<last,"monotone pressure "+p);
                last=current;
            }
        }
    }

    private static void shortcuts(Engine e) throws Exception {
        // Distinct catalog entries can all be reached with "wen" + "h".
        String[] names={"问号","问好","文豪","文浩","文皓","文昊","温浩","温豪","温皓","闻昊"};
        InterestCatalog.Content[] list=new InterestCatalog.Content[names.length];
        for (int i=0;i<list.length;i++) list[i]=pack("writing-"+i,names[i],"wen hao",40+i);
        WordPack pack=select(WordPack.EMPTY,list);
        byte[] plain=fixture(list), data=graded(plain,2*list.length);
        TopicIndex.Selection active=decode(data).bind(pack);
        List<WordPack.Term> matches=pack.matches("9364");
        check(matches.size()==list.length,"fixture numeric shortcut");
        check(active.crowding(matches,4)>0,"many catalog shortcuts");
        check(active.crowding(matches.subList(0,8),4)==0,"narrow shortcut");
        check(active.crowding(matches,6)==0,"complete readings");
        check(active.crowding(Collections.nCopies(10,matches.get(0)),4)==0,"only one subject");
        check(decode(plain).bind(pack).crowding(matches,4)==0,"original table");
        TopicIndex.Selection few=decode(data).bind(select(WordPack.EMPTY,Arrays.copyOf(list,8)));
        check(few.crowding(matches,4)==0,"small selection");
        WordPack.Term term=pack.byWord("问号");
        check(active.ambiguous(term,4,"早上"),"unrelated abbreviated term");
        check(!active.ambiguous(term,4,"打了个问号"),"term already mentioned");
        check(!active.ambiguous(term,6,"早上"),"complete term");
        WordPack.Term extra=new WordPack.Term(WORD,"gui bu",40);
        extra.topic=term.topic;
        check(!active.ambiguous(extra,4,"早上"),"active shared term");
        WordPack.Term outside=new WordPack.Term("文华","wen hua",70);
        check(!active.ambiguous(outside,4,"早上"),"local term");
        outside.topic="missing";
        check(!active.ambiguous(outside,4,"早上"),"unverified catalog");
        outside.topic=term.topic;
        outside.official=true;
        check(!active.ambiguous(outside,4,"早上"),"official term");

        java.lang.reflect.Method fn=Engine.class.getDeclaredMethod("ordinarySupport",
                List.class,String.class,DailyWords.Scores.class);
        fn.setAccessible(true);
        java.lang.reflect.Field d=Engine.class.getDeclaredField("daily");
        d.setAccessible(true);
        e.install(pack);
        e.t9=true;
        e.loadTopics(new ByteArrayInputStream(data));
        e.setContext(LEFT);
        e.query("9364",false);
        DailyWords.Scores scores=((DailyWords)d.get(e)).next(LEFT,false);
        String w=scores.top[0];
        Engine.Candidate regular=new Engine.Candidate(w,w,4,-3,new int[0],-4,false);
        List<Engine.Candidate> row=Collections.singletonList(regular);
        check((double)fn.invoke(e,row,"9364",scores)>0,"context supports ordinary input");
        check((double)fn.invoke(e,row,"9364",null)==0,"missing daily model");
        check((double)fn.invoke(e,row,"we64",scores)==0,"locked syllable");
        regular.corrected=true;
        check((double)fn.invoke(e,row,"9364",scores)==0,"edited path");
        regular.corrected=false;
        check((double)fn.invoke(e,row,"936",scores)==0,"incorrect consumed length");
        e.privacy=true;
        check((double)fn.invoke(e,row,"9364",scores)==0,"private editor");
        e.privacy=false;
        e.offerCompletions=false;
        check((double)fn.invoke(e,row,"9364",scores)==0,"completions off");
        e.offerCompletions=true;
        e.t9=false;
        check((double)fn.invoke(e,row,"9364",scores)==0,"other keyboard");
        e.t9=true;
        for (String code:new String[]{"93","936","9364","93642"}) {
            List<Engine.Candidate> options=Collections.singletonList(
                    new Engine.Candidate(w,w,code.length(),-3,new int[0],-4,false));
            check(((double)fn.invoke(e,options,code,scores)>0)==(code.length()==3 || code.length()==4),
                    "numeric support range "+code);
        }
        e.setContext(LEFT);
        String direct=frame(e,"9364");
        e.setContext("吃饭了");
        frame(e,"24");
        e.setContext(LEFT);
        frame(e,"9");
        String pair=frame(e,"93");
        frame(e,"936");
        check(direct.equals(frame(e,"9364")),"many packs continuous vs direct");
        check(pair.equals(frame(e,"93")),"many packs back to second key");
        e.t9=false;
        e.query("wh",false);
        recoverOrdinary(e,(DailyWords)d.get(e));
        fullSpelling(e,(DailyWords)d.get(e));
        e.t9=true;
        e.loadTopics(new ByteArrayInputStream(plain));
        check((double)fn.invoke(e,row,"9364",scores)==0,"old index disables shortcut adjustment");
        e.install(WordPack.EMPTY);
        e.t9=false;
    }

    private static void fullSpelling(Engine e,DailyWords model) throws Exception {
        java.lang.reflect.Method fn=Engine.class.getDeclaredMethod("prefixThird",
                List.class,SemanticOffers.class,DailyWords.Scores.class);
        fn.setAccessible(true);
        java.lang.reflect.Field labels=DailyWords.class.getDeclaredField("labels");
        labels.setAccessible(true);
        DailyWords.Scores scores=model.new Scores(new float[((String[])labels.get(model)).length],5);
        java.lang.reflect.Field exact=SemanticOffers.class.getDeclaredField("exact");
        java.lang.reflect.Field aligned=SemanticOffers.class.getDeclaredField("aligned");
        exact.setAccessible(true);
        aligned.setAccessible(true);
        SemanticOffers.Pick normal=SemanticOffers.Pick.ORDINARY, shared=SemanticOffers.Pick.SHARED;
        for (String code:new String[]{"jh","jihu","jihua","54482"}) {
            int n=code.length();
            SemanticOffers offers=new SemanticOffers(code);
            Engine.Candidate third=new Engine.Candidate("记号","记号",n,-3,new int[0],-3,false);
            third.corrected=true;
            List<Engine.Candidate> row=Arrays.asList(
                    new Engine.Candidate("激化","激化",n,-1,new int[0],-1,false),
                    new Engine.Candidate("极化","极化",n,-2,new int[0],-2,false),third);
            offers.extra[0]=new PredictionModel.Ending("姬花",0,1.);
            e.t9=Character.isDigit(code.charAt(0));
            aligned.setBoolean(offers,true);
            check(fn.invoke(e,row,offers,scores)==normal,"mere prefix cannot outrank a correction");
            exact.setBoolean(offers,true);
            check(fn.invoke(e,row,offers,scores)==(n>4 && !e.t9 ? shared : normal),
                    "only a complete long spelling can outrank a weak correction");
            check(row.get(2)==third && third.corrected,"comparison leaves direct correction intact");
            if (n<=4 || e.t9) continue;
            scores.near.put(third.text,.001);
            check(fn.invoke(e,row,offers,scores)==normal,"contextual correction protected");
            scores.near.clear();
            third.reserveThird=true;
            check(fn.invoke(e,row,offers,scores)==normal,"reserved correction protected");
            third.reserveThird=false;
            third.entered="jihu";
            check(fn.invoke(e,row,offers,scores)==normal,"user spelling protected");
            third.entered=null;
            third.completion=true;
            check(fn.invoke(e,row,offers,scores)==normal,"other completions stay protected");
            third.completion=false;
            aligned.setBoolean(offers,false);
            check(fn.invoke(e,row,offers,scores)==normal,"initials are not full spelling");
        }
        e.t9=false;
    }

    private static void recoverOrdinary(Engine e,DailyWords model) throws Exception {
        java.lang.reflect.Method fn=Engine.class.getDeclaredMethod("restoreInitials",
                List.class,SemanticOffers.class,DailyWords.Scores.class);
        fn.setAccessible(true);
        java.lang.reflect.Field labels=DailyWords.class.getDeclaredField("labels");
        labels.setAccessible(true);
        DailyWords.Scores scores=model.new Scores(new float[((String[])labels.get(model)).length],4);
        SemanticOffers offers=new SemanticOffers("wh");
        Engine.Candidate third=new Engine.Candidate("文昊","文昊",2,-2,new int[0],-3,false);
        Engine.Candidate ordinary=new Engine.Candidate("文化","文化",2,-4,new int[]{0},-4,false);
        Engine.Candidate one=new Engine.Candidate("问好","问好",2,-1,new int[0],-3,false);
        Engine.Candidate two=new Engine.Candidate("问号","问号",2,-1,new int[0],-3,false);
        List<Engine.Candidate> row=new ArrayList<>(Arrays.asList(one,two,third,ordinary));
        fn.invoke(e,row,offers,scores);
        check(row.get(2)==third,"weak regular evidence");
        scores.near.put(ordinary.text,.01);
        for (String code:new String[]{"w","zh","ch","sh","an","w'","wen"}) {
            fn.invoke(e,row,new SemanticOffers(code),scores);
            check(row.get(2)==third,"not two separate initials "+code);
        }
        third.reserveThird=true;
        fn.invoke(e,row,offers,scores);
        check(row.get(2)==third,"protected third");
        third.reserveThird=false;
        ordinary.corrected=true;
        fn.invoke(e,row,offers,scores);
        check(row.get(2)==third,"edited alternative kept behind");
        ordinary.corrected=false;
        ordinary.completion=true;
        fn.invoke(e,row,offers,scores);
        check(row.get(2)==third,"completion cannot replace an initial");
        ordinary.completion=false;
        scores.near.put(third.text,.01);
        fn.invoke(e,row,offers,scores);
        check(row.get(2)==third,"well-supported initial");
        scores.near.remove(third.text);
        fn.invoke(e,row,offers,scores);
        check(row.get(0)==one && row.get(1)==two,"same first two");
        check(row.size()==4 && row.get(2)==ordinary && row.get(3)==third,"restore ordinary, retain shortcut");
    }

    public static void main(String[] args) throws Exception {
        competition();
        InterestCatalog.Content dance=pack("dance","编舞","bian wu",50);
        InterestCatalog.Content game=pack("arena","排位","pai wei",60);
        byte[] data=fixture(dance,game);
        validate(data,Files.readAllBytes(Paths.get(args[1],"topics-zh.bin")));
        rejected(fixture(dance,dance),"duplicate topic ID");
        Engine e=PredictionEval.load(new String[]{args[0],"-",args[1]});
        try {
            syllableContinuity(e,data);
            calibrations(e,data);
            exercise(e,data,dance,game);
            byte[] extended=graded(data);
            int encoder=ByteBuffer.wrap(Files.readAllBytes(Paths.get(args[1],"semantic-zh.bin"))).getInt(4);
            checkSequence(e,data,extended,select(WordPack.EMPTY,dance,game),encoder);
            exercise(e,extended,dance,game);
            continuous(e,extended,dance,game);
            catalog(e,dance,game);
            shortcuts(e);
        }
        finally {
            e.loadDaily(null);
            if (e.neural!=null) e.neural.close();
        }
        System.out.println("PASS "+checks+" topic index checks");
    }
}
