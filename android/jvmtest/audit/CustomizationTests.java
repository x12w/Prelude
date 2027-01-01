package com.shurufa.ime;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static com.shurufa.ime.PredictionProbe.check;
import static com.shurufa.ime.PredictionTests.*;

/** 在独立试打会话中验证键盘布局以及内置、更新、停用三种规则来源。 */
final class CustomizationTests {
    private final TrialTyping trial = new TrialTyping(new Context(), true);
    private TrialTyping.Result shown;

    private TrialTyping.Result press(String code) throws Exception {
        return shown = trial.input(code, shown, null);
    }

    private TrialTyping.Result type(String letters) throws Exception {
        for (char key : letters.toCharArray()) press(Character.isDigit(key) ? "T"+key : String.valueOf(key));
        return shown;
    }

    private static void dimensions() {
        SharedPreferences prefs = new SharedPreferences();
        check(KeyboardSize.read(prefs).isDefault(), "existing installs keep base geometry");
        KeyboardSize a = new KeyboardSize(1, 1, 100, 10);
        check(a.row==44 && a.width==75 && a.bottom==64 && a.align==1, "clamp untrusted preferences");
        check(a.pixelsWide(720,2)==547 && a.leftInset(173)==86, "center and enforce minimum width");
        check(a.pixelsWide(520,2)==520 && a.pixelsWide(800,2)==600, "narrow and wide viewports");
        KeyboardSize b = new KeyboardSize(72, 86, 20, KeyboardSize.RIGHT);
        b.save(prefs);
        KeyboardSize copy = KeyboardSize.read(prefs);
        check(copy.row==72 && copy.width==86 && copy.bottom==20 && copy.leftInset(30)==30, "persist all dimensions");
        check(b.rowPixels(4,2,640)==133 && b.bottomPixels(640,2,640)==0, "clamp at short height");
        check(b.rowPixels(5,2,1500)==144 && b.bottomPixels(828,2,1500)==40, "restore preference on rotation");
        check(b.bottomPixels(600,2,618)==18 && b.rowPixels(1,2,620)==144, "reduce bottom before keys");
        check(new KeyboardSize(54,80,0,0).leftInset(20)==0, "left alignment");
        KeyboardSize.DEFAULT.save(prefs);
        check(KeyboardSize.read(prefs).isDefault() && !KeyboardSize.setting("mode"), "reset and independent preferences");
    }

    private static void rules(Engine e, Path dir) throws Exception {
        String header="PreludeSpellings1\t1\n", row="嗯\tn\ten\twhole\t16\n";
        for (String bad : new String[]{"",header+row.trim(),header+row+row,"PreludeSpellings1\t2\n"+row+row,
                header+row.replace("en","n"),header+row.replace("en","e*"),header+row.replace("en","en en"),
                header+row.replace("whole","wordx"),header+row.replace("16","21"),header+row.replace("16","-81"),
                header+row.replace("16","01"),header+row.replace("\tn\t","\txxx\t"),header+row.replace("\n","\r\n"),
                new String(new char[SpellingRules.MAX_BYTES+1])+"\n"})
            reject("invalid rule rejected",()->SpellingRules.parse(bad));
        reject("strict utf-8",()->SpellingRules.read(new ByteArrayInputStream(new byte[]{(byte)255,10})));
        e.setContext("");
        e.privacy=false; e.t9=false;
        e.install(WordPack.EMPTY);
        List<String> lines=Files.readAllLines(dir.resolve("spellings.tsv"));
        for (int i=1;i<lines.size();i++) {
            String[] f=lines.get(i).split("\t");
            for (boolean nine : new boolean[]{false,true}) {
                e.t9=nine;
                String py=f[2].replace(" ",""), code=nine?Engine.toT9(py):py;
                List<Engine.Candidate> output=e.query(code);
                int rank=text(output).indexOf(f[0]);
                check(rank>=0 && rank<6 && output.get(rank).consumed==code.length(),
                        "adapted spelling in first six "+code+" -> "+f[0]+" rank="+rank);
            }
        }
        e.t9=true;
        for (String[] t : new String[][]{{"743666","shen'mo","shen'me"},{"36","en","n"}}) {
            List<Engine.Candidate> q=e.rerankCopy(e.query(t[0],false));
            check(PinyinCandidates.displayOf(e,q,t[0],true).equals(t[1]) && e.pinyinOf(q.get(0)).equals(t[2]),"T9 displayed and canonical readings");
        }
        e.t9=false;
        SpellingRules rules=SpellingRules.parse(header+"你好\tni hao\tni hau\tword\t5\n");
        WordPack local=WordPack.parse(pack("新词\txin ci\t60\n"));
        WordPack merged=WordPack.merge(local,WordPack.EMPTY.withSpellings(rules));
        check(merged.spellings==rules && merged.byWord("新词")!=null && local.spellings==null,"local pack survives rule-only update");
        e.install(merged);
        Engine.Candidate old=typed(e,"nihau");
        check(old.text.equals("你好") && old.corrected && typed(e,"en").text.equals("恩"),"hot replacement, no stale built-ins");
        e.install(WordPack.EMPTY.withSpellings(SpellingRules.parse(header+"龘龘\tda da\tni hau\tword\t20\n")));
        check(!e.current(old) && !text(e.query("nihau")).contains("龘龘"),"never invent a missing base term");
        e.install(WordPack.EMPTY);
        check(typed(e,"en").text.equals("嗯"),"removed rules restore defaults");

        // 随包词“樊振东”的补全得分高，但不应把只差一个尾音的“反正”挤到第五名以后。
        byte[] data = Files.readAllBytes(dir.resolve("official.tsv"));
        int[] version = new int[1];
        java.util.TreeMap<String,int[]> terms = WordPack.rows2(data, version);
        WordPack official = WordPack.fromRows2(version[0], WordPack.sha256(data), terms)
                .withSpellings(SpellingRules.parse(String.join("\n",lines)+"\n"));
        e.install(official);
        e.setContext("");
        boolean previous = e.offerCompletions;
        e.offerCompletions = true;
        List<Engine.Candidate> fast = e.query("fanzhen",false);
        for (List<Engine.Candidate> candidates : java.util.Arrays.asList(fast, e.rerankCopy(fast))) {
            List<String> out = text(candidates);
            int tail = out.indexOf("反正"), extension = out.indexOf("樊振东");
            check(tail>=0 && tail<5 && extension>tail && candidates.get(tail).omitted==-1
                    && candidates.get(extension).completion, "prefer similar direct tail before a full completion " + out);
        }
        e.offerCompletions = previous;
        e.install(WordPack.EMPTY);
    }

    private void typing(Engine real) throws Exception {
        int records=real.user.records().size();
        press("MODE:qwerty");
        check(type("shenmo").labels.get(0).equals("什么") && shown.composing.equals("shen'mo"),"trial with built-in table");
        TrialTyping.Result stale=shown;
        press("DEL");
        check(trial.input("PICK:0",stale,null)==shown && shown.text.isEmpty(),"stale tap rejected");
        press("o");
        check(press("PICK:0").text.equals("什么") && shown.composing.isEmpty(),"trial commit");
        type("en");
        check(press("SPACE").text.equals("什么嗯"),"trial space");
        press("EMO:😀");
        check(press("DEL").text.equals("什么嗯"),"delete supplementary character");
        press("LANG");
        check(type("en").text.equals("什么嗯en") && shown.labels.contains("en") && shown.composing.isEmpty(),"literal English with suggestions");
        check(press("KAO:m(_ _)m").text.equals("什么嗯enm(_ _)m"),"kaomoji with space");
        press("RESET");
        press("MODE:t9");
        check(type("7436").syllables.contains("shen"),"nine-key syllable picker");
        press("PY:shen");
        check(type("66").labels.get(0).equals("什么"),"locked T9");
        press("DEL");press("DEL");press("DEL");
        check(shown.syllables.contains("shen"),"unlock T9 on delete");
        press("CLEAR");
        check(type("36").labels.get(0).equals("嗯") && shown.composing.equals("en"),"short T9");
        press("RESET");
        press("MODE:wubi");
        check(type("g").labels.get(0).equals("一") && !shown.hints.isEmpty(),"Wubi preview");
        press("RESET");
        press("MODE:qwerty");
        OfficialWords.pack=WordPack.EMPTY.withSpellings(SpellingRules.parse("PreludeSpellings1\t0\n"));
        check(type("shenmo").labels.get(0).equals("神魔"),"trial refreshes after installed update");
        OfficialWords.pack=WordPack.EMPTY;
        press("RESET");
        check(type("en").labels.get(0).equals("嗯"),"trial falls back after removing update");
        check(press("RESET").text.isEmpty() && shown.composing.isEmpty() && shown.labels.isEmpty(),"clear trial");
        byte[] pack=Files.readAllBytes(java.nio.file.Paths.get(System.getProperty("prediction"),"official.tsv"));
        OfficialWords.pack=WordPack.fromRows2(3,WordPack.sha256(pack),WordPack.rows2(pack,null));
        check(type("bianchengzhinengti").labels.contains("编程智能体"),"offline bundled terms in trial");
        OfficialWords.pack=WordPack.EMPTY;
        press("RESET");
        for (String[] chinese : new String[][]{{"qwerty","nihao"}, {"t9","64426"}, {"wubi","wqvb"}})
            exercises(chinese[0], chinese[1]);
        check(real.user.records().size()==records,"trial never writes personal history");
    }

    /** 同一会话在四个标签中来回切换。按标签提示实际敲键和选词，再用引导本身判断结果。 */
    private void exercises(String mode, String input) throws Exception {
        KeyboardGuideState s = new KeyboardGuideState(new SharedPreferences());
        s.select(mode);
        for (int task : new int[]{0, 1, 2, 3, 0}) {
            s.practice(task, s.passed());
            press("RESET");
            press("MODE:" + s.trialMode());
            check(shown.composing.isEmpty() && shown.text.isEmpty() && shown.labels.isEmpty(),
                    "no trial data carried over to next task");
            switch (task) {
                case KeyboardGuideState.CHINESE:
                    int index = type(input).labels.indexOf("你好");
                    check(index >= 0 && s.check(shown.text, !shown.composing.isEmpty())==KeyboardGuideState.WAITING,
                            "Chinese trial example available and not yet selected " + mode);
                    press("PICK:" + index);
                    break;
                case KeyboardGuideState.ENGLISH:
                    type("Hello");
                    break;
                case KeyboardGuideState.DIGITS:
                    for (String digit : new String[]{"2", "0", "2", "7"}) press(digit);
                    check(s.check(shown.text, false)==KeyboardGuideState.DIFFERENT, "numeric typo");
                    press("DEL");
                    press("6");
                    break;
                case KeyboardGuideState.SYMBOLS:
                    press("?");
                    press("！");
                    break;
            }
            check(s.check(shown.text, !shown.composing.isEmpty())==KeyboardGuideState.MATCH && s.done(task),
                    "trial output matches expected " + mode + " task " + task + " got " + shown.text);
        }
        check(s.allDone() && mode.equals(s.primary()), "all exercises finished with original input mode");
    }

    static void run(Engine e,Path dir) throws Exception {
        dimensions();
        rules(e,dir);
        new CustomizationTests().typing(e);
    }
}
