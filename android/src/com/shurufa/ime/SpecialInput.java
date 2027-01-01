package com.shurufa.ime;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Context-free tools. Formatting never reads an editor, opens a file or trains a model. */
final class SpecialInput {
    private static final String DIGITS = "零一二三四五六七八九", BIG = "零壹贰叁肆伍陆柒捌玖";
    private static final Pattern DATE = Pattern.compile("([1-9][0-9]{3})([./-])([0-9]{1,2})\\2([0-9]{1,2})");
    private static final Pattern TIME = Pattern.compile("([0-9]{1,2}):([0-9]{2})(?::([0-9]{2}))?");
    private static final Pattern NUMBER = Pattern.compile("-?[0-9]{1,16}(?:\\.[0-9]{1,12})?");
    private static final Pattern UNICODE = Pattern.compile("(?:\\+|0x)?([0-9a-f]{4,6})");
    private static final DateTimeFormatter HM = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT);
    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT);

    static String normalize(String key) {
        if (key.startsWith("LIT:")) key = key.substring(4);
        if (key.equals("DOT")) return ".";
        if (key.length()!=1) return "";
        char c = key.charAt(0);
        if (c>='！' && c<='～') c -= 0xfee0;
        if (c=='。') c='.';
        if ("×x".indexOf(c)>=0) c='*';
        if (c=='÷') c='/';
        if (c=='−') c='-';
        return "0123456789+-*/%().:=".indexOf(c)<0 ? "" : String.valueOf(c);
    }

    private static String digitByDigit(String text, String names) {
        StringBuilder out = new StringBuilder();
        for (int i=0; i<text.length(); ++i) out.append(names.charAt(text.charAt(i)-'0'));
        return out.toString();
    }

    /** Chinese numerals use groups of four digits, with one 零 for a skipped span. */
    private static String whole(String digits, boolean big) {
        String names = big ? BIG : DIGITS;
        String small = big ? " 拾佰仟" : " 十百千";
        StringBuilder out = new StringBuilder();
        boolean zero = false;
        for (int group=(digits.length()-1)/4; group>=0; group--) {
            int end = digits.length()-group*4, start = Math.max(0, end-4);
            boolean nonzero = false;
            for (int i=start; i<end; i++) {
                int n = digits.charAt(i)-'0';
                if (n==0) { zero |= out.length()>0; continue; }
                if (zero) out.append('零');
                zero = false;
                int pow = end-i-1;
                if (big || out.length()>0 || n!=1 || pow!=1) out.append(names.charAt(n));
                if (pow>0) out.append(small.charAt(pow));
                nonzero = true;
            }
            if (nonzero && group>0) out.append(" 万亿兆".charAt(group));
            // A group ending in zero does not require an extra 零 if the
            // following group begins at its thousands place.
            if (nonzero) zero = false;
        }
        return out.length()==0 ? "零" : out.toString();
    }

    private static void number(String value, LinkedHashSet<String> out) {
        if (!NUMBER.matcher(value).matches()) return;
        String sign = value.startsWith("-") ? "负" : "";
        String[] fields = value.substring(sign.isEmpty() ? 0 : 1).split("\\.");
        String integer = fields[0], fraction = fields.length==1 ? "" : fields[1];
        String plain = sign + whole(integer,false);
        String capital = sign + whole(integer,true);
        if (fraction.isEmpty() && integer.length()>1 && integer.startsWith("0"))
            out.add(sign+digitByDigit(integer,DIGITS));
        out.add(plain + (fraction.isEmpty() ? "" : "点"+digitByDigit(fraction,DIGITS)));
        if (fraction.length()<=2 && sign.isEmpty()) {
            int jiao = fraction.isEmpty() ? 0 : fraction.charAt(0)-'0';
            int fen = fraction.length()<2 ? 0 : fraction.charAt(1)-'0';
            String money = capital+"元";
            if (jiao>0) money += BIG.charAt(jiao)+"角";
            if (fen>0) money += (jiao==0 && !capital.equals("零") ? "零" : "")+BIG.charAt(fen)+"分";
            else if (jiao==0) money += "整";
            out.add(money);
        }
        out.add(capital + (fraction.isEmpty() ? "" : "点"+digitByDigit(fraction,BIG)));
        if (fraction.isEmpty() && integer.length()>1) out.add(sign+digitByDigit(integer,DIGITS));
    }

    private static String weekday(LocalDate date) {
        return "星期"+"一二三四五六日".charAt(date.getDayOfWeek().getValue()-1);
    }

    private static void date(LocalDate date, LinkedHashSet<String> out) {
        String md = date.getMonthValue()+"月"+date.getDayOfMonth()+"日";
        String full = date.getYear()+"年"+md;
        out.add(full);
        out.add(date.toString());
        out.add(md+weekday(date));
        out.add(digitByDigit(String.valueOf(date.getYear()),"〇一二三四五六七八九")+"年"
                +whole(String.valueOf(date.getMonthValue()),false)+"月"+whole(String.valueOf(date.getDayOfMonth()),false)+"日");
        out.add(weekday(date));
    }

    private static void time(LocalTime time, boolean seconds, LinkedHashSet<String> out) {
        out.add(time.format(seconds ? HMS : HM));
        String minutes = time.getMinute()==0 && !seconds ? "整" : time.getMinute()+"分";
        String suffix = seconds ? time.getSecond()+"秒" : "";
        out.add(time.getHour()+"点"+minutes+suffix);
        out.add(whole(String.valueOf(time.getHour()),false)+"点"
                +(time.getMinute()==0 && !seconds ? "整" : whole(String.valueOf(time.getMinute()),false)+"分")
                +(seconds ? whole(String.valueOf(time.getSecond()),false)+"秒" : ""));
        if (!seconds) out.add(time.format(HMS));
    }

    private static LocalDate parseDate(String code) {
        Matcher m = DATE.matcher(code);
        try {
            if (m.matches()) return LocalDate.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4)));
            if (code.length()==8 && code.charAt(0)!='0' && code.matches("[0-9]+"))
                return LocalDate.parse(code,DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeException invalid) { return null; }
        return null;
    }

    private static LocalTime parseTime(String code) {
        Matcher m = TIME.matcher(code);
        if (!m.matches()) return null;
        try { return LocalTime.of(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)),
                    m.group(3)==null ? 0 : Integer.parseInt(m.group(3))); }
        catch (DateTimeException invalid) { return null; }
    }

    // Nine-key initials are ambiguous. Only accept the unabridged digit paths.
    private static final String[] T9_CLOCK = {"riqi","shijian","xingqi","jintian","mingtian","houtian","zuotian","xianzai"};
    static boolean insertShortcuts(CandidateRow row, String input, String number, boolean nine, LocalDateTime now) {
        if (input.isEmpty()) {
            int at = 0;
            for (String suffix : suffixes(number)) row.insert(at++, CandidateRow.Kind.SHORTCUT, suffix);
            return at > 0;
        }
        String spelling = input.replace("'", "");
        if (nine) spelling = t9Clock(KeyGeometry.toT9(spelling));
        List<String> formats = clock(spelling, now);
        // Preserve the first choice and frequent two-initial words.
        boolean brief = spelling.length() == 2 || nine;
        int at = Math.min(row.size(), brief ? 3 : 1);
        for (int i = 0; i < Math.min(brief ? 1 : 2, formats.size()); i++)
            row.insert(at++, CandidateRow.Kind.SHORTCUT, formats.get(i));
        return !formats.isEmpty();
    }

    static String t9Clock(String digits) {
        for (String word : T9_CLOCK) {
            if (word.length()==digits.length() && KeyGeometry.toT9(word).equals(digits)) return word;
        }
        return "";
    }

    static List<String> clock(String code, LocalDateTime now) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        switch (code) {
            case "rq": case "riqi": case "jintian": case "jrrq": case "jinri":
                date(now.toLocalDate(),out); break;
            case "mingtian": date(now.toLocalDate().plusDays(1),out); break;
            case "houtian": date(now.toLocalDate().plusDays(2),out); break;
            case "zuotian": date(now.toLocalDate().minusDays(1),out); break;
            case "sj": case "shijian": case "xianzai": case "dqsj":
                time(now.toLocalTime(),false,out); break;
            case "xq": case "xingqi": case "zhouji": case "xingqiji":
                String day = weekday(now.toLocalDate());
                out.add(day); out.add("周"+day.charAt(2)); break;
            case "rqsj": case "riqishijian":
                out.add(now.toLocalDate()+" "+now.format(HM)); out.add(now.toLocalDate()+" "+now.format(HMS)); break;
            default: return Collections.emptyList();
        }
        return new ArrayList<>(out);
    }

    private static void shape(String code, ShapeIndex index, LinkedHashSet<String> out) {
        if (index != null) index.lookup(code,out);
        Matcher m = UNICODE.matcher(code);
        if (m.matches() && (code.startsWith("+") || code.startsWith("0x") || code.matches(".*[0-9].*"))) {
            int cp = Integer.parseInt(m.group(1),16);
            if (Character.isValidCodePoint(cp) && Character.isDefined(cp) && !Character.isISOControl(cp)
                    && !Character.isWhitespace(cp) && Character.getType(cp)!=Character.SURROGATE
                    && Character.getType(cp)!=Character.FORMAT && Character.getType(cp)!=Character.PRIVATE_USE)
                out.add(new String(Character.toChars(cp)));
        }
    }

    static List<String> values(String raw, ShapeIndex index, LocalDateTime now) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (raw.isEmpty() || raw.length()>DecimalExpression.MAX+1) return new ArrayList<>();
        String s = raw.substring(1);
        if (raw.charAt(0)=='u') {
            if (!s.isEmpty()) shape(s,index,out);
        } else if (raw.charAt(0)=='v') {
            LocalDate d = parseDate(s);
            LocalTime t = parseTime(s);
            if (s.isEmpty()) {
                out.add(now.format(HM));
                out.add(now.toLocalDate().toString());
            } else if (d!=null) date(d,out);
            else if (t!=null) time(t,s.indexOf(':')!=s.lastIndexOf(':'),out);
            else if (!DATE.matcher(s).matches()) {
                out.addAll(clock(s,now));
                DecimalExpression.Result answer = DecimalExpression.evaluate(s);
                if (answer!=null) {
                    out.add((answer.approximate ? "≈" : "")+answer.value);
                    out.add((s.endsWith("=") ? s.substring(0,s.length()-1) : s)+answer.answer());
                    if (!answer.approximate) number(answer.value,out);
                } else number(s,out);
            }
            if (!s.isEmpty() && (!out.isEmpty() || !Character.isLetter(s.charAt(0)))) out.add(s);
        }
        out.add(raw);
        return new ArrayList<>(out);
    }

    /** Plain numeric pad text is already committed. Offer suffixes only,
     * never delete existing editor contents to reformat an expression. */
    static List<String> suffixes(String s) {
        if (s.isEmpty() || s.length()>DecimalExpression.MAX) return Collections.emptyList();
        LocalDate d = parseDate(s);
        if (d!=null) return Collections.singletonList("（"+weekday(d)+"）");
        if (DATE.matcher(s).matches()) return Collections.emptyList();
        LocalTime t = parseTime(s);
        if (t!=null) return Collections.singletonList("（"+t.getHour()+"点"+t.getMinute()+"分"
                +(s.indexOf(':')==s.lastIndexOf(':') ? "" : t.getSecond()+"秒")+"）");
        DecimalExpression.Result v = DecimalExpression.evaluate(s);
        if (v==null) return Collections.emptyList();
        String answer=v.answer();
        if (s.endsWith("=") && !v.approximate) answer=v.value;
        return Collections.singletonList(answer);
    }
}
