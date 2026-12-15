package com.shurufa.ime;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

public final class ScriptTest {
    static int n;
    static void same(String want, String have) {
        n++;
        if (!want.equals(have)) throw new AssertionError(want + " != " + have);
    }
    public static void main(String[] args) throws Exception {
        String[][] examples = {
                {"konnichiha","こんにちは"}, {"nihongo","にほんご"}, {"toukyou","とうきょう"},
                {"gakkou","がっこう"}, {"shashin","しゃしん"}, {"arigatou","ありがとう"},
                {"kyou","きょう"}, {"shinyou","しにょう"}, {"shin'you","しんよう"},
                {"shinnyou","しんにょう"}, {"shimbun","しんぶん"},
                {"shinbun","しんぶん"}, {"annai","あんない"}, {"kippu","きっぷ"},
                {"kyo","きょ"}, {"matte","まって"}, {"ra-men","らーめん"}, {"k","k"},
                {"shi","し"}, {"chi","ち"}, {"tsu","つ"}, {"nya","にゃ"}, {"kitte","きって"}
        };
        for (String[] e : examples) same(e[1], ScriptInput.japanese(e[0]));
        same("こんにちは",ScriptInput.kana("コンニチハ",false));
        same("キャット",ScriptInput.kana("きゃっと",true));
        same("が", ScriptInput.modifyKana("か"));
        same("ぱ", ScriptInput.modifyKana("ば"));
        same("っ", ScriptInput.modifyKana("つ"));
        same("ガ", ScriptInput.modifyKana("カ"));
        same("ッ", ScriptInput.modifyKana("ツ"));
        same("パ", ScriptInput.modifyKana("バ"));
        same("あハ", ScriptInput.modifyKana("あパ"));
        same("", ScriptInput.modifyKana(""));
        same("ㄱ",ScriptInput.compose("ko","r"));
        same("가",ScriptInput.compose("ko","rk"));
        same("간",ScriptInput.compose("ko","rks"));
        same("가나",ScriptInput.compose("ko","rksk"));
        same("값",ScriptInput.compose("ko","rkqt"));
        same("갑시",ScriptInput.compose("ko","rkqtl"));
        same("값이",ScriptInput.compose("ko","rkqtdl"));
        same("한국어",ScriptInput.compose("ko","gksrnrdj"));
        same("안녕하세요",ScriptInput.compose("ko","dkssudgktpdy"));
        same("한글",ScriptInput.compose("ko","gksrmf"));
        same("괜찮아",ScriptInput.compose("ko","rhoscksgdk"));
        same("dsgtd",ScriptInput.initials("안녕하세요"));
        for (char ch=0xac00; ch<=0xd7a3; ch++) {
            String s = String.valueOf(ch);
            same(s, ScriptInput.compose("ko",ScriptInput.fold("ko",s)));
        }
        same("espanol",ScriptInput.fold("es","español"));
        same("strasse",ScriptInput.fold("de","Straße"));
        same("coracao",ScriptInput.fold("pt","coração"));
        same("ecole",ScriptInput.fold("fr","École"));
        same("ежик",ScriptInput.fold("ru","Ёжик"));
        for (String file : args) {
            List<String> lines = Files.readAllLines(Paths.get(file));
            for (String line : lines) {
                String[] p = line.split("\t", -1);
                same(p[2],ScriptInput.fold(p[0], p[1]).toLowerCase(java.util.Locale.ROOT));
            }
        }
        System.out.println("Script checks " + n);
    }
}
