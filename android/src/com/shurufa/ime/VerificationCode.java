package com.shurufa.ime;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Purely local recognition. Never search a clipboard history or guess a random number in a text. */
final class VerificationCode {
    private static final String MARK =
            "(?:验证码|驗證碼|校验码|校驗碼|动态(?:码|口令|密码)|動態(?:碼|口令|密碼)|短信码|簡訊碼|"
            + "一次性(?:密码|口令|代码|代碼|密碼)|认证码|認證碼|登录码|登錄碼|登入碼|"
            + "(?<![a-z])(?:otp|totp|smsotpcode|(?:verification|validation|confirmation|login|security|sms|"
            + "sign[ -]?in|one[ -]?time)\\s*(?:code|password|passcode))(?![a-z]))";
    private static final String SEPARATORS = "[\\s:：,，。.!！【】\\[\\]（）()<>「」“”\"'‘’#\\-]{0,10}";
    private static final String TOKEN = "(?<![0-9a-z])([0-9]{2,4}[ -][0-9]{2,4}|[0-9a-z]{4,8})(?![0-9a-z])";
    private static final Pattern TAG = Pattern.compile(MARK, Pattern.CASE_INSENSITIVE);
    private static final Pattern AFTER = Pattern.compile(MARK + SEPARATORS
            + "(?:为|是|為|如下|is\\b)?" + SEPARATORS + TOKEN, Pattern.CASE_INSENSITIVE);
    private static final Pattern BEFORE = Pattern.compile(TOKEN + SEPARATORS
            + "(?:(?:为|為|是)(?:您|你)?的?(?:登录|登入|注册|支付|短信)?|"
            + "is\\s+(?:(?:your|the)\\s+)?(?:[a-z]{2,20}\\s+){0,2})?" + MARK, Pattern.CASE_INSENSITIVE);
    private static final Pattern SHORT = Pattern.compile("[0-9]{4,8}|[0-9]{2,4}[ -][0-9]{2,4}");
    private static final Pattern CODE_IS = Pattern.compile("(?i)\\byour\\s+(?:[a-z]{2,20}\\s+)?code\\s+is\\b");
    private static final Pattern HARD = Pattern.compile("密码|密碼|口令|私钥|私鑰|助记词|助記詞|安全码|安全碼|"
            + "(?i)password|passcode|\\b(?:pin|cvv|cvc)\\b|信用卡|银行卡|銀行卡");
    private static final Pattern UNSAFE_NEIGHBOUR = Pattern.compile(
            "[0-9][ .:/\\-]$|^[ .:/\\-][0-9]|(?:[?&=/#]|订单|单号|尾号|取件码|快递码|金额)[:：\\s]*$");
    private static final Pattern EXTRA = Pattern.compile("(?i)(?<![a-z0-9])(?=[a-z0-9]{0,7}[0-9])[a-z0-9]{4,8}(?![a-z0-9])");
    private static final Pattern YEAR_MONTH = Pattern.compile("(?:19|20)[0-9]{2}-(?:0[1-9]|1[012])");
    private static final Pattern DATE = Pattern.compile("(?:19|20)[0-9]{2}(?:0[1-9]|1[012])(?:0[1-9]|[12][0-9]|3[01])");

    static boolean marked(String text) { return TAG.matcher(text).find() || CODE_IS.matcher(text).find(); }

    static boolean protectedHint(String text) {
        return HARD.matcher(TAG.matcher(text).replaceAll(" ")).find();
    }

    private static String normalized(CharSequence raw) {
        StringBuilder out=new StringBuilder(raw.length());
        for (int i=0; i<raw.length(); i++) {
            char c=raw.charAt(i);
            if (c>='０' && c<='９') c=(char)('0'+c-'０');
            if (c=='－') c='-';
            if (c=='\u00a0' || c=='\u3000') c=' ';
            out.append(c);
        }
        return out.toString().trim();
    }

    static String extract(CharSequence raw, boolean codeField) {
        if (raw==null || raw.length()==0 || raw.length()>768) return null;
        String text=normalized(raw);
        if (codeField && SHORT.matcher(text).matches()) return validate(text);
        if (!marked(text)) return null;
        // English messages also use the short form "Your code is ...".
        text=CODE_IS.matcher(text).replaceAll(" verification code ");
        String answer=null;
        int start=-1, end=-1;
        for (Pattern pattern : new Pattern[]{AFTER,BEFORE}) {
            Matcher m=pattern.matcher(text);
            while (m.find()) {
                String value=validate(m.group(1));
                if (value==null) continue;
                int a=m.start(1), b=m.end(1);
                String left=text.substring(Math.max(0,a-12),a), right=text.substring(b,Math.min(text.length(),b+4));
                if (UNSAFE_NEIGHBOUR.matcher(left).find() || UNSAFE_NEIGHBOUR.matcher(right).lookingAt()) return null;
                if (answer!=null && !answer.equals(value)) return null;
                answer=value;
                start=a;
                end=b;
            }
        }
        if (answer==null) return null;
        Matcher other=EXTRA.matcher(text);
        while (other.find()) {
            if (other.start()>=start && other.end()<=end) continue;
            if (!answer.equals(other.group())) return null;
        }
        return answer;
    }

    private static String validate(String raw) {
        String code=raw.replace(" ","").replace("-","");
        if (code.length()<4 || code.length()>8 || DATE.matcher(code).matches() || YEAR_MONTH.matcher(raw).matches()) return null;
        int digits=0;
        for(int i=0; i<code.length(); i++) if (code.charAt(i)>='0' && code.charAt(i)<='9') digits++;
        return digits>=1 ? code : null;
    }

    private VerificationCode() { }
}
