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

    private static void editor() throws Exception {
        ime.prefs.putString("mode", "qwerty").putBoolean("emoji_cand", true);
        for (String[] row : new String[][]{{"bixin","🫶"}, {"zhenzhunaicha", "🧋"}, {"gongji","🐓"}, {"haha", "😂"}}) {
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
        String recent = ime.prefs.getString("emoji_recent", "");
        ime.editor.accepts = false;
        int other = view.candidates.indexOf(pool.get(0));
        check(other > 0 && !pool.get(0).equals(choice), "reject a different emoji");
        ime.onCandidate(other); settled();
        check(recent.equals(ime.prefs.getString("emoji_recent","")), "rejected commit");
        finish();
    }

    static void run() throws Exception {
        int old = checks;
        pool(); editor();
        System.out.println("Emoji recall and positions " + (checks - old) + " assertions");
    }
}
