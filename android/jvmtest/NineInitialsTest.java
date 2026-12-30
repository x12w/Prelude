package com.shurufa.ime;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Whole-message nine-key replay, including the IME's two-pass selection contract. */
public final class NineInitialsTest {
    private static int checks;
    private static void check(boolean value,String label) {
        if (!value) throw new AssertionError(label);
        checks++;
    }

    private static String snapshot(List<Engine.Candidate> list) {
        StringBuilder b=new StringBuilder();
        for (Engine.Candidate c:list)
            b.append(c.text).append('/').append(c.score).append('/').append(c.consumed)
                    .append(c.corrected).append(c.completion).append(';');
        return b.toString();
    }

    private static List<Engine.Candidate> ranked(Engine e,String code) {
        List<Engine.Candidate> first=e.query(code,false);
        String old=snapshot(first);
        List<Engine.Candidate> next=e.rerankCopy(first);
        check(old.equals(snapshot(first)),"mutated first frame");
        return next==null ? first : next;
    }

    private static void baseline(Engine e,Engine ref,String code) {
        check(snapshot(e.query(code)).equals(snapshot(ref.query(code))),"blocking change: "+code);
        check(snapshot(ranked(e,code)).equals(snapshot(ranked(ref,code))),"deferred change: "+code);
    }

    private static String visible(List<Engine.Candidate> items) {
        StringBuilder b=new StringBuilder();
        for (Engine.Candidate c:items.subList(0,Math.min(18,items.size())))
            b.append(c.text).append('/').append(c.consumed).append(c.completion).append(c.corrected).append(';');
        return b.toString();
    }

    // The same initial may be requested for the first frame, a rerank,
    // and the expanded list. Its consumed length still belongs to this cut.
    @SuppressWarnings("unchecked")
    private static void initialCuts(Engine e) throws Exception {
        java.lang.reflect.Method open=Engine.class.getDeclaredMethod(
                "openingCharacters",String.class,int.class,List.class);
        open.setAccessible(true);
        for (String key:new String[]{"7","f","sh"}) {
            e.t9=Character.isDigit(key.charAt(0));
            e.resetSession("first");
            e.query(key+(e.t9 ? "6" : "h"),false);
            List<?> blank=Collections.emptyList();
            List<Engine.Candidate> plain=(List<Engine.Candidate>)open.invoke(e,key,key.length(),blank);
            check(!plain.isEmpty(),"empty initial group "+key);
            String expected=snapshot(plain);
            Engine.Candidate first=plain.get(0);
            List<Engine.Candidate> cut=(List<Engine.Candidate>)open.invoke(e,key+"'a",key.length()+1,blank);
            check(cut.size()==plain.size() && cut.get(0)!=first,"do not share selectable objects");
            boolean same=true;
            for (int i=0;i<cut.size();i++) {
                Engine.Candidate a=plain.get(i), b=cut.get(i);
                same&=b.consumed==key.length()+1 && a.consumed==key.length() && a.score==b.score
                        && a.text.equals(b.text) && Arrays.equals(a.entries,b.entries);
            }
            check(same,"keep initial ordering across separators "+key);
            e.setContext("今天");
            String context=snapshot((List<Engine.Candidate>)open.invoke(e,key,key.length(),blank));
            check(!context.equals(expected),"unexpected opening reuse after context change "+key);
            e.resetSession("second");
            e.privacy=true;
            String privateGroup=snapshot((List<Engine.Candidate>)open.invoke(e,key,key.length(),blank));
            check(!privateGroup.equals(expected),"unexpected opening reuse in privacy mode "+key);
            e.privacy=false;
            check(expected.equals(snapshot((List<Engine.Candidate>)open.invoke(e,key,key.length(),blank))),
                    "restore opening group "+key);
        }
        e.resetSession("");
    }

    private static void incremental(Engine e) {
        for (boolean nine:new boolean[]{false,true}) {
            e.t9=nine;
            for (String letters:new String[]{"nsmshhl","jtwsyqcfm","wmyqqcfb","huafenchi","jiagou",
                    "jintianwanshang","shurufa","zhongguo","nue","lue","xiexien","hhh"}) {
                String code=nine ? Engine.toT9(letters) : letters;
                e.resetSession("direct");
                String direct=visible(ranked(e,code));
                e.resetSession("typing");
                for (int i=1;i<code.length();i++) ranked(e,code.substring(0,i));
                check(visible(ranked(e,code)).equals(direct),"typed vs direct "+code);
                ranked(e,code.substring(0,code.length()-1));
                check(visible(ranked(e,code)).equals(direct),"delete and restore "+code);
            }
        }
        e.t9=true;
        for (String[] pair:new String[][]{{"527","基本上","可不是"},{"757","实际上","求介绍"}}) {
            e.resetSession("short");
            List<Engine.Candidate> words=ranked(e,pair[0]);
            for (int i=0;i<2;i++) {
                Engine.Candidate item=words.get(i);
                check(item.text.equals(pair[i+1]) && item.consumed==pair[0].length(),
                        "common abbreviation and conversational alternative "+pair[0]);
            }
        }
        e.t9=false;
        e.resetSession("common");
        for (String[] pair:new String[][]{{"f","发"},{"w","我"},{"h","好"},{"jiagou","架构"},{"huafenchi","化粪池"}}) {
            Engine.Candidate first=ranked(e,pair[0]).get(0);
            check(first.text.equals(pair[1]) && first.consumed==pair[0].length(),"common first "+pair[0]);
        }
        List<Engine.Candidate> firstLetter=ranked(e,"f");
        check(find(firstLetter,"放").consumed==1 && find(firstLetter,"方").consumed==1,
                "retain common standalone characters for a single initial");
        e.resetSession("");
    }

    private static Engine.Candidate find(List<Engine.Candidate> items,String word) {
        for (int i=0;i<Math.min(5,items.size());i++) if (items.get(i).text.equals(word)) return items.get(i);
        throw new AssertionError("missing "+word+" in "+snapshot(items.subList(0,Math.min(5,items.size()))));
    }

    private static String initials(String reading) {
        StringBuilder b=new StringBuilder();
        for (String s:reading.split("['/ ]")) if (!s.isEmpty()) b.append(Engine.t9Digit(s.charAt(0)));
        return b.toString();
    }

    // Exhaust the dictionary without running ORT for every row. Exercise the
    // same gate used before the new encoder, even when the word beam prunes a
    // valid full parse. This is separate from the end-to-end candidate replay.
    private static void fullSpellings(Engine engine,Path lexicon) throws Exception {
        java.lang.reflect.Method accepts=Engine.class.getDeclaredMethod("fullNineSpelling",String.class);
        accepts.setAccessible(true);
        int eligible=0;
        Set<String> codes=new HashSet<>();
        try (BufferedReader lines=Files.newBufferedReader(lexicon)) {
            for (String line;(line=lines.readLine())!=null;) {
                int start=line.indexOf('\t')+1, end=line.indexOf('\t',start);
                String full=line.substring(start,end).replace(" ","");
                if (full.length()<3 || full.length()>AlignedInitials.MAX) continue;
                eligible++;
                String code=Engine.toT9(full);
                if (codes.add(code) && !Boolean.TRUE.equals(accepts.invoke(engine,code)))
                    throw new AssertionError("full spelling reached digit model: "+full);
            }
        }
        check(!codes.isEmpty() && !Boolean.TRUE.equals(accepts.invoke(engine,"6767445")),
                "full-spelling gate is selective");
        System.out.println("PASS full-spelling gate: "+eligible+" readings / "+codes.size()+" numeric codes");
    }

    private static void protect(Engine e,Engine ref) {
        String code=Engine.toT9("nsmshhl");
        for (String s:new String[]{"nihao","wmyqqcfb","nsmshhl","nue","lue","woaini","shurufa","hhh"})
            baseline(e,ref,s);
        e.t9=ref.t9=true;
        for (String s:new String[]{"nihao","nue","lue","zahao","jintian","women","woaini","xiexie",
                "zhongguo","womenshizhongguoren","nihaoma","wanshanghao","nizaiganshenme",
                "nihaom","xiexien","woxiangch","woxiangsh","jtwanshangyqchifanma",
                "jintianwanshangyqchifanma","zaodianxiuxib","wojinwanxiangchihg","ruyyic","nwodongl"})
            baseline(e,ref,Engine.toT9(s));
        // A parse into legal syllables is not necessarily a dictionary
        // word. 69476 can spell o-yi-po, but it also abbreviates a sentence.
        String ambiguous = Engine.toT9("nzgsm");
        check(ambiguous.equals("69476"), "numeric mapping");
        for (boolean deferred : new boolean[]{false, true}) {
            List<Engine.Candidate> literal = deferred ? ranked(ref, ambiguous) : ref.query(ambiguous);
            List<Engine.Candidate> row = deferred ? ranked(e, ambiguous) : e.query(ambiguous);
            Engine.Candidate lead = row.get(0);
            check(lead.text.equals("你在干什么") && lead.consumed == ambiguous.length(),
                    "fluent initials beat an accidental segmentation");
            for (Engine.Candidate original : literal.subList(0, 5)) {
                Engine.Candidate retained = find(row, original.text);
                check(retained.consumed == original.consumed, "literal reading remains available");
            }
            check("你在干什么".equals(e.selectDeferred(ambiguous, lead, false).commit),
                    "ambiguous digits commit the whole phrase");
            e.resetSession("ambiguous");
            ref.resetSession("ambiguous");
        }
        String vowel=Engine.toT9("aweizji");
        Engine.Candidate mix=ranked(e,vowel).get(0);
        check(mix.text.equals("安慰自己") && mix.consumed==vowel.length(),
                "abbreviated vowel and two fully typed syllables");
        for (String s:new String[]{"","6","64","64426","ni'426","644'2674","67617445","67607445",
                "444","4444","222222","9999999999999999999999999","8642826472452349846237972"})
            baseline(e,ref,s);
        e.privacy=ref.privacy=true;
        baseline(e,ref,code);
        e.privacy=ref.privacy=false;
        e.enhanceIncomplete=ref.enhanceIncomplete=false;
        baseline(e,ref,code);
        e.enhanceIncomplete=ref.enhanceIncomplete=true;
        e.preferChat=ref.preferChat=false;
        baseline(e,ref,code);
        e.preferChat=ref.preferChat=true;
        e.offerNext=ref.offerNext=false;
        baseline(e,ref,code);
        e.offerNext=ref.offerNext=true;
        e.offerStarters=ref.offerStarters=false;
        baseline(e,ref,code);
        e.offerStarters=ref.offerStarters=true;
        e.setContext("你说");
        ref.setContext("你说");
        // With word scores even a short contextual input can gain a reading.
        // Here its evidence is insufficient to change the automatic choice.
        Engine.Candidate old=ranked(ref,code).get(0);
        for (List<Engine.Candidate> row:Arrays.asList(e.query(code),ranked(e,code))) {
            Engine.Candidate top=row.get(0);
            check(top.text.equals(old.text) && top.consumed==old.consumed && !top.completion,
                    "weak contextual reply changed Space");
            Engine.Candidate reply=find(row,"你什么时候回来");
            check(row.indexOf(reply)<5 && reply.consumed==code.length()
                    && code.equals(initials(e.pinyinOf(reply))),"short contextual initials");
        }
        e.resetSession("chat");
        ref.resetSession("chat");
        for (String input:new String[]{"2745","9477","99293",code}) {
            List<Engine.Candidate> first=e.query(input,false);
            List<Engine.Candidate> with=e.rerankCopy(first);
            List<Engine.Candidate> direct=new ArrayList<>();
            for (Engine.Candidate c:first) if (!c.completion) direct.add(c);
            List<Engine.Candidate> without=e.rerankCopy(direct);
            Engine.Candidate a=(with==null ? first : with).get(0);
            Engine.Candidate b=(without==null ? direct : without).get(0);
            check(a.text.equals(b.text) && a.consumed==b.consumed && !a.completion,"tap changed choice");
        }
    }

    private static void coldReplies(Engine e,Engine ref) {
        String empty=Engine.toT9("nmtykm");
        List<Engine.Candidate> fallback=ref.query(empty,false);
        check(!fallback.isEmpty(),"missing model must still allow a cut");
        for (Engine.Candidate c:fallback)
            check(c.consumed>0 && c.consumed<empty.length() && ref.current(c),"no complete baseline path");
        List<Engine.Candidate> frame=e.query(empty,false);
        check(!frame.isEmpty() && frame.get(0).text.equals("你明天有空吗"),"fill empty first frame");
        for (String[] pair:new String[][]{{"nmtykm","你明天有空吗"},{"jtwscsm","今天晚上吃什么"},
                {"zdxxb","早点休息吧"},{"nsmshhl","你什么时候回来"},{"wmyqqcfb","我们一起去吃饭吧"}}) {
            String code=Engine.toT9(pair[0]);
            List<Engine.Candidate> list=ranked(e,code);
            Engine.Candidate head=list.get(0);
            check(head.text.equals(pair[1]) && head.consumed==code.length(),"complete cold reply "+pair[0]);
            check(code.equals(initials(e.pinyinOf(head))),"terminal digit and reading "+pair[0]);
            int shown=0;
            for (Engine.Candidate item:list) if (item.text.equals(head.text)) shown++;
            check(shown==1,"unique whole sentence "+pair[0]);
        }
        e.offerEmpty=false;
        find(ranked(e,empty),"你明天有空吗");
        String digits = Engine.toT9("dsjcjhl");
        Engine.Candidate alternative = page(e, digits, "多试几次就好了");
        List<Engine.Candidate> row = ranked(e, digits);
        int at = -1;
        for (int i = 0; i < row.size(); i++) {
            if (!row.get(i).text.equals(alternative.text)) continue;
            check(at < 0, "unique clause fallback");
            at = i;
        }
        check(at >= 5 && at < 9 && digits.equals(initials(e.pinyinOf(row.get(at)))), "late aligned clause");
        Engine.SelectResult chosen = e.selectDeferred(digits, row.get(at), false);
        check(alternative.text.equals(chosen.commit) && chosen.remaining.isEmpty(), "select entire clause");
        for (String[] pair : new String[][]{{"62739", "买不起房子"}, {"69759", "哪有时间玩"},
                {"699746", "你微笑时很美"}}) {
            e.resetSession("short clause");
            Engine.Candidate c = page(e, pair[0], pair[1], 5);
            Engine.SelectResult result = e.selectDeferred(pair[0], c, false);
            check(c.text.equals(result.commit) && result.remaining.isEmpty(), "choose short clause");
        }
        e.resetSession("distinct replies");
        page(e, "57595", "就是开心了");
        page(e, "22444", "吃吃该喝喝");
        e.resetSession("clause");
        e.offerEmpty=true;
    }

    // A page of prefixes must not send every remaining aligned choice
    // below the entire 240-item character and word appendix.
    private static void secondPage(Engine e) {
        String code=Engine.toT9("wmyqqcfb");
        e.resetSession("alternate");
        e.t9=true;
        List<Engine.Candidate> row=ranked(e,code);
        HashSet<String> distinct=new HashSet<>();
        Engine.Candidate selectable=null;
        int partial=0;
        check(row.size()>=18 && row.get(0).text.equals("我们一起去吃饭吧"),"preserve first reply");
        for (int i=9;i<18;i++) {
            Engine.Candidate c=row.get(i);
            if (c.consumed<code.length()) { partial++; continue; }
            if (c.text.length()!=code.length() || c.completion) continue;
            check(code.equals(initials(e.pinyinOf(c))) && distinct.add(c.text),"valid alternate reading");
            selectable=c;
        }
        check(partial>=4 && distinct.size()>=2 && e.current(selectable),"share second page with prefix cuts");
        Engine.SelectResult pick=e.selectDeferred(code,selectable,false);
        check(selectable.text.equals(pick.commit) && pick.remaining.isEmpty(),"select second-page sentence");
        e.resetSession("chat");
    }

    private static void contextual(Engine e,Engine ref) {
        final String code=Engine.toT9("wjdnsdhsydld");
        final String reply="我觉得你说的还是有道理的";
        for (Engine model:new Engine[]{e,ref}) {
            model.resetSession("chat");
            model.t9=true;
            model.setContext("刚才你说的");
        }
        List<Engine.Candidate> row=ranked(e,code);
        Engine.Candidate original=ranked(ref,code).get(0);
        // The word model can promote a better aligned sentence. The original
        // mixed reading must remain selectable and consume the same digits.
        Engine.Candidate kept=find(row,original.text);
        check(row.indexOf(kept)<5 && kept.consumed==original.consumed && !kept.completion,
                "contextual ranking dropped the original conversion");
        Engine.Candidate match=find(row,reply);
        check(row.get(0)==match && !match.completion && match.consumed==code.length()
                && match.omitted==code.length() && code.equals(initials(e.pinyinOf(match))),
                "aligned contextual reading");
        check(e.query(code).get(0).text.equals(reply),"blocking and deferred Space disagree");
        Engine.Candidate prefix=null;
        for (Engine.Candidate c:row.subList(0,Math.min(9,row.size()))) {
            if (c.text.equals("我觉得")) { prefix=c; break; }
            check(!c.text.equals("我觉"),"weak fragment outranked a common word");
        }
        check(prefix!=null && prefix.consumed==3 && e.current(prefix),"contextual prefix");
        Engine.SelectResult part=e.selectDeferred(code,prefix,false);
        check(part.remaining.equals(code.substring(3)) && e.pendingText().equals("我觉得"),
                "consumed a mixed spelling instead of three initials");
        check(ranked(e,part.remaining).get(0).text.equals(reply.substring(3)),"carry the aligned suffix");
        e.undoPendingPick();
        check(e.pendingText().isEmpty(),"undo contextual prefix");
        // A highly ambiguous numeric opening should offer another real
        // word, even if all the aligned sentences start with 我已经.
        e.setContext("你什么时候回来");
        String digits="9959453575";
        row=ranked(e,digits);
        find(row,"我已经在回家的路上了");
        Engine.Candidate alternative=null;
        for (Engine.Candidate c:row.subList(0,Math.min(9,row.size())))
            if (c.text.equals("现在")) alternative=c;
        check(alternative!=null && alternative.consumed==2,"common alternative for 99");
        part=e.selectDeferred(digits,alternative,false);
        check(part.commit==null && part.remaining.equals(digits.substring(2))
                && e.pendingText().equals("现在"),"alternative must consume only its own keys");
        check(!ranked(e,part.remaining).isEmpty(),"continue after a different opening");
        e.undoPendingPick();
        e.setContext("刚才你说的");
        match=find(ranked(e,code),reply);
        baseline(e,ref,Engine.toT9("womenshizhongguoren"));
        baseline(e,ref,Engine.toT9("jtwanshangyqchifanma"));
        baseline(e,ref,code.substring(0,3)+"'"+code.substring(3));
        baseline(e,ref,"555555555555");
        e.offerNext=ref.offerNext=false;
        check(!e.current(match),"opt-out invalidates a contextual reply");
        baseline(e,ref,code);
        e.offerNext=ref.offerNext=true;
        e.enhanceIncomplete=ref.enhanceIncomplete=false;
        baseline(e,ref,code);
        e.enhanceIncomplete=ref.enhanceIncomplete=true;
        e.privacy=ref.privacy=true;
        baseline(e,ref,code);
        e.privacy=ref.privacy=false;
        e.setContext("验证码");
        ref.setContext("验证码");
        baseline(e,ref,code);
        check(!e.current(match) && e.selectDeferred(code,match,false).commit==null,"stale reply");
        e.resetSession("chat");
        ref.resetSession("chat");
    }

    private static Engine.Candidate page(Engine e, String code, String word) {
        return page(e, code, word, 0);
    }

    private static Engine.Candidate page(Engine e, String code, String word, int from) {
        List<Engine.Candidate> row = ranked(e, code);
        for (int i = 0; i < Math.min(9, row.size()); i++) {
            Engine.Candidate c = row.get(i);
            if (!c.completion && !c.isSymbol() && c.text.equals(word)) {
                check(i >= from, "unexpected promotion " + code + "/" + word);
                check(e.current(c) && c.consumed == word.length(), "unaligned " + code + "/" + word);
                check(initials(e.pinyinOf(c)).equals(code.substring(0, c.consumed)), "wrong reading " + word);
                return c;
            }
        }
        throw new AssertionError("missing " + code + "/" + word + " on first page");
    }

    private static void shortAlternatives(Engine e, Engine ref) {
        e.t9 = ref.t9 = true;
        int before = e.user.recordCount();
        for (String[] pair : new String[][]{{"974", "早上好"}, {"996", "谢谢你"}, {"9246", "我不怪你"},
                {"35974", "大家晚上好"}, {"59396", "可以带我吗"}, {"772998", "实时操作系统"}}) {
            String keys = pair[0], word = pair[1];
            e.resetSession("short-replies");
            List<Engine.Candidate> direct = e.query(keys);
            String original = visible(direct);
            e.resetSession("short-replies");
            List<Engine.Candidate> row = ranked(e, keys);
            check(original.equals(visible(row)), "initials must agree after reranking " + keys);
            if (!keys.equals("9246")) check(row.get(0).text.equals(word), "cold first " + keys);
            Engine.Candidate candidate = page(e, keys, word);
            Engine.SelectResult pick = e.selectDeferred(keys, candidate, false);
            check(word.equals(pick.commit) && pick.remaining.isEmpty(), "commit every digit once " + keys);
        }
        check(e.user.recordCount() == before, "test selections must not train the model");
        e.resetSession("short-replies");
        ref.resetSession("short-replies");
        e.privacy = ref.privacy = true;
        baseline(e, ref, "974");
        baseline(e, ref, "9246");
        e.privacy = ref.privacy = false;
        e.resetSession("");
        ref.resetSession("");
    }

    private static Engine.Candidate cut(Engine e, String keys, String text, int consumed, int depth) {
        Engine.Candidate c = ranked(e, keys).stream().limit(depth)
                .filter(v -> v.text.equals(text) && v.consumed == consumed).findFirst()
                .orElseThrow(() -> new AssertionError(keys + " missing " + text + "/" + consumed));
        check(e.current(c), "live cut " + text);
        return c;
    }

    private static void singleDigitAlternatives(Engine e) {
        e.t9 = true;
        e.privacy = false;
        int records = e.user.recordCount();
        for (boolean deferred : new boolean[]{false, true}) {
            for (String[] pair : new String[][]{{"596", "叫"}, {"696", "没"}}) {
                String code = pair[0], first = pair[1];
                e.resetSession("");
                Engine.Candidate start = cut(e, code, first, 1, 90);
                check("96".equals(e.selectDeferred(code, start, false).remaining), "initial " + first);
                List<Engine.Candidate> row = deferred ? ranked(e, "96") : e.query("96");
                Engine.Candidate single = null, full = null;
                for (Engine.Candidate c : row.subList(0, Math.min(row.size(), 45))) {
                    if (!c.text.equals("我") || c.corrected || c.completion) continue;
                    if (c.consumed == 1) single = c;
                    if (c.consumed == 2) full = c;
                }
                check(single != null && single.alternateCut && full != null, "both 我 readings " + code);
                check("6".equals(e.selectDeferred("96", single, false).remaining), "keep final key");
                Engine.Candidate last = cut(e, "6", "吗", 1, 36);
                e.undoPendingPick();
                check(first.equals(e.pendingText()) && !e.current(last), "undo one digit");
                Engine.Candidate again = cut(e, "96", "我", 1, 45);
                check("6".equals(e.selectDeferred("96", again, false).remaining), "reselect initial");
                Engine.Candidate end = cut(e, "6", "吗", 1, 36);
                check((first + "我吗").equals(e.selectDeferred("6", end, false).commit), "finish " + code);
                e.resetSession("");
                e.selectDeferred(code, cut(e, code, first, 1, 90), false);
                full = cut(e, "96", "我", 2, 9);
                check((first + "我").equals(e.selectDeferred("96", full, false).commit), "full spelling");
            }
        }
        e.resetSession("");
        cut(e, "64535", "你", 2, 9);
        cut(e, "64535", "你", 1, 45);
        check(e.user.recordCount() == records, "do not learn the intermediate choices");
        e.resetSession("");
    }

    private static void syllableChoices(Engine e) {
        int records = e.user.recordCount();
        for (String[] pair : new String[][]{
                {"jie", "节"}, {"jie", "饥饿"}, {"543", "姐"}, {"5464", "另"},
                {"5464", "厘米"}, {"7436", "什"}, {"5426", "教"}, {"94826", "主播"},
                {"3426", "迪奥"}, {"3426", "点"}, {"9464", "星"}}) {
            String code = pair[0], text = pair[1];
            e.t9 = Engine.isDigit(code.charAt(0));
            e.resetSession("");
            Engine.Candidate item = cut(e, code, text, code.length(), 9);
            check(!item.completion && !item.corrected, "literal reading " + text);
            check(text.equals(e.selectDeferred(code, item, false).commit), "single or split " + text);
        }
        e.resetSession("");
        check(cut(e, "3426", "电子木鱼", 4, 9).completion, "preserve the first official suggestion");
        check(cut(e, "3426", "电子榨菜", 4, 36).completion, "keep the alternative extension selectable");
        e.resetSession("");
        check(!cut(e, "9464", "悉尼", 4, 18).completion, "literal reading on the next page");
        cut(e, "9464", "我很难过", 4, 9);
        e.t9 = false;
        for (String[] pair : new String[][] {{"jian", "简单", "吉安"}, {"yuan", "原因", "预案"}}) {
            e.resetSession("");
            String keys = pair[0];
            Engine.Candidate split = cut(e, keys, pair[2], keys.length(), 18);
            check(!split.completion && !split.corrected, "two literal syllables " + pair[2]);
            Engine.Candidate common = cut(e, keys, pair[1], keys.length(), 9);
            check(common.completion, "tap-only completion " + pair[1]);
            check(pair[1].equals(e.selectDeferred(keys, common, false).commit), "commit " + pair[1]);
        }
        e.resetSession("");
        check(cut(e, "youli", "有利有弊", 5, 9).completion, "keep a familiar idiom");
        // A collision with a four-character term must not cost a full word or an attested reply.
        e.t9 = true;
        for (String[] pair : new String[][]{{"5348", "客户"}, {"5348", "劳动合同"}, {"9332", "微分方程"},
                {"9332", "无法反驳"}, {"2353", "不定积分"}, {"9674", "我没去过"}, {"6222", "你吃不吃"}}) {
            e.resetSession("");
            Engine.Candidate item = cut(e, pair[0], pair[1], 4, 9);
            check(!item.corrected && !item.completion, "whole reading " + pair[1]);
            check(pair[1].equals(e.selectDeferred(pair[0], item, false).commit), "select " + pair[1]);
        }
        e.t9 = false;
        check(e.user.recordCount() == records, "replay must not learn syllables");
        e.resetSession("");
    }

    private static void expandedFields(Engine e) {
        e.t9 = true;
        e.resetSession("");
        int records = e.user.recordCount();
        String code = "96534", term = "智能快递柜";
        Engine.Candidate c = cut(e, code, term, 5, 18);
        check(!c.completion && !c.corrected && "zhi'neng'kuai'di'gui".equals(e.pinyinOf(c)),
                "verify every digit of a field term");
        check(term.equals(e.selectDeferred(code, c, false).commit), "commit a field term without learning");
        e.resetSession("");
        cut(e, "96522", "项目里程碑", 5, 18);
        cut(e, "3595", "都记下了", 4, 180);
        Set<String> old = WordPack.suppressedWords;
        try {
            WordPack.suppressedWords = Collections.singleton(term);
            check(ranked(e, code).stream().noneMatch(v -> v.text.equals(term)), "respect hidden words");
        } finally {
            WordPack.suppressedWords = old;
        }
        e.resetSession("");
        e.offerStarters = false;
        try {
            check(ranked(e, code).stream().noneMatch(v -> v.text.equals(term)), "starters disabled");
        } finally {
            e.offerStarters = true;
        }
        e.setContext("验证码");
        check(ranked(e, code).stream().noneMatch(v -> v.text.equals(term)), "skip sensitive context");
        check(e.user.recordCount() == records, "displaying fields does not train on input");
        e.resetSession("");
    }

    private static void pickedTerms(Engine e) {
        int records = e.user.recordCount();
        e.t9 = true;
        e.resetSession("");
        String keys = "8995";
        for (String head : new String[]{"天", "线"}) {
            Engine.SelectResult step = e.selectDeferred(keys, cut(e, keys, head, 1, 200), false);
            check(step.commit == null && step.remaining.equals(keys.substring(1)), "one initial " + head);
            keys = step.remaining;
        }
        Engine.Candidate end = cut(e, keys, "阵列", 2, 18);
        e.undoPendingPick();
        check(!e.current(end) && e.selectDeferred(keys, end, false).commit == null
                && e.pendingText().equals("天"), "undo invalidates an indexed ending");
        check(keys.equals(e.selectDeferred("995", cut(e, "995", "线", 1, 200), false).remaining),
                "redo the second cut");
        check("天线阵列".equals(e.selectDeferred(keys, cut(e, keys, "阵列", 2, 18), false).commit),
                "a specialist ending commits with its chosen prefix");

        // The repeated keys have meaning only after selecting the prefix.
        e.resetSession("");
        check(e.selectDeferred("9777", cut(e, "9777", "需", 1, 200), false).remaining.equals("777"),
                "retain each repeated initial");
        check(e.selectDeferred("777", cut(e, "777", "求", 1, 200), false).remaining.equals("77"),
                "retain the two-key ending");
        Engine.Candidate ending = cut(e, "77", "评审", 2, 18);
        check("ping'shen".equals(e.pinyinOf(ending)), "the ending uses the confirmed pronunciation");
        e.undoPendingPick();
        check(!e.current(ending) && e.selectDeferred("77", ending, false).commit == null
                && e.pendingText().equals("需"), "retire the old field ending on undo");
        check("77".equals(e.selectDeferred("777", cut(e, "777", "求", 1, 200), false).remaining),
                "redo the field prefix");
        check("需求评审".equals(e.selectDeferred("77", cut(e, "77", "评审", 2, 18), false).commit),
                "the prefix and ending commit exactly once");
        e.resetSession("");
        check("93".equals(e.selectDeferred("993", cut(e, "993", "装", 1, 200), false).remaining),
                "preserve a deep single-key cut");
        check("装箱单".equals(e.selectDeferred("93", cut(e, "93", "箱单", 2, 18), false).commit),
                "one picked syllable can constrain the rest");

        e.t9 = false;
        e.resetSession("");
        keys = "nibsls";
        for (String head : new String[]{"拟", "薄", "水"}) {
            int n = head.equals("拟") ? 2 : 1;
            Engine.SelectResult step = e.selectDeferred(keys, cut(e, keys, head, n, 200), false);
            check(step.commit == null && step.remaining.equals(keys.substring(n)), "mixed initials " + head);
            keys = step.remaining;
        }
        end = cut(e, keys, "铝石", 2, 18);
        check(e.selectDeferred("lsx", end, false).commit == null, "reject stale keys for indexed ending");
        check("拟薄水铝石".equals(e.selectDeferred(keys, end, false).commit), "legacy umlaut reading");
        check(e.user.recordCount() == records, "looking up a cut must not record the pending text");
        e.resetSession("");
    }

    private static void numericCuts(Engine e) {
        e.t9 = true;
        e.resetSession("digits");
        int records = e.user.recordCount();
        String code = "96753";
        check(ranked(e, code).get(0).text.equals("我马上就到"), "cold complete reply");
        Engine.Candidate term = page(e, "39969", "大语言模型");
        check("大语言模型".equals(e.selectDeferred("39969", term, false).commit), "curated term");
        e.resetSession("no-learning");
        e.privacy = true;
        Engine.Candidate first = page(e, code, "我");
        check("6753".equals(e.selectDeferred(code, first, false).remaining), "do not consume the next initial");
        Engine.Candidate after = page(e, "6753", "马上");
        check("53".equals(e.selectDeferred("6753", after, false).remaining), "second cut");
        Engine.Candidate old = page(e, "53", "就");
        e.undoPendingPick();
        check(e.pendingText().equals("我") && !e.current(old), "undo invalidates the old suffix");
        check(e.selectDeferred("6753", old, false).commit == null && e.pendingText().equals("我"),
                "a stale cut must not change the composition");
        String rest = "6753";
        for (String word : new String[]{"马上", "就", "到"}) {
            Engine.Candidate c = page(e, rest, word);
            Engine.SelectResult result = e.selectDeferred(rest, c, true);
            check(rest.substring(word.length()).equals(result.remaining), "consume exactly one key per character");
            rest = result.remaining;
            if (rest.isEmpty()) check("我马上就到".equals(result.commit), "whole private sentence");
        }
        check(e.user.recordCount() == records, "no learning from private cuts");
        e.resetSession("no-learning");
        first = page(e, code, "我");
        e.selectDeferred(code, first, false);
        after = page(e, "6753", "马上");
        e.privacy = false;
        check(!e.current(after), "private suffix crossed a privacy boundary");
        e.cancelPending();
        e.resetSession("digits");
        check(ranked(e, "96").get(0).consumed == 2, "whole syllable outside the original composition");
    }

    private static void emptyRows(Engine e) {
        e.t9=true;
        for (String code:new String[]{"96753","297","35727","87969"}) {
            e.resetSession("digits");
            e.privacy=!code.equals("87969");
            if (!e.privacy) e.setContext("对对对");
            check(!e.query(code,false).isEmpty() && !e.query(code).isEmpty(),"visible row "+code);
            List<Engine.Candidate> row=ranked(e,code);
            check(!row.isEmpty(),"empty after rerank "+code);
            Engine.Candidate cut=row.get(0);
            check(e.current(cut) && !cut.completion && !cut.prediction
                    && cut.consumed>0 && cut.consumed<code.length(),"real numeric prefix "+code);
            Engine.SelectResult part=e.selectDeferred(code,cut,false);
            check(part.commit==null && part.remaining.equals(code.substring(cut.consumed))
                    && e.pendingText().equals(cut.text),"prefix leaves unconsumed digits "+code);
            check(!e.current(cut) && !ranked(e,part.remaining).isEmpty(),"continue after cut "+code);
            e.undoPendingPick();
            check(e.pendingText().isEmpty(),"undo fallback "+code);
            e.privacy=!e.privacy;
            check(!e.current(cut),"privacy switch invalidates cut "+code);
        }
        e.privacy=false;
        e.resetSession("");
    }

    private static void alternateEndings(Engine e) {
        e.t9 = true;
        e.privacy = false;
        e.resetSession("alternate endings");
        int records = e.user.recordCount();
        String code = "5594";
        for (boolean deferred : new boolean[]{true, false}) {
            List<Engine.Candidate> row = deferred ? ranked(e, code) : e.query(code);
            Engine.Candidate prefix = null;
            boolean whole = false;
            for (int i = 0; i < Math.min(36, row.size()); i++) {
                Engine.Candidate c = row.get(i);
                if (c.text.equals("看了") && c.consumed == 2 && i < 9) prefix = c;
                if (c.text.equals("看了一会") && c.consumed == code.length()) whole = true;
            }
            check(whole && prefix != null, "a shared prefix and a non-leading reply");
            check(e.selectDeferred(code, prefix, false).remaining.equals("94"), "exact prefix cut");
            Engine.Candidate tail = page(e, "94", "一会");
            check(e.selectDeferred("948", tail, false).commit == null, "edited digits reject stale ending");
            check(e.pendingText().equals("看了"), "edited digits preserve the selected prefix");
            check(ranked(e, "948").stream().noneMatch(c -> c.text.equals("一会") && c.consumed == 3),
                    "do not reuse a shorter spelling");
            if (deferred) {
                e.undoPendingPick();
                check(!e.current(tail) && e.pendingText().isEmpty(), "undo retires alternative endings");
            } else {
                check("看了一会".equals(e.selectDeferred("94", page(e, "94", "一会"), false).commit),
                        "finish an alternative reply");
            }
        }
        e.resetSession("compound terms");
        List<Engine.Candidate> row = ranked(e, "9339");
        Engine.Candidate term = null;
        for (int i = 0; i < Math.min(36, row.size()); i++)
            if (row.get(i).text.equals("移动电源")) term = row.get(i);
        check(term != null && term.consumed == 4 && initials(e.pinyinOf(term)).equals("9339"),
                "compound matches each digit");
        check("移动电源".equals(e.selectDeferred("9339", term, false).commit), "compound selection");
        check(e.user.recordCount() == records, "reading alternatives does not learn them");
        e.resetSession("digits");
    }

    private static void spokenPairs(Engine e) {
        e.resetSession("four-syllable readings");
        e.t9 = true;
        e.privacy = false;
        for (String[] pair : new String[][]{
                {"xinggeshiran", "性格使然"}, {"xinxiongkuanda", "心胸宽大"},
                {"fashaokanbing", "发烧看病"}}) {
            String code = Engine.toT9(pair[0]);
            Engine.Candidate first = cut(e, code, pair[1], code.length(), 1);
            check(first.omitted == 0 && !first.corrected, "keep the intact reading " + pair[1]);
            check(e.query(code).get(0).text.equals(pair[1]), "same direct reading " + pair[1]);
        }
        for (String[] pair : new String[][]{
                {"jintianganma", "今天干吗"}, {"chongcaoduotang", "虫草多糖"},
                {"ningjiaoqiangdu", "凝胶强度"}, {"zhifachengben", "执法成本"},
                {"zhaobieniu", "找别扭"}, {"meiguodaxuan", "美国大选"},
                {"qimiaonanyou", "奇妙男友"}, {"bukeyuliao", "不可预料"}}) {
            String code = Engine.toT9(pair[0]);
            cut(e, code, pair[1], code.length(), 5);
        }
        for (String[] pair : new String[][]{
                {"zhaobieniu", "小别扭的"}, {"meiguodaxuan", "美国法院的"},
                {"qimiaonanyou", "平安漫游"}}) {
            String code = Engine.toT9(pair[0]);
            cut(e, code, pair[1], code.length(), 9);
        }
        e.t9 = false;
        for (String[] pair : new String[][]{
                {"danyianjisuan", "单一氨基酸"}, {"rongjirehecheng", "溶剂热合成"},
                {"wutangkafei", "无糖咖啡"}, {"kangyanghuachengfen", "抗氧化成分"},
                {"anjisuanhanliang", "氨基酸含量"}, {"yufangaizibing", "预防艾滋病"},
                {"mianyiyinzi", "免疫因子"}, {"zhibeibianhua", "植被变化"}, {"shiyanfanshi", "实验范式"},
                {"sulianmoshi", "苏联模式"}, {"goujianliushuixian", "构建流水线"}, {"bufapeijian", "补发配件"}}) {
            checkWholeTerm(e, pair[0], pair[1]);
        }
        for (String[] pair : new String[][]{
                {"kangyanghuachengfen", "抗氧化成份"}, {"yufangaizibing", "预防爱滋病"},
                {"shiyongqixian", "试用期限"}, {"anjisuanzhihuan", "胺基酸置换"},
                {"hutongjiemian", "互通介面"}, {"yingguangwenduji", "萤光温度计"},
                {"ganxi", "干洗"}, {"jiji", "唧唧"}, {"zongji", "踪迹"},
                {"shuxi", "梳洗"}, {"nishangjixiao", "你上技校"}}) {
            for (boolean deferred : new boolean[]{false, true}) {
                e.resetSession("whole alternate reading");
                String code = pair[0];
                List<Engine.Candidate> row = deferred ? ranked(e, code) : e.query(code);
                Engine.Candidate c = row.stream().limit(9).filter(item -> pair[1].equals(item.text))
                        .findFirst().orElseThrow(() -> new AssertionError(code + " " + visible(row)));
                check(!c.completion && !c.corrected && c.omitted == 0 && c.consumed == code.length(),
                        "full reading " + c.text);
                check(c.text.equals(e.selectDeferred(code, c, false).commit), "commit " + c.text);
            }
        }
        e.resetSession("homophones with prefix cuts");
        check(cut(e, "shiyongqixian", "使用期限的", 13, 5).completion, "keep tap-only extension");
        cut(e, "shiyongqixian", "使用", 7, 9);
        cut(e, "shiyongqixian", "实用", 7, 9);
        e.t9 = true;
        for (String[] pair : new String[][]{
                {"ningjiaoqiangdu", "凝胶强度"}, {"zhibeibianhua", "植被变化"},
                {"chunengdianzhan", "储能电站"}, {"lailiaojianyan", "来料检验"},
                {"chaocanshu", "超参数"}, {"baoxiaodan", "报销单"}, {"buganshui", "不敢睡"}}) {
            checkWholeTerm(e, Engine.toT9(pair[0]), pair[1]);
        }
        e.resetSession("spelled T9 alternatives");
        cut(e, Engine.toT9("baoxiandan"), "保险单", 10, 5);
    }

    private static void checkWholeTerm(Engine e, String code, String word) {
        for (boolean deferred : new boolean[]{false, true}) {
            e.resetSession("spelled term");
            Engine.Candidate c = (deferred ? ranked(e, code) : e.query(code)).get(0);
            check(c.text.equals(word) && !c.completion && !c.corrected && c.consumed == code.length(),
                    "whole typed reading " + word + " vs " + c.text);
            check(word.equals(e.selectDeferred(code, c, false).commit), "commit " + word);
        }
    }

    private static void indexedPrefix(Engine e) {
        e.resetSession("numeric word from a supplementary index");
        e.t9 = true;
        e.privacy = false;
        int records = e.user.recordCount();
        String code = Engine.toT9("mcohsjwl");
        for (boolean deferred : new boolean[]{true, false}) {
            List<Engine.Candidate> row = deferred ? ranked(e, code) : e.query(code);
            Engine.Candidate prefix = row.stream().filter(c -> c.text.equals("脉冲耦合")
                    && c.consumed == 4).findFirst().orElse(null);
            check(prefix != null && initials(e.pinyinOf(prefix)).equals(code.substring(0, 4)),
                    "indexed opening with an explicit reading");
            check(code.substring(4).equals(e.selectDeferred(code, prefix, false).remaining)
                    && e.pendingText().equals(prefix.text), "indexed opening is actually selected");
            String rest = code.substring(4);
            Engine.Candidate suffix = ranked(e, rest).stream().filter(c -> c.text.equals("神经网络"))
                    .findFirst().orElse(null);
            check(suffix != null && suffix.consumed == 4, "selection preserves the remaining four digits");
            if (deferred) {
                e.undoPendingPick();
                check(e.pendingText().isEmpty() && !e.current(suffix), "undo retires indexed opening");
            } else {
                check("脉冲耦合神经网络".equals(e.selectDeferred(rest, suffix, false).commit),
                        "indexed word committed exactly once");
            }
        }
        check(e.user.recordCount() == records, "trying an indexed opening does not create a record");
        e.resetSession("digits");
    }

    private static void reopenDigits(Engine e) {
        e.t9 = true;
        e.privacy = false;
        String keys = "46767445", remaining = keys.substring(1);
        int records = e.user.recordCount();
        for (boolean deferred : new boolean[]{true, false}) {
            e.resetSession("reopen");
            List<Engine.Candidate> choices = deferred ? ranked(e, keys) : e.query(keys);
            Engine.Candidate cut = choices.stream().filter(c -> c.consumed == 1 && c.text.equals("嗨"))
                    .findFirst().orElse(null);
            check(cut != null && e.current(cut), "a non-leading initial is selectable");
            check(e.selectDeferred(keys, cut, false).remaining.equals(remaining), "exact one-digit cut");
            Engine.Candidate next = page(e, remaining, "你什么时候回来");
            check(next.consumed == remaining.length() && e.current(next), "reopen from selected character");
            if (deferred) {
                e.undoPendingPick();
                check(e.pendingText().isEmpty() && !e.current(next), "no stale extension after undo");
            } else {
                check("嗨你什么时候回来".equals(e.selectDeferred(remaining, next, false).commit),
                        "whole selection with a new opening");
            }
        }
        check(e.user.recordCount() == records, "trying an alternative creates no history");
        e.resetSession("digits");
    }

    private static void spelledOpenings(Engine e) {
        int records = e.user.recordCount();
        for (boolean digits : new boolean[]{false, true}) {
            e.resetSession("two syllables within one spelling");
            e.t9 = digits;
            String raw = "xianxiazhouyaoquwaidicanjiabisai";
            String code = digits ? Engine.toT9(raw) : raw;
            Engine.Candidate xi = ranked(e, code).stream().limit(200)
                    .filter(c -> "汐".equals(c.text) && c.consumed == 2)
                    .findFirst().orElseThrow(() -> new AssertionError("missing split xi + an"));
            check(e.selectDeferred(code, xi, false).remaining.equals(code.substring(2)),
                    "separate xi from an");
            Engine.Candidate suffix = ranked(e, code.substring(2)).get(0);
            check(e.current(suffix) && !e.current(xi), "after the split, only the suffix is active");
            e.undoPendingPick();
            check(e.pendingText().isEmpty() && !e.current(suffix), "undo the split opening");
        }
        e.resetSession("two-syllable homophones");
        e.t9 = true;
        String input = Engine.toT9("taoxundeshengyin");
        List<Engine.Candidate> row = ranked(e, input);
        Engine.Candidate noun = row.stream().limit(27).filter(c -> "陶埙".equals(c.text))
                .findFirst().orElseThrow(() -> new AssertionError("missing same-key noun"));
        check(noun.consumed == 6 && "tao'xun".equals(e.pinyinOf(noun)) && !noun.corrected && !noun.completion,
                "literal noun reading");
        check(e.selectDeferred(input, noun, false).remaining.equals(Engine.toT9("deshengyin"))
                        && e.pendingText().equals("陶埙"), "keep the rest of the sentence");
        Engine.Candidate ending = ranked(e, input.substring(noun.consumed)).get(0);
        check(e.current(ending) && !e.current(noun), "activate the ending for the chosen noun");
        e.undoPendingPick();
        check(e.pendingText().isEmpty() && !e.current(ending), "undo the whole noun");
        check(e.user.recordCount() == records, "an undone cut must not be learned");
        e.resetSession("digits");
    }

    private static void fieldReadings(Engine e) {
        int records = e.user.recordCount();
        for (String[] item : new String[][] {{"weiguanzuzhi", "微观组织"},
                {"shenglitiaojian", "胜利条件"}, {"8243364585464", "台风路径"}}) {
            e.resetSession("field or assembly");
            String code = item[0];
            e.t9 = Character.isDigit(code.charAt(0));
            Engine.Candidate best = ranked(e, code).get(0);
            check(best.text.equals(item[1]) && best.consumed == code.length() && !best.completion,
                    "specialist or established reading " + item[1]);
            Engine.SelectResult result = e.selectDeferred(code, best, false);
            check(item[1].equals(result.commit) && result.remaining.isEmpty(), "full selection " + code);
        }
        e.t9 = false;
        for (String[] item : new String[][] {{"quededaojia", "缺德到家"}, {"jianshiniba", "监视你吧"},
                {"keyiyouxiaokong", "可以有效控"}, {"zhongfengxianzhao", "中风先兆"}}) {
            e.resetSession("cold reading");
            String code = item[0];
            List<Engine.Candidate> row = ranked(e, code);
            Engine.Candidate full = row.stream().limit(9).filter(c -> item[1].equals(c.text))
                    .findFirst().orElseThrow(() -> new AssertionError("complete word " + code));
            check(full.consumed == code.length() && !full.completion && !full.corrected,
                    "full match " + code);
            Engine.SelectResult selected = e.selectDeferred(code, full, false);
            check(item[1].equals(selected.commit) && selected.remaining.isEmpty(), "commit " + code);
        }
        // The same four initials can be an idiom or a daily utterance.
        for (boolean deferred : new boolean[] {false, true}) {
            e.resetSession("classic and chat");
            List<Engine.Candidate> row = deferred ? ranked(e, "gwjy") : e.query("gwjy");
            check("古为今用".equals(row.get(0).text), "retain the idiom");
            Engine.Candidate chat = row.stream().limit(9).filter(c -> "给我加油".equals(c.text))
                    .findFirst().orElseThrow(() -> new AssertionError("also offer a daily reply"));
            check(chat.consumed == 4 && !chat.completion && !chat.corrected, "use all four initials");
            check(row.stream().filter(c -> chat.text.equals(c.text)).count() == 1, "unique daily reply");
            Engine.SelectResult selected = e.selectDeferred("gwjy", chat, false);
            check(chat.text.equals(selected.commit) && selected.remaining.isEmpty(), "select daily reply");
        }
        e.resetSession("classic without chat");
        e.offerStarters = false;
        check(ranked(e, "gwjy").stream().limit(9).noneMatch(c -> "给我加油".equals(c.text)),
                "disabled starter should not be inserted");
        e.offerStarters = true;
        // Keep both a common reading and a missing two-character term.
        for (String[] item : new String[][] {
                {"guip", "鬼片", "硅片", "gui'pian"},
                {"hunp", "魂魄", "混拼", "hun'pin"},
                {"daik", "贷款", "带宽", "dai'kuan"},
                {"kuc", "库存", "裤长", "ku'chang"}}) {
            String code = item[0];
            for (boolean deferred : new boolean[]{false, true}) {
                e.resetSession("mixed term");
                List<Engine.Candidate> row = deferred ? ranked(e, code) : e.query(code);
                check(row.get(0).text.equals(item[1]), "ordinary mixed reading " + code);
                Engine.Candidate term = row.stream().limit(9).filter(c -> c.text.equals(item[2]))
                        .findFirst().orElseThrow(() -> new AssertionError("mixed alternative " + code));
                check(row.stream().filter(c -> c.text.equals(item[2])).count() == 1, "unique alternative");
                check(term.consumed == code.length() && !term.corrected && !term.completion
                        && item[3].equals(e.pinyinOf(term)), "mixed reading " + code);
                Engine.SelectResult pick = e.selectDeferred(code, term, false);
                check(item[2].equals(pick.commit) && pick.remaining.isEmpty(), "commit mixed pair " + code);
            }
        }
        // An a/e/o may be an initial in its own right, even when another
        // legitimate interpretation absorbs it into the previous syllable.
        for (String[] entry : new String[][] {
                {"tsejz", "特色建筑", "碳酸二甲酯", "tan'suan'er'jia'zhi"},
                {"ynse", "颜色", "应纳税额", "ying'na'shui'e"},
                {"medf", "马尔代夫", "马尔代夫", "ma'er'dai'fu"}}) {
            e.resetSession("vowel initials");
            e.t9 = false;
            String code = entry[0];
            List<Engine.Candidate> row = ranked(e, code);
            check(entry[1].equals(row.get(0).text), "preserve the likely spelling " + code);
            Engine.Candidate term = row.stream().limit(9).filter(c -> entry[2].equals(c.text))
                    .findFirst().orElseThrow(() -> new AssertionError("missing competing reading " + code));
            check(term.consumed == code.length() && !term.corrected && !term.completion
                    && entry[3].equals(e.pinyinOf(term)), "choose the intended syllable boundaries " + code);
            check(entry[2].equals(e.selectDeferred(code, term, false).commit), "commit the whole term " + code);
        }
        e.resetSession("technical context");
        e.t9 = false;
        String before = snapshot(ranked(e, "dds"));
        e.setContext("电磁感应现象与感应");
        Engine.Candidate alternative = ranked(e, "dds").stream().limit(9)
                .filter(c -> c.text.equals("电动势")).findFirst()
                .orElseThrow(() -> new AssertionError("missing contextual alternative"));
        check(alternative.consumed == 3 && !alternative.corrected && !alternative.completion
                && "电动势".equals(e.selectDeferred("dds", alternative, false).commit),
                "select a technical alternative with the complete code");
        e.resetSession("no technical context");
        check(before.equals(snapshot(ranked(e, "dds"))), "context scores must not leak across sessions");

        String full = "fuhekongzhihedongtaikongzhi";
        for (boolean digits : new boolean[]{false, true}) {
            e.resetSession("embedded term");
            e.t9 = digits;
            String code = digits ? Engine.toT9(full) : full;
            Engine.Candidate top = ranked(e, code).get(0);
            check(top.text.equals("复合控制和动态控制") && top.consumed == code.length(),
                    "a technical term can disambiguate a sentence " + code);
            check("fu'he'kong'zhi'he'dong'tai'kong'zhi".equals(e.pinyinOf(top)) && !top.corrected && !top.completion,
                    "preserve the complete reading " + code);
            check(top.text.equals(e.selectDeferred(code, top, false).commit), "commit the whole sentence");
        }
        for (boolean digits : new boolean[]{false, true}) {
            for (String[] pair : new String[][] {
                    {"wei'liang'liang're'fa", "微量量热法"}, {"bi'li'zai'bao'xian", "比例再保险"},
                    {"yi'zhong'wei'sheng'wu", "一种微生物"}}) {
                e.resetSession("aligned compounds");
                e.t9 = digits;
                String spelling = pair[0].replace("'", "");
                String code = digits ? Engine.toT9(spelling) : spelling;
                Engine.Candidate first = ranked(e, code).get(0);
                check(first.text.equals(pair[1]) && first.consumed == code.length()
                        && pair[0].equals(e.pinyinOf(first)), "preserve the original syllables " + spelling);
                check(pair[1].equals(e.selectDeferred(code, first, false).commit), "choose the entire compound");
            }
        }
        e.resetSession("initial collision");
        e.t9 = false;
        for (String[] pair : new String[][]{{"sjcdsj", "视觉传达设计"}, {"smcx", "什么车型"},
                {"kqzlzs", "空气质量指数"}, {"ctksk", "从头开始看"}, {"cheengzuo", "乘坐"}}) {
            Engine.Candidate first = ranked(e, pair[0]).get(0);
            check(pair[1].equals(first.text) && first.consumed == pair[0].length(),
                    "distinguish terms from frequent paths " + pair[0]);
        }
        check(e.user.recordCount() == records, "ranking does not learn a competing term");
        e.resetSession("digits");
        e.t9 = true;
    }

    private static void competingReadings(Engine e) {
        e.resetSession("digits");
        e.t9 = true;
        for (boolean deferred : new boolean[] {false, true}) {
            e.resetSession("short replies");
            List<Engine.Candidate> row = deferred ? ranked(e, "575") : e.query("575");
            check(row.get(0).text.equals("累死了") && row.get(1).text.equals("看起来"),
                    "prefer the independently supported reply and keep the earlier leader");
            check(row.get(0).consumed == 3 && row.get(1).consumed == 3, "both replies span all digits");
            e.resetSession("short terms");
            row = deferred ? ranked(e, "7747") : e.query("7747");
            check(row.get(0).text.equals("上市公司"), "keep established short terms");
        }
        e.resetSession("digits");
        for (String[] item : new String[][] {
                {"926", "要", "支持你", "要求", "咬"}, {"936", "问", "我等你", "问题", "蚊"}}) {
            List<Engine.Candidate> row = ranked(e, item[0]);
            check(row.get(0).text.equals(item[1]) && !row.get(0).completion, "literal reading wins");
            Engine.Candidate found = null;
            int completions = 0;
            boolean literal = false;
            for (int i = 0; i < Math.min(row.size(), 27); i++) {
                if (i < 18 && item[4].equals(row.get(i).text)) literal = true;
                Engine.Candidate c = row.get(i);
                if (i < 9 && item[2].equals(c.text)) found = c;
                if (c.completion && item[3].equals(c.text)) completions++;
            }
            check(found != null && found.consumed == 3 && !found.completion && completions == 1 && literal,
                    "share pages between initial replies, full readings and completions");
            check(item[2].equals(e.selectDeferred(item[0], found, false).commit), "select alternate reply");
            e.resetSession("digits");
        }
        for (String[] item : new String[][] {{"6252", "麻辣", "目标检测"}, {"2298", "八月", "背包问题"}}) {
            String code = item[0];
            cut(e, code, item[1], code.length(), 9);
            Engine.Candidate term = cut(e, code, item[2], code.length(), 18);
            check(!term.completion && initials(e.pinyinOf(term)).equals(code), "exact initials for " + item[2]);
            check(e.selectDeferred(code, term, false).commit.equals(item[2]), "choose page two term");
            e.resetSession("digits");
        }
        // A reply may displace an unsupported assembly, not the
        // existing short question or the same-length specialist term.
        cut(e, "2446", "吃吗", 4, 9);
        cut(e, "32743", "分布式光伏", 5, 9);
        cut(e, "66536", "那你觉得呢", 5, 9);
        for (String[] item : new String[][] {{"92273", "我吃不胖的"}, {"66963", "你们住哪儿"}}) {
            String code = item[0];
            Engine.Candidate reply = cut(e, code, item[1], code.length(), 18);
            check(!reply.completion && initials(e.pinyinOf(reply)).equals(code), "whole short reply");
            check(e.selectDeferred(code, reply, false).commit.equals(item[1]), "commit whole short reply");
            e.resetSession("digits");
        }
        cut(e, "3338", "德福", 4, 9);
        for (String[] item : new String[][] {{"252", "触控板"}, {"2422", "采购成本"}}) {
            String code = item[0];
            List<Engine.Candidate> row = ranked(e, code);
            Engine.Candidate term = row.stream().limit(180).skip(18)
                    .filter(c -> c.text.equals(item[1]) && c.consumed == code.length() && !c.completion)
                    .findFirst().orElseThrow(() -> new AssertionError("late term " + item[1]));
            check(initials(e.pinyinOf(term)).equals(code), "late term uses every initial");
            check(e.selectDeferred(code, term, false).commit.equals(item[1]), "select late term");
            e.resetSession("digits");
        }
        for (String[] pair : new String[][] {{"2264", "八米"}, {"2294", "坝子"}}) {
            check(ranked(e, pair[0]).stream().limit(36).anyMatch(c ->
                    c.text.equals(pair[1]) && c.consumed == pair[0].length()), "preserve full pair " + pair[1]);
        }
        for (String[] pair : new String[][] {{"3664", "冬"}, {"6946", "你要干嘛"},
                {"4242", "好啊好啊"}, {"962", "在哪啊"},
                {"9454", "喜欢就好"}, {"224", "丑八怪"}, {"646", "你好美"},
                {"3993", "发我一份"}, {"7399", "收到谢谢"}, {"342", "都好吃"}, {"683", "虐"},
                {"66536", "那你觉得呢"}, {"5676", "可能是哦"}}) {
            String code = pair[0];
            Engine.Candidate match = ranked(e, code).stream().limit(9)
                    .filter(c -> c.text.equals(pair[1]) && c.consumed == code.length() && !c.completion)
                    .findFirst().orElseThrow(() -> new AssertionError("short reading " + pair[1]));
            check(pair[1].equals(e.selectDeferred(code, match, false).commit), "commit short reading");
            e.resetSession("digits");
        }
        // Alternating initials and syllables can also admit an unrelated
        // full parse. A lone final initial may complete a known word.
        for (String[] item : new String[][] {{"546642744464", "口红不适合你"}, {"944742643", "智商低"},
                {"9443263", "知道点"}, {"943744946733", "这是银色的"}, {"6293287", "那也不睡"}}) {
            String code = item[0];
            List<Engine.Candidate> row = ranked(e, code);
            Engine.Candidate match = row.stream().limit(9)
                    .filter(c -> c.text.equals(item[1]) && c.consumed == code.length() && !c.completion)
                    .findFirst().orElseThrow(() -> new AssertionError("mixed digits " + code));
            check(row.stream().filter(c -> c.text.equals(item[1])).count() == 1, "unique mixed reading");
            check(item[1].equals(e.selectDeferred(code, match, false).commit), "commit mixed reading");
            e.resetSession("digits");
        }
        check(ranked(e, "744").stream().limit(18).anyMatch(c -> c.text.equals("诗") && c.consumed == 3),
                "preserve a crowded full spelling on page two");
        e.resetSession("digits");
        // Full homophones may replace a weak assembly, not a whole
        // sentence or another unlisted but valid combination.
        for (String[] pair : new String[][] {{"93453", "微克"}, {"32674", "氮气"},
                {"48694", "过膝"}, {"54333", "两个地方的"}}) {
            Engine.Candidate alt = cut(e, pair[0], pair[1], pair[0].length(), 9);
            check(pair[1].equals(e.selectDeferred(pair[0], alt, false).commit), "numeric " + pair[0]);
            e.resetSession("digits");
        }
        // The same digits are also valid for many everyday phrases.
        // Repetition of a stem can resolve a technical abbreviation.
        e.setContext("蒸馏法是利用海水进行盐分分离的一种");
        Engine.Candidate term = page(e, "4734", "海水淡化");
        check("海水淡化".equals(e.selectDeferred("4734", term, false).commit), "contextual abbreviation");
        for (String[] item : new String[][] {
                {"温病的辨证方法包括卫气营血辨证和", "7529", "三焦辨证"},
                {"核桃加工工艺采用冷压榨法提取", "489", "核桃油"},
                {"地球磁层的变化和行星际空间的", "893", "太阳风"}}) {
            e.resetSession("field context");
            String plain = snapshot(ranked(e, item[1]));
            e.setContext(item[0]);
            Engine.Candidate selected = page(e, item[1], item[2]);
            Engine.SelectResult result = e.selectDeferred(item[1], selected, false);
            check(item[2].equals(result.commit) && result.remaining.isEmpty(), "select contextual term");
            e.resetSession("reset field context");
            check(plain.equals(snapshot(ranked(e, item[1]))), "context did not leak into a new session");
        }
        e.resetSession("digits");
        e.t9 = false;
        for (String[] pair : new String[][] {{"jghx", "价格还行", "结构化学"}, {"dcdya", "多才多艺啊", "电池电压"}}) {
            for (boolean deferred : new boolean[] {false, true}) {
                e.resetSession("reply and term");
                List<Engine.Candidate> choices = deferred ? ranked(e, pair[0]) : e.query(pair[0]);
                check(choices.get(0).text.equals(pair[1]) && choices.get(1).text.equals(pair[2]),
                        "abbreviated reply next to the term " + pair[0]);
                Engine.Candidate c = choices.get(deferred ? 1 : 0);
                check(c.consumed == pair[0].length() && c.text.equals(e.selectDeferred(pair[0], c, false).commit),
                        "both readings are selectable");
            }
        }
        for (String[] pair : new String[][] {{"nmy", "那没有"}, {"nmy", "脑膜炎"}, {"ddl", "多大了"}, {"ddl", "达到了"}}) {
            e.resetSession("short alternatives");
            cut(e, pair[0], pair[1], 3, 9);
        }
        // Two weak homophones straddle the six-reading shortlist. Preserve
        // the leading word and its prefix cut while keeping both reachable.
        e.resetSession("crowded spelling");
        check(ranked(e, "zhengxing").get(0).text.equals("整形"), "common homophone remains first");
        cut(e, "zhengxing", "正", 5, 18);
        cut(e, "zhengxing", "整性", 9, 18);
        Engine.Candidate crowdedTerm = cut(e, "zhengxing", "证型", 9, 9);
        check(e.selectDeferred("zhengxing", crowdedTerm, false).commit.equals("证型"), "select short term");
        e.resetSession("unrelated assembly");
        cut(e, "xianghua", "想画", 8, 9);
        e.resetSession("mixed terms");
        for (String[] mixed : new String[][] {{"wangldk", "网络带宽"}, {"jixgmzhz", "急性冠脉综合征"},
                {"tongjzq", "统计周期"}, {"yonghgs", "用户故事"}}) {
            Engine.Candidate choice = ranked(e, mixed[0]).get(0);
            check(choice.text.equals(mixed[1]) && choice.consumed == mixed[0].length(),
                    "whole term after one syllable " + mixed[0]);
            check(mixed[1].equals(e.selectDeferred(mixed[0], choice, false).commit), "mixed term");
            e.resetSession("digits");
        }
        for (String[] pair : new String[][] {{"huanccl", "缓存策略"}, {"lengqd", "冷启动"},
                {"tansejz", "碳酸二甲酯"}, {"xhexing", "车型"}, {"tllal", "谈了恋爱了"},
                {"chejhl", "车机互联"}, {"banjgl", "班级管理"}}) {
            e.resetSession("mixed correction");
            Engine.Candidate choice = ranked(e, pair[0]).get(0);
            check(pair[1].equals(choice.text) && choice.consumed == pair[0].length(), "mixed or repaired " + pair[0]);
            check(pair[1].equals(e.selectDeferred(pair[0], choice, false).commit), "commit mixed or repaired");
        }
        for (String[] pair : new String[][] {{"shenyx", "肾阳虚"}, {"tiaoys", "调饮师"},
                {"tiaoys", "调音师"}, {"lanyej", "蓝牙耳机"}, {"yhgs", "用户故事"},
                {"psk", "排水口"}, {"byzd", "兵役制度"}, {"dtzt", "动态字体"},
                {"rzjs", "日志检索"}, {"zsbz", "早睡不着"}}) {
            e.resetSession("competing terms");
            List<Engine.Candidate> row = ranked(e, pair[0]);
            Engine.Candidate alt = row.stream().limit(9)
                    .filter(c -> c.text.equals(pair[1]) && c.consumed == pair[0].length() && !c.completion)
                    .findFirst().orElseThrow(() -> new AssertionError("missing field term " + pair[0]));
            check(row.stream().filter(c -> c.text.equals(alt.text)).count() == 1, "unique field term");
            check(pair[1].equals(e.selectDeferred(pair[0], alt, false).commit), "select field term");
        }
        e.resetSession("digits");
        e.setContext("这件事你知道吗");
        cut(e, "wbz", "我不造", 3, 9);
        e.setContext("的钱");
        cut(e, "wyy", "网易云", 3, 5);
        e.resetSession("mixed terms");
        // Multiple exact terms can compete on a mixed reading.
        for (String[] pair : new String[][] {{"jtail", "畸胎瘤"}, {"jldanw", "监理单位"}}) {
            Engine.Candidate alt = ranked(e, pair[0]).stream().limit(5)
                    .filter(c -> c.text.equals(pair[1]) && c.consumed == pair[0].length())
                    .findFirst().orElseThrow(() -> new AssertionError("missing mixed term " + pair[0]));
            check(pair[1].equals(e.selectDeferred(pair[0], alt, false).commit), "alternate mixed term");
            e.resetSession("digits");
        }
        String tail = "suzaoguomzxinxx";
        for (String[] pick : new String[][] {{"塑造", "guomzxinxx"}, {"国", "mzxinxx"},
                {"门", "zxinxx"}, {"崭新", "xx"}}) {
            Engine.Candidate part = ranked(e, tail).stream().limit(200).filter(c -> c.text.equals(pick[0]))
                    .findFirst().orElseThrow(() -> new AssertionError("missing mixed opening " + pick[0]));
            tail = e.selectDeferred(tail, part, false).remaining;
            check(tail.equals(pick[1]), "wrong boundary after " + pick[0]);
        }
        e.resetSession("digits");
        // A repair may be the only usable prefix after a manual
        // selection. Moving duplicate readings must not drop the repair.
        for (String[] scenario : new String[][] {
                {"jinguannslimeiyouhaixiaodeweixie", "尽管", "jinguan", "那里", "nsli", "meiyouhaixiaodeweixie"},
                {"shaowzhuyzaipnaigyibtudshao", "稍", "shao", "微", "w", "注", "zhu", "意", "y",
                        "再", "zai", "拍", "p", "奶", "nai", "嗝", "g", "yibtudshao"}}) {
            String rest = scenario[0];
            for (int i = 1; i < scenario.length - 1; i += 2) {
                String text = scenario[i], keys = scenario[i + 1];
                check(rest.startsWith(keys), "wrong previous cut for " + text);
                Engine.Candidate pick = ranked(e, rest).stream().limit(200)
                        .filter(c -> c.text.equals(text) && c.consumed == keys.length()).findFirst()
                        .orElseThrow(() -> new AssertionError("missing cut after selection " + text));
                rest = e.selectDeferred(rest, pick, false).remaining;
            }
            check(rest.equals(scenario[scenario.length - 1]), "lost suffix after selecting a repair");
            e.resetSession("digits");
        }
        String repaired = "zhengquedaoxiaishudianhouyiwei";
        check(ranked(e, repaired).stream().limit(9).anyMatch(c -> c.text.equals("正确到小数点后一位")
                        && c.consumed == repaired.length()), "preserve whole repair over an unverified assembly");
        e.resetSession("digits");
        String keys = "zuotwansjingyjiegwoybens";
        for (String text : new String[]{"昨天", "晚上", "璟", "瑜"}) {
            Engine.Candidate part = ranked(e, keys).stream().limit(200).filter(c -> c.text.equals(text))
                    .findFirst().orElseThrow(() -> new AssertionError("unreachable mixed cut " + text));
            keys = e.selectDeferred(keys, part, false).remaining;
        }
        check(keys.equals("jiegwoybens") && e.pendingText().equals("昨天晚上璟瑜"),
                "no stolen initial after picking a character");
        e.resetSession("digits");
        e.t9 = true;
    }

    // A character may have both a one-key pronunciation and a longer
    // one. Picking the first must leave every key of the next syllable.
    private static void correctedOpenings(Engine e) {
        e.resetSession("openings");
        e.t9 = true;
        String code = "64364946934426583";
        Engine.Candidate one = ranked(e, code).stream().limit(200)
                .filter(c -> c.text.equals("嗯") && c.consumed == 1)
                .findFirst().orElseThrow(() -> new AssertionError("lost one-key syllable"));
        check(e.selectDeferred(code, one, false).remaining.equals(code.substring(1)),
                "ate part of heng after n");
        e.resetSession("openings");
        e.t9 = false;
        // Ask for the same spelling as a suffix first to exercise cache
        // reuse. Reserved optional readings must not turn off corrections.
        ranked(e, "zaidengledendecanting");
        for (String[] item : new String[][] {
                {"dendecanting", "等", "decanting"}, {"cangilpai", "舱", "ilpai"},
                {"lingukzhanqiju", "玲", "ukzhanqiju"}}) {
            int end = item[0].length() - item[2].length();
            Engine.Candidate pick = ranked(e, item[0]).stream().limit(200)
                    .filter(c -> c.text.equals(item[1]) && c.consumed == end)
                    .findFirst().orElseThrow(() -> new AssertionError("unavailable cut " + item[0]));
            check(e.selectDeferred(item[0], pick, false).remaining.equals(item[2]),
                    "preserve typo suffix for next step");
            e.resetSession("openings");
        }
        check(ranked(e, "hngbanhaomafageiwo").stream().limit(9)
                .anyMatch(c -> c.text.equals("航班号码发给我") && c.corrected), "medial repair after h");
        check(ranked(e, "qutansuosijie").stream().limit(9)
                .anyMatch(c -> c.text.equals("去探索世界")), "retroflex repair on final word");
        check(ranked(e, "chengjiaojinesanyiyuna").stream().limit(9)
                .anyMatch(c -> c.text.equals("成交金额三亿元")), "homophone of final repair");
        check(ranked(e, "dendaon").stream().noneMatch(c -> c.text.equals("等") && c.consumed == 3),
                "mixed initials are not an invitation to change den");
        e.correction = false;
        try {
            check(ranked(e, "dendecanting").stream().noneMatch(c -> c.corrected),
                    "reserved syllable ignores correction switch");
            check(ranked(e, "cangilpai").stream().noneMatch(c -> c.text.equals("舱") && c.consumed == 4),
                    "unusable vowel suffix with correction off");
        } finally {
            e.correction = true;
        }
        e.resetSession("openings");
        e.t9 = true;
    }

    private static void crowdedDigits(Engine e) {
        e.resetSession("digits");
        e.t9 = true;
        int records = e.user.recordCount();
        // The first few digits form a syllable but the entire code does
        // not. A common single initial must remain in easy reach.
        String code = "93345";
        List<Engine.Candidate> candidates = ranked(e, code);
        Engine.Candidate prefix = null;
        for (int i = 0; i < Math.min(18, candidates.size()); i++) {
            Engine.Candidate c = candidates.get(i);
            if (c.text.equals("在") && c.consumed == 1) prefix = c;
        }
        check(prefix != null, "a full opening buried the first initial");
        Engine.SelectResult next = e.selectDeferred(code, prefix, false);
        check("3345".equals(next.remaining) && !e.current(prefix), "one digit only");
        Engine.Candidate suffix = page(e, next.remaining, "发达国家");
        check("在发达国家".equals(e.selectDeferred(next.remaining, suffix, false).commit), "initial then term");

        // Highly ambiguous three-key codes should leave room for terms
        // beyond the main shortlist without turning them into defaults.
        e.resetSession("digits");
        candidates = ranked(e, "998");
        Engine.Candidate name = null;
        for (int i = 1; i < Math.min(54, candidates.size()); i++) {
            Engine.Candidate c = candidates.get(i);
            if (c.text.equals("武则天") && c.consumed == 3) name = c;
        }
        check(name != null && initials(e.pinyinOf(name)).equals("998"), "late three-key name");
        check("武则天".equals(e.selectDeferred("998", name, false).commit), "choose a later name");
        e.resetSession("digits");
        candidates = ranked(e, "5377");
        check(candidates.stream().limit(9).anyMatch(c -> c.consumed == 1)
                        && candidates.stream().limit(9).anyMatch(c -> c.consumed == 2),
                "keep both prefix cuts beside a supported reply");
        check(candidates.stream().limit(18).anyMatch(c -> c.text.equals("肯定认识") && c.consumed == 4),
                "a displaced reply must remain selectable");
        Engine.Candidate game = page(e, "5377", "绝地求生");
        check("绝地求生".equals(e.selectDeferred("5377", game, false).commit), "supported reply selection");
        for (String[] pair : new String[][]{{"752", "数据表"}, {"5739", "机器翻译"}}) {
            e.resetSession("digits");
            Engine.Candidate late = cut(e, pair[0], pair[1], pair[0].length(), 180);
            check(initials(e.pinyinOf(late)).equals(pair[0]), "late term matches every initial");
            check(pair[1].equals(e.selectDeferred(pair[0], late, false).commit), "select a later term");
        }
        check(records == e.user.recordCount(), "reviewing crowded digit rows must not learn");
        e.resetSession("digits");
    }

    private static void chosenTerms(Engine e) {
        e.t9 = true;
        for (String[] pair : new String[][]{{"975", "知识库"}, {"5739", "机器翻译"},
                {"39969", "大语言模型"}, {"5377", "绝地求生"}}) {
            String code = pair[0], word = pair[1];
            e.resetSession("choice");
            String before = ranked(e, code).get(0).text;
            check(!word.equals(before), "fixture should start with an unrelated head");
            Engine.Candidate term = cut(e, code, word, code.length(), 200);
            Engine.SelectResult pick = e.select(code, term, true, true);
            check(word.equals(pick.commit) && e.user.knows(word), "record one attested term " + word);
            e.resetSession("choice");
            check(ranked(e, code).get(0).text.equals(word), "explicitly chosen term " + word);
            check(e.query(code).get(0).text.equals(word), "blocking and deferred selection agree");
            e.reviewFirst = true;
            try {
                check(ranked(e, code).get(0).text.equals(before), "review-first hides direct preferences");
            } finally {
                e.reviewFirst = false;
            }
            e.revise(pick.learned, "");
            e.resetSession("choice");
            check(!e.user.knows(word) && ranked(e, code).get(0).text.equals(before),
                    "withdrawn term must not influence the next query");
        }
        e.resetSession("");
    }

    private static void learnedShortDigits(Engine e) {
        // Two individually frequent words are insufficient. Require both
        // the sentence boundary and the transition used by this reading.
        UserModel model = new UserModel();
        long now = System.currentTimeMillis() / 1000;
        List<String> parts = Arrays.asList("跟我说", "话");
        int[] ids = {0, 1};
        model.learnWord(null, parts.get(0), "", now);
        model.learnWord(parts.get(0), parts.get(1), "", now);
        check(!model.learnedOpening(ids, parts, now), "no matching sentence boundary");
        model.learnWord(PredictionModel.START, parts.get(0), "", now);
        check(model.learnedOpening(ids, parts, now), "complete learned opening");
        check(!model.learnedOpening(ids, parts, now + (long) (2 * model.halfLife)), "old path decays");
        model.link(parts.get(0), parts.get(1), now, false);
        check(!model.learnedOpening(ids, parts, now), "unrelated counts cannot form a path");

        e.t9 = true;
        for (String[] pair : new String[][]{{"3843", "对的", "动态回复"}, {"7542", "时间好长", "软件工程"},
                {"5552", "来看看吧", "经济基础"}, {"4974", "跟我说话", "互相伤害"},
                {"3745", "到时候看", "大圣归来"}}) {
            String code = pair[0], text = pair[1];
            e.resetSession("short-learning");
            List<Engine.Candidate> before = ranked(e, code);
            String cold = visible(before);
            Engine.Candidate alt = find(before, text);
            check(alt != before.get(0) && alt.consumed == code.length(), "short alternative " + text);
            Engine.SelectResult pick = e.select(code, alt, true, true);
            check(text.equals(pick.commit) && pick.learned != null, "accepted short path " + text);
            boolean multi = e.wordsOf(alt).size() > 1;
            if (multi) check(!e.user.knows(text), "no new whole phrase " + text);
            e.resetSession("short-learning");
            List<Engine.Candidate> after = ranked(e, code);
            int position = text.equals("对的") ? 0 : 1;
            Engine.Candidate kept = after.get(position);
            check(kept.text.equals(text) && kept.consumed == code.length() && e.current(kept),
                    "recover a complete, selectable path " + text);
            check(after.stream().filter(c -> c.text.equals(text)).count() == 1, "unique reading " + text);
            check(after.stream().limit(9).anyMatch(c -> c.text.equals(pair[2])
                    && c.consumed == code.length()), "keep competing initials " + pair[2]);
            check(e.query(code).get(position).text.equals(text), "same direct and deferred rank " + text);
            check(text.equals(e.selectDeferred(code, kept, false).commit), "reselect learned path " + text);
            e.resetSession("short-learning");
            e.reviewFirst = true;
            try {
                check(cold.equals(visible(ranked(e, code))), "review hides live counts " + text);
            } finally {
                e.reviewFirst = false;
            }
            e.revise(pick.learned, "");
            e.resetSession("short-learning");
            check(cold.equals(visible(ranked(e, code))), "undo restores the original page " + text);
        }
        e.resetSession("");
    }

    private static void unrelatedHistory(Engine e) {
        e.t9 = true;
        e.resetSession("chat");
        String call = Engine.toT9("daojiayihougeiwodagedianhua");
        String intended = "到家以后给我打个电话", other = "到家以后给我发个电话";
        check(ranked(e, call).get(0).text.equals(intended), "cold compound");
        String send = Engine.toT9("fawoyifen");
        Engine.SelectResult earlier = e.select(send, find(ranked(e, send), "发我一份"), true, false);
        check("发我一份".equals(earlier.commit), "record a different use of 发");
        e.resetSession("chat");
        List<Engine.Candidate> row = ranked(e, call);
        check(row.get(0).text.equals(intended), "an unrelated 发 must not replace 打");
        Engine.SelectResult chosen = e.select(call, find(row, other), true, true);
        check(other.equals(chosen.commit), "exact choice remains selectable");
        e.resetSession("chat");
        check(ranked(e, call).get(0).text.equals(other), "explicit whole choice must win");
        e.revise(chosen.learned, "");
        e.revise(earlier.learned, "");
        e.resetSession("chat");
        check(ranked(e, call).get(0).text.equals(intended), "withdrawn choices have no effect");
    }

    private static void select(Engine e) throws Exception {
        e.resetSession("chat");
        List<Engine.Candidate> shortCode = ranked(e, "9625");
        check(shortCode.get(0).text.equals("怎么处理") && shortCode.get(1).text.equals("我明白了"),
                "keep both established readings on ambiguous digits");

        // Late alternatives share long prefixes with earlier readings.
        // Every visible match must still commit the full sequence.
        for (String[] item : new String[][] {
                {"3237", "多吃点肉"},
                {"45685373", "感觉你挺接地气的"},
                {"6353776", "你的看法是什么"},
                {"9929669", "我也不想那么远"},
                {"996277237", "因为你不是随便的人"},
                {"44495299947432", "哈哈哈原来不止我一个人孤单啊"},
        }) {
            String keys = item[0], target = item[1];
            e.resetSession("chat");
            List<Engine.Candidate> candidates = ranked(e, keys);
            Engine.Candidate reply = candidates.stream().limit(9).filter(c -> target.equals(c.text))
                    .findFirst().orElseThrow(() -> new AssertionError("long abbreviation " + keys));
            check(reply.consumed == keys.length() && !reply.completion && !reply.corrected,
                    "consume all initials " + keys);
            Engine.SelectResult result = e.selectDeferred(keys, reply, false);
            check(target.equals(result.commit) && result.remaining.isEmpty(), "commit " + keys);
        }
        String code=Engine.toT9("nsmshhl"), word="你什么时候回来";
        e.resetSession("chat");
        List<Engine.Candidate> list=ranked(e,code);
        check(list.size()<=e.maxCandidates+Engine.MAX_EXACT_TAIL,"list cap");
        Engine.Candidate c=find(list,word);
        find(e.query(code),word);
        check(c.omitted==code.length() && code.equals(initials(e.pinyinOf(c))),"one digit per character");
        check(!c.prediction && !c.completion && !c.isSymbol() && e.current(c),"ordinary aligned choice");
        check(e.selectDeferred("2222222",c,false).commit==null,"stale digit sequence");
        e.t9=false;
        check(!e.current(c) && e.selectDeferred(code,c,false).commit==null,"stale layout");
        e.t9=true;
        e.setContext("昨天");
        check(!e.current(c) && e.selectDeferred(code,c,false).commit==null,"stale context");
        e.resetSession("chat");
        Set<String> old=WordPack.suppressedWords;
        try {
            WordPack.suppressedWords=Collections.singleton(word);
            for (Engine.Candidate other:ranked(e,code))
                check(!word.equals(other.text),"withdrawn phrase appeared");
        } finally { WordPack.suppressedWords=old; }
        c=find(ranked(e,code),word);
        int rows=e.user.recordCount();
        Engine.SelectResult selected=e.selectDeferred(code,c,true);
        check(word.equals(selected.commit) && selected.remaining.isEmpty(),"entire selection");
        check(e.user.recordCount()==rows,"no learning before acknowledgement");
        e.acknowledge(selected);
        check(e.user.recordCount()==rows+1 && code.equals(initials(e.user.records().get(0).reading)),
                "learn actual syllables");
    }

    private static void reject(Engine e,byte[] bytes,boolean order) throws Exception {
        try {
            if (order) e.loadNineOrder(new ByteArrayInputStream(bytes));
            else e.loadNineInitials(new ByteArrayInputStream(bytes));
            throw new AssertionError("accepted bad nine-key asset");
        } catch (IOException expected) { checks++; }
    }

    private static void resources(Engine e,Path folder) throws Exception {
        reject(e,Files.readAllBytes(folder.resolve("aligned-zh.bin")),false);
        for (boolean order:new boolean[]{true,false}) {
            byte[] data=Files.readAllBytes(folder.resolve(order ? "nine-order.bin" : "nine-initials.bin"));
            reject(e,Arrays.copyOf(data,data.length-1),order);
            reject(e,Arrays.copyOf(data,data.length+1),order);
            data[0]=0;
            reject(e,data,order);
        }
        int n=0;
        for (int len=3;len<=6;len++) for (int v=0;v<(1<<(len*3));v++) {
            char[] code=new char[len];
            for (int i=0;i<len;i++) code[len-i-1]=(char)('2'+((v>>(3*i))&7));
            if (NineOrder.index(new String(code))!=n++) throw new AssertionError("order index");
        }
        check(n==NineOrder.SIZE,"all short codes");
        byte[] data=Files.readAllBytes(folder.resolve("nine-order.bin"));
        NineOrder trained=new NineOrder(new ByteArrayInputStream(data));
        NineOrder streamed=new NineOrder(new FilterInputStream(new ByteArrayInputStream(data)) {
            public int available() { return 0; }
            public boolean markSupported() { return false; }
            public int read(byte[] b,int off,int n) throws IOException {
                return super.read(b,off,Math.min(n,397));
            }
        });
        check(trained.hasUsage() && trained.support("早上好")>5 && trained.support("等你回来")>4,
                "cold usage fingerprints");
        check(trained.support("好")==0 && trained.support("甲甲甲")==0,"missing usage");
        int base=4+4*NineOrder.SIZE+NineOrder.ODDS_SIZE;
        int end=base+4+8*java.nio.ByteBuffer.wrap(data).getInt(base);
        byte[] usageOnly=Arrays.copyOf(data,end);
        NineOrder early=new NineOrder(new ByteArrayInputStream(usageOnly));
        check(early.support("早上好")==trained.support("早上好"),"usage-only P9R3");
        byte[] indexed=Arrays.copyOf(usageOnly,end+16);
        java.nio.ByteBuffer.wrap(indexed,end,16).putInt(1).putInt(1<<9).putLong(2L<<48);
        NineOrder withIndex=new NineOrder(new ByteArrayInputStream(indexed));
        check(withIndex.support("等你回来")==trained.support("等你回来"),"indexed P9R3");
        try (InputStream input=Files.newInputStream(folder.resolve("daily-zh.bin"));
                DailyWords daily=new DailyWords(input,true)) {
            check(trained.openings("9295",daily).contains("晚餐愉快"),"matching word vocabulary");
            check(streamed.openings("9295",daily).equals(trained.openings("9295",daily)),
                    "fragmented P9R3 without available or mark");
            byte[] stale=data.clone();
            stale[end+4]^=1;
            NineOrder different=new NineOrder(new ByteArrayInputStream(stale));
            check(different.openings("9295",daily).isEmpty(),"ignore stale word IDs");
            check(different.support("早上好")==trained.support("早上好"),"independent frequency counts");
        }
        reject(e,Arrays.copyOf(data,end+4),true);
        reject(e,Arrays.copyOf(data,end+8),true);
        byte[] badId=data.clone();
        java.nio.ByteBuffer.wrap(badId).putShort(end+16,(short)16384);
        reject(e,badId,true);
        reject(e,Arrays.copyOf(usageOnly,end-1),true);
        for (int length=1;length<16;length++) reject(e,Arrays.copyOf(indexed,end+length),true);
        byte[] legacy=Arrays.copyOf(data,base);
        java.nio.ByteBuffer.wrap(legacy).putInt(NineOrder.MAGIC);
        NineOrder old=new NineOrder(new ByteArrayInputStream(legacy));
        check(!old.hasUsage() && old.support("早上好")==0
                && trained.initialsOdds("6767445")==old.initialsOdds("6767445"),"P9R2 fallback");
        byte[] invalid=Arrays.copyOf(data,base+4);
        java.nio.ByteBuffer.wrap(invalid).putInt(base,0);
        reject(e,invalid,true);
        java.nio.ByteBuffer.wrap(invalid).putInt(base,Integer.MAX_VALUE);
        reject(e,invalid,true);
        invalid=data.clone();
        System.arraycopy(data,base+4,invalid,base+12,8);
        reject(e,invalid,true);
        invalid=data.clone();
        invalid[base+11]=0;
        reject(e,invalid,true);
        check(trained.initialsOdds(Engine.toT9("nsmshhl"))>1,"initials signal");
        check(trained.initialsOdds(Engine.toT9("jtwanshangyqchifanma"))<-4,"mixed signal");
        check(trained.initialsOdds(Engine.toT9("woxiangch"))<-1,"unfinished signal");
        String[] words={"甲","乙","丙","丁"};
        List<Engine.Candidate> pool=new ArrayList<>();
        for (String word:words) pool.add(new Engine.Candidate(word,word,1,0,new int[0],0,false));
        java.nio.ByteBuffer.wrap(data).putInt(4+4*NineOrder.index("235"),NineOrder.tag(words)|0x0123);
        NineOrder test=new NineOrder(new ByteArrayInputStream(data));
        test.apply("235",new String[]{"甲","乙","丙","戊"},pool);
        check(pool.get(0).text.equals("甲"),"beam change ignores order");
        test.apply("235",words,pool);
        check(pool.get(0).text.equals("丁") && pool.get(3).text.equals("甲"),"offline order");
    }

    private static void partialBuckets() throws Exception {
        // Populate two- and three-syllable buckets with the same initials.
        StringBuilder data = new StringBuilder();
        String[] left = {"中 zhong", "真 zhen", "照 zhao", "制 zhi"};
        String[] right = {"国 guo", "歌 ge", "馆 guan", "工 gong"};
        for (String a : left) for (String b : right) {
            String word = a.substring(0, 1) + b.charAt(0);
            String py = a.substring(2) + " " + b.substring(2);
            data.append(word).append('\t').append(py).append("\t100\n");
            data.append(word).append("人\t").append(py).append(" ren\t100\n");
        }
        data.append("竹\tzhu\t1\n");
        Engine engine = new Engine();
        engine.load(new ByteArrayInputStream(data.toString().getBytes("UTF-8")),
                new ByteArrayInputStream(new byte[0]));
        engine.reviewFirst = false;
        for (boolean nine : new boolean[]{false, true}) {
            engine.t9 = nine;
            String partial = nine ? "9484" : "zhig";
            for (String code : new String[]{"zg", "zge", "zgr", "zger"}) {
                String keys = nine ? Engine.toT9(code) : code;
                String first = snapshot(engine.query(keys, false));
                engine.query(partial, false);
                check(first.equals(snapshot(engine.query(keys, false))), "reading order changed " + keys);
            }
            String keys = nine ? "9484" : "zhug";
            String added = "竹阁";
            check(engine.query(keys, false).stream().noneMatch(c -> added.equals(c.text)), "unexpected term");
            engine.user.putPhrase(added, "zhu ge");
            engine.restorePhrases();
            check(engine.query(keys, false).stream().anyMatch(c -> added.equals(c.text)), "added reading missing " + keys);
            // zhu had no multi-syllable word until this addition. Its new
            // prefix must work with a typed, separated or locked reading.
            String[] inputs = nine ? new String[]{"94843", "948'43", "zhu'43"}
                    : new String[]{"zhuge", "zhu'ge"};
            for (String input : inputs) {
                check(engine.query(input, false).stream().anyMatch(c ->
                        added.equals(c.text) && c.consumed == input.length()), "new prefix " + input);
            }
            engine.privacy = true;
            check(engine.query(keys, false).stream().noneMatch(c -> added.equals(c.text)), "hidden reading " + keys);
            engine.privacy = false;
            engine.user.removePhrase(added);
            check(engine.query(keys, false).stream().noneMatch(c -> added.equals(c.text)), "forgotten reading " + keys);
        }
    }

    private static void clauseAsset(boolean packed,byte[] labels,boolean accepted) throws IOException {
        ByteArrayOutputStream bytes=new ByteArrayOutputStream();
        DataOutputStream out=new DataOutputStream(bytes);
        out.writeInt(123); // word vocabulary
        out.writeInt(512); // three identical initials
        out.write(new byte[]{60,0,0});
        out.write(labels);
        byte[] body=bytes.toByteArray();
        java.util.zip.CRC32 crc=new java.util.zip.CRC32();
        crc.update(body);
        bytes.reset();
        out.writeInt(packed?0x50394332:0x50394331);
        out.writeInt(1);
        out.writeInt((int)crc.getValue());
        if (packed) out.writeInt(body.length);
        out.write(body);
        try {
            new NineOrder.Clauses(new ByteArrayInputStream(bytes.toByteArray()));
            check(accepted,"bad clause asset accepted");
        } catch (IOException ex) {
            check(!accepted,"valid clause asset rejected");
        }
    }

    private static void clauseFormat() throws IOException {
        clauseAsset(false,new byte[]{0,2,0,0,0,0,0,0,0,0,0,0},true);
        clauseAsset(true,new byte[]{-128,2},true);
        clauseAsset(true,new byte[]{0,2,0,3,0,4,0,5,0,6,-65,-1},true);
        for (byte[] bad:new byte[][]{{0,2},{-128,1},{0,2,-128,0},{-64,2},{-128,2,0,3},{0,2,0}})
            clauseAsset(true,bad,false);
    }

    public static void main(String[] args) throws Exception {
        clauseFormat();
        String reply = "好好好我知道了";
        check(Engine.displayableReply(reply, true) && !Engine.displayableReply(reply, false)
                && !ReviewHistory.eligible(reply), "display-only expressive reply");
        for (String blocked : new String[]{"好好好我知道", "好好好好我知道了", "好好好快说密码",
                "好好好是是是啊", "七七七我知道了"})
            check(!Engine.displayableReply(blocked, true), "sensitive or repeated reply");
        partialBuckets();
        Path dir=Paths.get(args[1]);
        String[] cfg={args[0],"",args[1]};
        Engine e=PredictionEval.load(cfg);
        System.setProperty("noNineInitials","true");
        Engine ref;
        try { ref=PredictionEval.load(cfg); } finally { System.clearProperty("noNineInitials"); }
        try {
            resources(e,dir);
            fullSpellings(e,Paths.get(args[0],"lexicon.tsv"));
            initialCuts(e);
            incremental(e);
            protect(e,ref);
            coldReplies(e,ref);
            secondPage(e);
            contextual(e,ref);
            emptyRows(e);
            shortAlternatives(e,ref);
            syllableChoices(e);
            expandedFields(e);
            pickedTerms(e);
            numericCuts(e);
            alternateEndings(e);
            spokenPairs(e);
            indexedPrefix(e);
            singleDigitAlternatives(e);
            fieldReadings(e);
            spelledOpenings(e);
            reopenDigits(e);
            competingReadings(e);
            correctedOpenings(e);
            crowdedDigits(e);
            for (String[] pair:new String[][]{{"jrm","家人们"},{"djlm","到家了吗"},
                    {"jtqk","具体情况"},{"sjfx","数据分析"}}) {
                String code=Engine.toT9(pair[0]);
                List<Engine.Candidate> before=ranked(ref,code), after=ranked(e,code);
                Engine.Candidate x=find(before,pair[1]), y=find(after,pair[1]);
                check(after.indexOf(y)<=before.indexOf(x),"protected position "+pair[1]);
            }
            boolean reviewFirst = e.reviewFirst;
            try {
                e.reviewFirst = false;
                chosenTerms(e);
                learnedShortDigits(e);
                unrelatedHistory(e);
            } finally {
                e.reviewFirst = reviewFirst;
            }
            select(e);
            e.resetSession("chat");
            String code=Engine.toT9("wmyqqcfb");
            Engine.Candidate c=find(ranked(e,code),"我们一起去吃饭吧");
            e.loadNineOrder(null);
            baseline(e,ref,Engine.toT9("jtwanshangyqchifanma"));
            e.setContext("你说");
            ref.setContext("你说");
            baseline(e,ref,Engine.toT9("nsmshhl"));
            e.loadNineInitials(null);
            check(!e.current(c),"unloaded model");
            check(e.selectDeferred(code,c,false).commit==null,"unloaded selection");
        } finally {
            for (Engine model:new Engine[]{e,ref}) {
                model.loadDaily(null);
                model.neural.close();
            }
        }
        System.out.println("PASS "+checks+" nine-key checks");
    }
}
