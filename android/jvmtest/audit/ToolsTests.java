package com.shurufa.ime;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CountDownLatch;

import static android.text.InputType.*;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

/** Arithmetic and U/V workflows, including editor rejections and stale selections. */
final class ToolsTests {
    private static final LocalDateTime NOW = LocalDateTime.of(2028, 2, 28, 23, 4, 5);

    private static void expressions() {
        for (String[] pair : new String[][]{
            {"0.1+0.2", "=0.3"}, {"12+3*4=", "=24"}, {"(12+3)×4", "=60"}, {"-.5*-4", "=2"},
            {"220*12.5%", "=27.5"}, {"5÷2", "=2.5"}, {"1/3", "≈0.333333333333"},
            {"0--1", "=1"}, {"-(12-2)/4", "=-2.5"}, {"80%", "=0.8"}, {"-2.1-2", "=-4.1"},
            {"1/10000000000000000000", "=0.0000000000000000001"}}) {
            DecimalExpression.Result result = DecimalExpression.evaluate(pair[0]);
            check(result != null && result.answer().equals(pair[1]), "decimal result " + pair[0]);
        }
        for (String bad : new String[]{"", "23", "2+", "1.", "1.0.", "3.1.1-2", "1/0", "0/(3-3)", "3^2",
                "1/0.000", "2*()", "NaN", "2+3==", "2a+3", "3E2+1", "3%%", "1+2+",
                "(((((((((((1+1)))))))))))", "11111111111111111111111111+1", "1+"+new String(new char[64])}) {
            check(DecimalExpression.evaluate(bad)==null, "reject malformed expression " + bad);
        }
        check(SpecialInput.normalize("LIT:（").equals("(") && SpecialInput.normalize("×").equals("*")
                && SpecialInput.normalize("EMO:1").isEmpty(), "mapped arithmetic symbols");
        check(SpecialInput.suffixes("1+2").equals(Arrays.asList("=3"))
                && SpecialInput.suffixes("1+2=").equals(Arrays.asList("3")), "numeric pad only appends");
        check(SpecialInput.suffixes("2028-02-29").equals(Arrays.asList("（星期二）"))
                && SpecialInput.suffixes("2027-02-29").isEmpty(), "date is not subtracted");
    }

    private static void formatting() {
        for (String[] pair : new String[][]{
                {"v12.05","壹拾贰点零伍"}, {"v12.05","壹拾贰元零伍分"}, {"v100010001","一亿零一万零一"},
                {"v100000001","一亿零一"}, {"v1000000000000","一兆"}, {"v010","零一零"}, {"v0","零元整"},
                {"v-12","负十二"}, {"v10018","一万零一十八"}, {"v1234.5","壹仟贰佰叁拾肆元伍角"},
                {"v2028-2-29","2028年2月29日"}, {"v20280229","二〇二八年二月二十九日"},
                {"v2028/2/29","星期二"}, {"v2028.02.29","2028-02-29"}, {"v0:00","零点整"},
                {"v23:30:04","二十三点三十分四秒"}, {"vsj","23:04"}, {"vmingtian","2028年2月29日"},
                {"vhoutian","2028年3月1日"}, {"vxq","星期一"}, {"vrqsj","2028-02-28 23:04"},
                {"v","23:04"}, {"v","2028-02-28"}, {"vip","vip"}}) {
            List<String> out=SpecialInput.values(pair[0],null,NOW);
            check(out.contains(pair[1]) && out.contains(pair[0]),"number/date "+pair[0]+" "+out);
        }
        for (String s : Arrays.asList("v2027-2-29","v2026.14.99","v25:30","v24:00","v12:60","v1/0","v3+"))
            check(SpecialInput.values(s,null,NOW).equals(Arrays.asList(s.substring(1),s)), "preserve incomplete "+s);
        check(SpecialInput.values("vip",null,NOW).get(0).equals("vip"), "v word keeps leading letter");
        check(SpecialInput.clock("rq",NOW).get(0).equals("2028年2月28日")
                && SpecialInput.clock("sj",NOW).get(0).equals("23:04"), "aliases follow local time");
        check(SpecialInput.t9Clock(Engine.toT9("riqi")).equals("riqi") && SpecialInput.t9Clock("77").isEmpty(),
                "require full T9 sequence");
    }

    private static void shapes() throws Exception {
        ShapeIndex index;
        try (InputStream in=Files.newInputStream(Paths.get(System.getProperty("prediction"),"shapes.tsv"))) {
            index=ShapeIndex.load(in);
        }
        for (String[] p : new String[][]{{"umumu","林"},{"umu'mu","林"},{"uriyue","明"},{"usandianshuiqing","清"},
                {"uhspn","木"},{"uhspd","木"},{"u1234","木"},{"u+4e00","一"},{"u0x1f600","😀"}}) {
            List<String> words=SpecialInput.values(p[0],index,NOW);
            check(words.contains(p[1]) && words.contains(p[0]) && words.size()==new HashSet<>(words).size(),
                    "shape or code point "+p[0]+" "+words);
        }
        for (String s : Arrays.asList("u+d800","u+110000","u+0000","u+200d","u+e001","uunknown"))
            check(SpecialInput.values(s,index,NOW).equals(Arrays.asList(s)), "unsafe or unknown "+s);
        for (String bad : new String[]{"","a","c\t林\n","xmumu\t林\n","ca\tA\n","ca\t林\nca\t木\n",
                "cx\t天\nca\t人\n","cx\t人", "ca\t林\t\n"}) {
            try {
                ShapeIndex.load(new ByteArrayInputStream(bad.getBytes(StandardCharsets.UTF_8)));
                throw new AssertionError("invalid shape index accepted");
            } catch (IOException ok) { check(true, "corrupt shape index"); }
        }
    }

    private static int datePosition() {
        for (int i=0; i<view.candidates.size(); i++) if (view.candidates.get(i).matches("[0-9]{4}年.+月.+日")) return i;
        return -1;
    }

    private static void service() throws Exception {
        Engine e=ShurufaIME.engine();
        e.user.clear();
        ime.prefs.putBoolean("typing_tools",true).putString("mode","qwerty");
        normal();
        type("v12+3*4"); settled();
        check(view.numeric && view.utility.equals("v") && first().equals("24") && ime.editor.fixed.isEmpty()
                && ime.keyPrior()==null, "V previews result locally");
        ime.onKey("ACCEPT_TOOL"); settled();
        check(ime.editor.fixed.equals("24") && !view.numeric && view.utility.isEmpty(), "V accepts only result");
        type("uriyue"); settled();
        check(view.utility.equals("u") && first().equals("明"), "U components " + view.candidates);
        ime.onCandidate(0); settled();
        check(ime.editor.fixed.equals("24明") && e.user.records().isEmpty(), "tools not training rows");
        finish(); normal();
        type("umumu"); ime.onKey("ENTER"); settled();
        check(ime.editor.fixed.equals("umumu"), "explicit literal U");
        type("v123"); ime.onKey("CLEAR"); settled();
        check(view.utility.isEmpty() && !view.numeric && ime.editor.fixed.equals("umumu"), "cancel V");
        type("v12"); ime.onKey("DEL"); ime.onKey("DEL_REPEAT"); ime.onKey("DEL_REPEAT"); ime.onKey("DEL_REPEAT"); settled();
        check(ime.editor.fixed.equals("umumu") && !view.numeric, "hold never erases previous word");
        finish(); normal();
        type("riqi"); settled();
        check(first().equals("日期") && datePosition()==1, "normal word retains first slot " + view.candidates);
        String date=view.candidates.get(1);
        ime.onCandidate(1); settled();
        check(ime.editor.fixed.equals(date) && view.composing.isEmpty(), "date commits without pinyin");
        finish(); normal();
        type("riqi"); settled();
        int n=3;
        String after=view.candidates.get(n);
        ime.onCandidate(n); settled();
        check(ime.editor.fixed.equals(after), "mapped candidate after date " + after);
        finish(); normal();
        enter("nv"); settled();
        check(ime.editor.fixed.equals("女"), "v in pinyin");
        finish(); normal();
        ime.onKey("NUM"); type("12+3*4"); settled();
        check(ime.editor.fixed.equals("12+3*4") && first().equals("=24"), "inline arithmetic preserves original");
        ime.onCandidate(0); settled();
        check(ime.editor.fixed.equals("12+3*4=24"), "append exact numeric suffix");
        finish(); normal(); type("5+6"); settled();
        ime.editor.fixed="5+9";
        ime.onCandidate(0); settled();
        check(ime.editor.fixed.equals("5+9"), "editor changed before tap");
        finish(); normal(); type("2+5"); settled();
        ime.onUpdateSelection(3,3,0,2,-1,-1); settled();
        check(view.candidates.isEmpty(), "selection clears all shortcuts");
        finish(); normal();
        type(String.join("",Collections.nCopies(65,"1"))+"2+2"); settled();
        check(!first().equals("=4"), "never evaluate just a truncated suffix");
        type("。3+3"); settled();
        check(first().equals("=6"), "new number after overflow");
        finish(); normal();
        ime.editor.accepts=false; type("1+2"); settled();
        check(!view.candidates.contains("=3"), "rejected numbers are not expression history");
        ime.editor.accepts=true;
        CountDownLatch gate=pause();
        try { type("v2+4"); check(first().equals("6"), "no dependency on candidate worker"); }
        finally { gate.countDown(); }
        settled(); check(first().equals("6"), "late results cannot replace V");
        ime.prefs.putBoolean("typing_tools",false); settled();
        check(view.utility.isEmpty() && !view.numeric && !first().equals("6"), "disable tools while composing");
        finish(); normal();
        type("riqi"); settled();
        check(datePosition()<0 && first().equals("日期"), "tools independently disabled");
        finish(); ime.prefs.putBoolean("typing_tools",true);
        start(PASSWORD,0); type("v123u"); settled();
        check(ime.editor.fixed.equals("v123u") && ime.editor.reads==0 && view.utility.isEmpty(), "password is literal");
        finish(); start(TYPE_CLASS_TEXT,PRIVATE);
        type("v"); settled();
        check(view.utility.isEmpty() && ime.editor.reads==0 && ime.keyPrior()==null, "no tool or key prediction in private field");
        finish(); start(TYPE_CLASS_NUMBER,0); type("2+2"); settled();
        check(!view.candidates.contains("=4") && ime.keyPrior()==null, "numeric-only editor");
        finish(); ime.prefs.putString("mode","t9"); normal();
        for(char c:Engine.toT9("riqi").toCharArray()) ime.onKey("T"+c);
        settled(); check(datePosition()>=0, "T9 date shortcut " + view.candidates);
        finish(); ime.prefs.putString("mode","qwerty"); e.user.clear();
    }

    static void run() throws Exception { expressions(); formatting(); shapes(); service(); }
}
