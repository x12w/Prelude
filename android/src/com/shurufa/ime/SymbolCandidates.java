package com.shurufa.ime;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 只对完整读音给出可点选的字面符号。独立于汉字词频、补全、纠错和个人记录。 */
final class SymbolCandidates {
    private static final Map<String, Rule> letters = new HashMap<>();
    private static final Map<String, List<Rule>> digits = new HashMap<>();

    private static final class Rule {
        final String text, spelling;
        final int position;
        Rule(String text, String spelling) {
            this.text = text;
            this.spelling = spelling;
            // 单音节同音字多，给两个汉字留位。明确说出符号名时排在首选之后。
            position = spelling.indexOf(' ') < 0 ? 2 : 1;
        }

        /** 手动分词只能落在真实音节边界。九键已锁定的字母必须逐个匹配。 */
        boolean matches(String input, boolean t9) {
            int j = 0;
            for (int i = 0; i < input.length(); i++) {
                char c = input.charAt(i);
                if (j == spelling.length())
                    return t9 && c == '\'' && i == input.length() - 1 && i > 0 && Character.isLetter(input.charAt(i-1));
                if (spelling.charAt(j) == ' ') {
                    j++;
                    if (c == '\'') continue;
                }
                char py = spelling.charAt(j++);
                if (c != py && !(t9 && c == Engine.t9Digit(py))) return false;
            }
            return j == spelling.length();
        }
    }

    private static void put(String text, String... names) {
        for (String name : names) {
            String key = name.replace(" ", "");
            Rule rule = new Rule(text, name);
            if (letters.put(key, rule) != null) throw new IllegalArgumentException(name);
            String t9 = Engine.toT9(key);
            List<Rule> options = digits.get(t9);
            if (options == null) digits.put(t9, options = new ArrayList<>());
            options.add(rule);
        }
    }

    static {
        put("+", "jia", "jia hao");
        put("-", "jian", "jian hao");
        put("×", "cheng", "cheng yi", "cheng hao");
        put("÷", "chu", "chu yi", "chu hao");
        put("=", "deng yu", "deng hao", "deng yu hao");
        put("%", "bai fen bi", "bai fen hao", "bai fen zhi");
        put("^", "ci fang", "ci fang hao", "mi yun suan", "cha ru hao", "mi hao", "mi fu hao", "cha ru fu", "cha ru fu hao", "tuo zi fu", "jian jiao hao");
        put("‰", "qian fen bi", "qian fen hao", "qian fen zhi");
        put("±", "zheng fu", "zheng fu hao", "jia jian hao");
        put("≠", "bu deng yu", "bu deng hao");
        put("≈", "yue deng yu", "jin si deng yu", "yue deng hao");
        put(">", "da yu", "da yu hao");
        put("<", "xiao yu", "xiao yu hao");
        put("≥", "da yu deng yu", "da yu huo deng yu", "bu xiao yu");
        put("≤", "xiao yu deng yu", "xiao yu huo deng yu", "bu da yu");
        put("√", "gen hao", "ping fang gen");
        put("∞", "wu qiong", "wu qiong da");
        put("π", "yuan zhou lv", "yuan zhou lu");
        put("²", "ping fang");
        put("³", "li fang");
        put("㎡", "ping fang mi");
        put("°", "du shu", "du shu fu hao");
        put("℃", "she shi du");
        put("℉", "hua shi du");
        put("¥", "ren min bi", "ren min bi fu hao");
        put("$", "mei yuan", "mei yuan fu hao");
        put("€", "ou yuan");
        put("£", "ying bang");
        put("@", "ai te");
        put("#", "jing hao", "jing zi hao");
        put("*", "xing hao");
        put("&", "he hao");
        put("/", "xie gang", "zheng xie gang");
        put("\\", "fan xie gang");
        put("_", "xia hua xian");
        put("|", "shu xian", "shu gang", "guan dao fu");
        put("`", "fan yin hao", "chong yin fu");
        put("~", "bo lang hao", "bo lang xian");
        put("，", "dou hao");
        put("。", "ju hao");
        put("、", "dun hao");
        put("：", "mao hao");
        put("；", "fen hao");
        put("？", "wen hao");
        put("！", "tan hao", "gan tan hao", "jing tan hao");
        put("……", "sheng lue hao", "sheng lve hao");
        put("——", "po zhe hao");
        put("·", "jian ge hao");
        put("（", "zuo kuo hao");
        put("）", "you kuo hao");
        put("“", "zuo yin hao");
        put("”", "you yin hao");
        put("←", "zuo jian tou", "xiang zuo jian tou");
        put("→", "you jian tou", "xiang you jian tou");
        put("↑", "shang jian tou", "xiang shang jian tou");
        put("↓", "xia jian tou", "xiang xia jian tou");
        put("✓", "dui gou", "da gou");
        put("✗", "cuo hao", "da cha");
    }

    static void insert(List<Engine.Candidate> result, String input, boolean t9) {
        if (input.length() < 3 || input.length() > 22) return;
        String code = input.replace("'", "");
        Rule match = null;
        if (!t9) {
            match = letters.get(code);
            if (match == null || !match.matches(input, false)) return;
        } else {
            List<Rule> choices = digits.get(Engine.toT9(code));
            if (choices == null) return;
            for (Rule item : choices) {
                if (item.matches(input, true)) { match = item; break; }
            }
            if (match == null) return;
        }
        String entered = match.spelling.replace(' ', '\'');
        if (result.isEmpty()) {
            // 旧基础词典把“率”记作 lu，手动分词 yuan'zhou'lv 可能连一个词都没有。
            // 只在完整名称精确命中且无文字候选时补上词名，避免空格或连打自动提交符号。
            if (!match.text.equals("π")) return;
            Engine.Candidate name = new Engine.Candidate("圆周率", "圆周率", input.length(), 0, new int[0], 0, false);
            name.extra = "yuan zhou lv";
            name.entered = entered;
            result.add(name);
        }
        for (Engine.Candidate c : result) if (match.text.equals(c.text)) return;
        Engine.Candidate symbol = new Engine.Candidate(match.text, match.text, input.length(),
                result.get(result.size() - 1).score, new int[0], 0, false);
        symbol.symbolInput = input;
        symbol.entered = entered;
        result.add(Math.min(match.position, result.size()), symbol);
    }

    private SymbolCandidates() {}
}
