package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.*;
import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

final class EnglishCandidateTests {
    private static final String EMOJI=PredictionPrefs.key("en","emoji_cand");
    private static final String SYMBOL=PredictionPrefs.key("en","symbol_cand");

    private static void corpus() throws Exception {
        HashSet<String> bases=new HashSet<>(),covered=new HashSet<>();
        for (String row:Files.readAllLines(Paths.get(System.getProperty("emoji"),"emoji-catalog.tsv")))
            if (!row.startsWith("#")) bases.add(row.split("\t")[2]);
        for (String row:Files.readAllLines(Paths.get(System.getProperty("emoji"),"emoji-en.tsv"))) {
            if (row.startsWith("#")) continue;
            String key=row.substring(0,row.indexOf('\t'));
            List<String> declared=Emoji.forEnglish(key);
            check(key.matches("[a-z]{2,40}") && !declared.isEmpty() && declared.size()<=48
                    && new HashSet<>(declared).size()==declared.size() && bases.containsAll(declared),
                    "valid exact trigger "+key);
            covered.addAll(declared);
            LanguageEngine.Result r=EnglishCandidates.build(null,key.toUpperCase(Locale.ROOT),null,false,true,
                    true,true,Collections.<String>emptyList());
            check(r.emojis.size()>0 && r.words.size()<=3 && !r.literal(r.words.get(0)),
                    "raw uppercase unmodified, icons never take first place "+key);
        }
        check(covered.equals(bases),"coverage across all unmodified emoji "+covered.size());
        Emoji.Glyph old=Emoji.glyph;
        try {
            Emoji.glyph=new Emoji.Glyph(){public boolean has(String glyph){return !glyph.equals("🐖");}};
            LanguageEngine.Result alt=EnglishCandidates.build(null,"pig",null,false,false,true,true,Collections.<String>emptyList());
            check(!alt.emojis.contains("🐖") && alt.words.contains("🐷"),"glyph fallback promotes available alternative");
        } finally { Emoji.glyph=old; }
    }

    static void run() throws Exception {
        int initial=checks;
        corpus();
        TrialTyping trial=new TrialTyping(new android.content.Context(),false);
        TrialTyping.Result t=trial.input("MODE:english",null,null);
        for (char key:"Hello PIG".toCharArray()) t=trial.input(key==' ' ? "SPACE" : ""+key,t,null);
        check(t.text.equals("Hello PIG") && t.labels.contains("🐖") && t.englishSuffix.equals("PIG") && t.composing.isEmpty(),"trial English case and emoji");
        t=trial.input("PICK:"+t.labels.indexOf("🐖"),t,null);
        check(t.text.equals("Hello 🐖"),"trial replaces suffix only");
        for (char key:"plus".toCharArray()) t=trial.input(""+key,t,null);
        t=trial.input("PICK:"+t.labels.indexOf("+"),t,null);
        check(t.text.equals("Hello 🐖+"),"trial symbol");
        ime.prefs.putBoolean("start_english",true).putBoolean(EMOJI,true).putBoolean(SYMBOL,true);
        EnglishEngine g=ShurufaIME.english();
        for (String[] pair:new String[][]{{"pig","🐖"},{"LOVE","❤️"},{"cat","🐱"},{"lol","😂"},
                {"Smile","😊"},{"congrats","🎉"},{"thankyou","🙏"},{"coffee","☕"},{"hello","👋"}}) {
            normal(); type(pair[0]); settled();
            check(view.candidates.indexOf(pair[1])>0 && view.candidates.indexOf(pair[1])<=3
                    && view.composing.equals(pair[0]),"inline "+Arrays.toString(pair)+" "+view.candidates);
            int prior=-5, count=0;
            for (int i=0;i<view.candidates.size();i++) if (Emoji.forEnglish(pair[0]).contains(view.candidates.get(i))) {
                check(i-prior>=4 && ++count<=2,"English emoji spacing");
                prior=i;
            }
            ime.onCandidate(view.candidates.indexOf(pair[1])); settled();
            check(ime.editor.fixed.equals(pair[1]) && ime.editor.composing.isEmpty()
                    && !g.hasUserWord(pair[0].toLowerCase(Locale.ROOT)) && !g.hasUserWord(pair[1]),"explicit non-word "+pair[0]);
            finish();
        }
        normal(); type("PIG"); settled();
        ime.onTool("expand");
        check(view.more && view.groups.size()==2 && view.groups.get(1).contains("🐷"),"English expansion");
        int alt=view.groups.get(1).indexOf("🐷");
        ime.onTool("more:1:"+alt); settled();
        check(ime.editor.fixed.equals("🐷") && !view.more,"expanded emoji replaces the word");
        type("pig"); settled();
        check(view.candidates.indexOf("🐷")>0 && view.candidates.indexOf("🐷")<view.candidates.indexOf("🐖"),
                "recent selection changes order "+view.candidates);
        ime.onTool("expand"); ime.prefs.putBoolean(EMOJI,false); settled();
        check(!view.candidates.contains("🐖") && view.groups.size()==1 && view.composing.equals("pig"),"disable emoji in place");
        ime.onTool("more:1:0");
        check(ime.editor.fixed.equals("🐷pig"),"stale selection after opt-out");
        ime.prefs.putBoolean(EMOJI,true); settled();
        check(view.more && view.groups.size()==2,"live enable");
        ime.onTool("more:0:0"); settled();
        check(ime.editor.fixed.equals("🐷pig ") && !view.more,"literal pick uses normal word behavior");
        finish();
        for (String[] pair:new String[][]{{"PLUS","+"},{"minus","-"},{"equals","="},{"percent","%"},
                {"dollar","$"},{"hashtag","#"},{"questionmark","?"},{"multiply","×"},{"infinity","∞"}}) {
            normal(); type(pair[0]); settled();
            int index=view.candidates.indexOf(pair[1]);
            check(index>=1 && index<3 && view.candidates.contains(pair[0]),"English symbol "+pair[0]+" "+view.candidates);
            for (String glyph:Emoji.forEnglish(pair[0]))
                check(!view.candidates.contains(glyph) || view.candidates.indexOf(glyph)>=index+4,"symbol before variant");
            ime.prefs.putBoolean(SYMBOL,false); settled();
            check(!view.candidates.contains(pair[1]) && view.composing.equals(pair[0]),"live symbol opt-out");
            ime.prefs.putBoolean(SYMBOL,true); settled();
            ime.onCandidate(view.candidates.indexOf(pair[1])); settled();
            check(ime.editor.fixed.equals(pair[1]) && !g.hasUserWord(pair[1]),"symbol commits literally");
            finish();
        }
        normal(); type("plus"); ime.onKey("SPACE"); settled();
        check("plus ".equals(ime.editor.fixed),"space never selects the symbol");
        finish();
        normal(); type("pig"); ime.prefs.putBoolean("privacy",true); settled();
        check(!view.candidates.contains("🐖"),"privacy clears icons immediately");
        ime.prefs.putBoolean("privacy",false); settled();
        check(!view.candidates.contains("🐖"),"privacy gap invalidates active composition");
        finish();
        for (int flag:new int[]{EMAIL,PASSWORD,TYPE_CLASS_TEXT}) {
            start(flag,flag==TYPE_CLASS_TEXT ? PRIVATE : 0); type("plus"); settled();
            check(!view.candidates.contains("+") && !view.candidates.contains("➕"),"sensitive field has no glyphs");
            finish();
        }
        ime.prefs.edit().remove(EMOJI).remove(SYMBOL).remove("start_english").remove("privacy").apply();
        g.clearUser();
        System.out.println("English candidates "+(checks-initial)+" assertions");
    }
}
