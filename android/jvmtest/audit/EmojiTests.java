package com.shurufa.ime;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;

import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

final class EmojiTests {
    private static void pool() {
        EmojiSuggestions pool = new EmojiSuggestions();
        pool.simple("比心");
        EmojiSuggestions.Ranked all = pool.rank(Collections.<String>emptyList(), 20, 2);
        check(all.all.contains("🫶") && all.all.contains("🫰") && all.all.size() >= 4, "all heart gestures");
        check(all.inline.size() == 2 && all.positions[1] - all.positions[0] >= 4, "separated inline");
        String recent = all.all.get(all.all.size() - 1);
        check(pool.rank(Collections.singletonList(recent), 20, 2).inline.get(0).equals(recent),
                "recent beyond original limit");
        check(pool.rank(Collections.<String>emptyList(), 20, 2).all.equals(all.all), "recency does not change stored scores");
        check(pool.rank(Collections.<String>emptyList(), 2, 2).inline.size() == 1, "short strip trims");
        pool = new EmojiSuggestions();
        pool.simple("咖啡");
        HashSet<String> unique = new HashSet<>();
        for (String glyph : pool.rank(Collections.<String>emptyList(), 10, 2).all)
            check(unique.add(Emoji.key(glyph)), "variation selectors deduplicated");
        check(unique.contains("☕"), "coffee");
        pool = new EmojiSuggestions();
        pool.suffix("我想喝一杯奶茶", 0);
        check(pool.rank(Collections.<String>emptyList(), 4, 2).all.contains("🧋"), "long suffix");
        pool = new EmojiSuggestions();
        pool.suffix("一只猫", 0);
        check(!pool.empty(), "classifier + single noun");
        pool = new EmojiSuggestions();
        pool.suffix("那个我", 0);
        check(pool.empty(), "no arbitrary last syllable");
        for (String text : new String[]{"猪", "一头猪", "一只猪", "小猪", "猪猪"}) {
            pool = new EmojiSuggestions();
            pool.suffix(text, 0);
            EmojiSuggestions.Ranked animals = pool.rank(Collections.<String>emptyList(), 12, 2);
            check(animals.all.get(0).equals("🐖") && animals.all.contains("🐷"), "pig and pig face " + text);
            check(animals.inline.size()==2 && animals.positions[1]-animals.positions[0]>=4, "spread out " + text);
        }
        pool = new EmojiSuggestions();
        pool.simple("猪");
        List<String> lastUsed = Arrays.asList("🐷", "🐖");
        check(pool.rank(lastUsed, 12, 2).inline.get(0).equals("🐷"), "recent choice beats keyword default");
        check(pool.rank(Collections.<String>emptyList(), 12, 2).inline.get(0).equals("🐖"), "no stale bonus");
        check(pool.rank(lastUsed, 3, 2).inline.size() == 1, "short strip never crowds");
        pool = new EmojiSuggestions();
        pool.suffix("程序猿要写代码",0);
        check(!pool.rank(Collections.<String>emptyList(),20,2).all.contains("🐴"), "no arbitrary homophone suffix");
        check(Emoji.keywords("zhenzhunaicha").contains("珍珠奶茶")
                && Emoji.keywords(Engine.toT9("zhenzhunaicha")).contains("珍珠奶茶"), "exact keyword in both layouts");
        check(Emoji.keywords("zhenzhunai").isEmpty(), "no partial keyword");
        check(Emoji.keywords("nver").contains("女儿") && Emoji.keywords("qinglv").contains("情侣")
                && Emoji.keywords("qinglu").contains("情侣"), "old and standard umlaut keywords");
        check(Emoji.keywords("tiegao").contains("铁镐") && Emoji.keywords("chuiziyugao").contains("锤子与镐")
                && Emoji.keywords("tanchu").contains("弹出"), "tool and action pronunciations");
        Engine.Candidate other = new Engine.Candidate("攻击", "攻击", 6, -10, new int[0], -10, false);
        pool = new EmojiSuggestions();
        pool.typed(Collections.singletonList(other), "gongji", false);
        check(pool.rank(Collections.<String>emptyList(), 1, 1).all.contains("🐓"), "homophone outside results");
        Emoji.Glyph old = Emoji.glyph;
        try {
            Emoji.glyph = new Emoji.Glyph() { public boolean has(String glyph) { return !glyph.equals("🧭"); } };
            pool = new EmojiSuggestions();
            pool.simple("指南针");
            check(!pool.rank(Collections.<String>emptyList(), 10, 3).all.contains("🧭"), "unsupported glyph");
        } finally { Emoji.glyph = old; }
    }

    private static void catalog() throws Exception {
        java.nio.file.Path dir=java.nio.file.Paths.get(System.getProperty("emoji"));
        HashSet<String> primary=new HashSet<>(), all=new HashSet<>();
        for (String[] group : Emoji.CATS) for (String g : group) check(primary.add(g),"unique primary "+g);
        for (String line : java.nio.file.Files.readAllLines(dir.resolve("emoji-catalog.tsv"))) {
            if (line.startsWith("#")) continue;
            String[] fields=line.split("\t");
            String glyph=fields[1], base=fields[2];
            check(all.add(glyph) && primary.contains(base),"primary for "+glyph);
            check(base.equals(glyph) || Emoji.tones(base).contains(glyph),"tone for "+glyph);
            check(Emoji.forWord(fields[3]).contains(glyph),"Chinese name "+fields[3]);
            check(Emoji.named(fields[4]).contains(glyph),"exact spelling "+fields[4]);
        }
        check(primary.size()==1923 && all.size()==3963,"Emoji 18 complete");
        ExpressionPages pages=new ExpressionPages();
        pages.open(); pages.category(2); pages.capacity(4);
        boolean opened=false;
        do {
            for (int i=0; i<4 && !opened; i++) if ("👍".equals(pages.item(pages.page(),i))) {
                int old=pages.page();
                check(pages.showVariants(i) && pages.variantsOpen() && pages.count()==2,"thumb and five tones");
                check("👍🏿".equals(pages.item(1,1)) && pages.leaveVariants() && pages.page()==old,"restore exact page");
                opened=true;
            }
        } while (!opened && pages.turn(1));
        check(opened,"thumb in panel");
        for (String code : new String[]{"zhu","948"}) {
            EmojiSuggestions pool=new EmojiSuggestions();
            Engine.Candidate top=new Engine.Candidate("住","住",3,-5,new int[0],-5,false);
            pool.typed(Collections.singletonList(top),code,code.equals("zhu"));
            EmojiSuggestions.Ranked ranking=pool.rank(Collections.<String>emptyList(),18,2);
            check(ranking.inline.contains("🐖") && ranking.inline.contains("㊗️") && ranking.all.contains("🐷"),
                    "different meanings before duplicate pictures "+ranking.inline);
            check(ranking.positions[1]-ranking.positions[0]>=4,"keep variants apart");
        }
    }

    private static void editor() throws Exception {
        ime.prefs.putString("mode", "qwerty").putBoolean("emoji_cand", true);
        for (String layout : new String[]{"qwerty", "t9"}) {
            ime.prefs.putString("mode",layout);
            for (String raw : new String[]{"zhu","xiaozhu","zhuzhu"}) {
                normal();
                if (layout.equals("t9")) for (char digit : Engine.toT9(raw).toCharArray()) ime.onKey("T"+digit);
                else type(raw);
                flush();
                int pig=view.candidates.indexOf("🐖");
                check(pig>=2 && pig<7, "pig trigger " + layout + raw + " " + view.candidates);
                ime.onCandidate(pig); settled();
                check(ime.editor.fixed.equals("🐖"),"commit pig without prefix");
                finish();
            }
        }
        ime.prefs.putString("mode","qwerty");
        for (String code : new String[]{"zhu","zhuhe","zhufu","zhunihaoyun"}) {
            normal(); type(code); flush();
            int i=view.candidates.indexOf("㊗️");
            if (i<0) {
                ime.onTool("expand"); settled();
                int group=view.groupLabels.indexOf("表情");
                check(group>=0 && view.groups.get(group).contains("㊗️"),"blessing trigger "+code+" "+view.candidates);
                ime.onTool("moretab:"+group);
                ime.onTool("more:"+group+":"+view.groups.get(group).indexOf("㊗️"));
            } else ime.onCandidate(i);
            settled();
            check(ime.editor.fixed.equals("㊗️"),"exact qualified commit "+code);
            finish();
        }
        for (String[] row : new String[][]{{"bixin","🫶"}, {"zhenzhunaicha", "🧋"}, {"gongji","🐓"}, {"haha", "😂"},
                {"wangchai","🐶"}, {"feiwen", "😘"}, {"liulei","😢"}, {"wulian","🤦"}}) {
            normal(); type(row[0]); flush();
            int index = view.candidates.indexOf(row[1]);
            check(index >= 2 && index <= 7, row[0] + " expected " + row[1] + " in " + view.candidates);
            ime.onCandidate(index); settled();
            check(ime.editor.fixed.equals(row[1]), "tap inline emoji, consume spelling");
            finish();
        }
        for (String[] row : new String[][]{{"xiaoyudengyu","≤"}, {"pingfanggen","√"}, {"xiangzuojiantou","←"}}) {
            normal(); type(row[0]); flush();
            int literal = view.candidates.indexOf(row[1]);
            check(literal > 0, "literal " + row[0]);
            for (int i = 0; i < view.candidates.size(); i++) {
                String key = Emoji.key(view.candidates.get(i));
                if (i != literal && (key.equals(row[1]) || (row[1].equals("←") && key.equals("⬅"))))
                    check(!key.equals(row[1]) && i - literal >= 4, "literal emoji gap " + row[0]);
            }
            ime.onCandidate(literal); settled();
            check(ime.editor.fixed.equals(row[1]), "literal commits once " + row[0]);
            finish();
        }
        normal(); type("bixin"); flush(); ime.onTool("expand"); settled();
        int group = view.groupLabels.indexOf("表情");
        check(group > 0, "overflow tab");
        List<String> pool = view.groups.get(group);
        int n = 0, last = -10;
        for (int i = 0; i < view.candidates.size(); i++) {
            if (pool.contains(view.candidates.get(i))) {
                check(i - last >= 4, "three normal items between suggestions");
                last = i; n++;
            }
        }
        check(n == 2 && pool.size() > n && new HashSet<>(pool).size() == pool.size(), "limited strip, unique group");
        String choice = pool.get(pool.size() - 1);
        ime.onTool("moretab:" + group);
        ime.onTool("more:" + group + ":" + (pool.size() - 1)); settled();
        check(ime.editor.fixed.equals(choice) && !view.isMore(), "choose overflow once");
        finish();
        normal(); type("bixin"); flush();
        int chosen = view.candidates.indexOf(choice);
        check(chosen >= 2 && chosen <= 5, "learn accepted emoji");
        String next = view.candidates.get(chosen + 1);
        ime.onCandidate(chosen + 1); settled();
        check(ime.editor.fixed.equals(next) || view.composing.startsWith(next), "right neighbour still selects " + next);
        finish();
        normal(); type("bixin"); flush(); ime.onTool("expand"); settled();
        ime.prefs.putBoolean("emoji_cand", false); settled();
        ime.onTool("more:" + group + ":0");
        check(!view.isMore() && !view.candidates.contains(choice) && ime.editor.fixed.isEmpty(), "disable live, no stale tap");
        ime.prefs.putBoolean("emoji_cand", true); settled();
        check(view.candidates.contains(choice), "re-enable same input");
        finish();
        start(TYPE_CLASS_TEXT, PRIVATE); settled(); type("bixin"); flush(); ime.onTool("expand"); settled();
        check(!view.groupLabels.contains("表情") && !view.candidates.contains(choice), "private input");
        finish();
        normal(); type("bixin"); flush();
        String recent = ime.prefs.getString("emoji_recent_zh", "");
        ime.editor.accepts = false;
        int other = view.candidates.indexOf(pool.get(0));
        check(other > 0 && !pool.get(0).equals(choice), "reject a different emoji");
        ime.onCandidate(other); settled();
        check(recent.equals(ime.prefs.getString("emoji_recent_zh","")), "rejected commit");
        finish();
    }

    private static void pages() {
        ExpressionPages state = new ExpressionPages();
        state.open();
        check(state.kind() == ExpressionPages.EMOJI && state.category() == 1, "start on smileys without history");
        HashSet<String> faces = new HashSet<>();
        for (int type : new int[]{ExpressionPages.EMOJI, ExpressionPages.KAOMOJI}) {
            state.select(type);
            String[][] groups = type == ExpressionPages.EMOJI ? Emoji.CATS : Kaomoji.CATS;
            check(groups.length == state.tabs().length, "one label per category");
            state.category(0);
            check(state.empty() && state.count() == 1 && state.item(0, 0) == null && !state.turn(1), "empty recents");
            for (int tab=1; tab<groups.length;tab++) {
                state.category(tab);
                state.capacity(type==ExpressionPages.EMOJI ? 23 : 9);
                check(state.page()==0 && !state.turn(-1) && !state.turn(2), "no past first page or skipping");
                HashSet<String> seen = new HashSet<>();
                do {
                    for (int slot=0; slot<24; slot++) {
                        String item = state.item(state.page(),slot);
                        if (item == null) break;
                        if (type == ExpressionPages.EMOJI) check(seen.add(Emoji.key(item)), "dedup visible emoji");
                        else check(Kaomoji.contains(item) && item.indexOf('\n')<0 && faces.add(item), "valid unique kaomoji");
                    }
                } while (state.turn(1));
                check(state.page()==state.count()-1 && state.item(state.count(),0)==null && !state.turn(1), "last page");
                if (type==ExpressionPages.EMOJI)
                    for (String item : groups[tab]) check(!Emoji.canShow(item) || seen.contains(Emoji.key(item)), "reachable emoji");
            }
        }
        check(faces.size()==128 && !Kaomoji.contains("test"), "eight groups of faces");
        state.category(2);
        state.capacity(3);
        state.turn(1);
        String item = state.item(state.page(),0);
        state.select(ExpressionPages.EMOJI);
        state.category(1);
        state.capacity(15);
        state.select(ExpressionPages.KAOMOJI);
        check(state.category()==2 && state.page()==1 && item.equals(state.item(1,0)), "independent page memory");
        state.capacity(2);
        check(item.equals(state.item(state.page(),1)), "rotation keeps first visible item");
        state.setRecent(ExpressionPages.KAOMOJI,Arrays.asList("m(_ _)m","(T_T)"));
        state.open(); state.select(ExpressionPages.KAOMOJI);
        check(state.category()==0 && "m(_ _)m".equals(state.item(0,0)), "recents include spaces");
        state.setRecent(ExpressionPages.KAOMOJI,Arrays.asList("(T_T)","m(_ _)m"));
        check("m(_ _)m".equals(state.item(0,0)), "do not reshuffle under finger");
        state.category(0);
        check("(T_T)".equals(state.item(0,0)), "explicit refresh on tab");
        state.setRecent(ExpressionPages.KAOMOJI,null);
        check(state.empty() && state.item(0,0)==null, "hide stale recents immediately");
    }

    private static void expressions() throws Exception {
        normal();
        ime.onTool("emoji");
        check(view.isEmoji(), "open panel");
        type("nihao"); flush();
        ime.onKey("KAO:m(_ _)m"); ime.onKey("KAO:(T_T)"); ime.onKey("KAO:m(_ _)m"); settled();
        check(ime.editor.fixed.equals("你好m(_ _)m(T_T)m(_ _)m"), "flush spelling and insert face once");
        check(view.faceRecent.equals(Arrays.asList("m(_ _)m","(T_T)")), "face recency independent of emojis");
        String faces = ime.prefs.getString("kaomoji_recent_zh", ""), emoji = ime.prefs.getString("emoji_recent_zh", "");
        check("m(_ _)m\n(T_T)".equals(faces), "preserve spaces");
        ime.editor.accepts = false;
        ime.onKey("KAO:QAQ"); ime.onKey("EMO:🌮"); settled();
        check(faces.equals(ime.prefs.getString("kaomoji_recent_zh","")) && emoji.equals(ime.prefs.getString("emoji_recent_zh","")),
                "editor rejects faces and emoji");
        ime.onTool("emoji");
        finish();
        start(TYPE_CLASS_TEXT, PRIVATE); settled(); ime.onTool("emoji");
        check(view.emojiRecent == null && view.faceRecent == null, "private panel hides history");
        ime.onKey("KAO:QAQ"); ime.onKey("EMO:🌮"); settled();
        check("QAQ🌮".equals(ime.editor.fixed) && faces.equals(ime.prefs.getString("kaomoji_recent_zh",""))
                && emoji.equals(ime.prefs.getString("emoji_recent_zh","")), "no private history");
        ime.onTool("emoji"); finish();
        start(PASSWORD,0); settled(); ime.onTool("emoji"); ime.onKey("KAO:QAQ"); settled();
        check(!view.isEmoji() && ime.editor.fixed.isEmpty(), "password suppresses panel");
        finish();
        start(EMAIL,0); settled();
        ime.onKey("KAO:QAQ"); ime.onKey("KAO:unsupported"); settled();
        check("QAQ".equals(ime.editor.fixed) && view.faceRecent.get(0).equals("QAQ"), "English mode literal");
        for (int g=1;g<4;g++) for (String s : Kaomoji.CATS[g]) ime.onKey("KAO:"+s);
        settled();
        check(view.faceRecent.size()==32 && emoji.equals(ime.prefs.getString("emoji_recent_zh","")), "separate bounded histories");
        finish();
    }

    static void run() throws Exception {
        int old = checks;
        pool(); catalog(); editor(); pages(); expressions();
        System.out.println("Emoji recall and positions " + (checks - old) + " assertions");
    }
}
