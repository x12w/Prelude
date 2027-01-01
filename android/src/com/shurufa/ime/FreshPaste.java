package com.shurufa.ime;

import java.util.regex.Pattern;

/** A single, expiring plaintext offer scoped to one visible input window. */
final class FreshPaste {
    static final long LIFETIME = 120_000L;
    private static final int MAX_LENGTH = 32768;
    private static final Pattern SECRET = Pattern.compile(
            "验证码|驗證碼|动态码|動態碼|校验码|校驗碼|安全码|安全碼|密码|密碼|口令|私钥|助记词|"
            + "(?i)\\b(?:otp|totp|password|passcode|pin|cvv|verification code|one[- ]time code)\\b");
    final String text, preview;
    final long copied;
    final boolean verification;

    // Keep only the temporary code, never a copy of the message or its sender.
    private FreshPaste(long copied, String code) {
        text = code;
        this.copied = copied;
        verification = true;
        preview = code.length() + " 位验证码";
    }

    static FreshPaste verification(CharSequence raw, boolean hinted, long copied, long now, long after) {
        if (!recent(copied,now,after)) return null;
        String code = VerificationCode.extract(raw,hinted);
        return code==null ? null : new FreshPaste(copied,code);
    }

    private FreshPaste(String text, long copied) {
        verification = false;
        this.text = text;
        this.copied = copied;
        // Clip only the label. Never strip whitespace or chat-app control codes from the original.
        int end = Math.min(text.length(), 160);
        if (end < text.length() && Character.isHighSurrogate(text.charAt(end-1))) end--;
        String label = KeyboardLabels.clipPreview(text.substring(0,end)).replaceAll("[\\s\\p{Cf}&&[^\\u200d]]+", " ").trim();
        preview = shortNumber(text) ? "一段数字" : label;
    }

    static boolean recent(long copied, long now, long after) {
        return copied > 0 && copied > after && copied <= now && now-copied < LIFETIME;
    }

    // Short digit strings are ambiguous. Don't expose their value in the
    // toolbar or persist them, even when copied with spaces or a separator.
    static boolean shortNumber(String text) {
        int n = 0;
        for (int i = 0; i < text.length();) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (Character.isDigit(c)) {
                if (++n > 8) return false;
            } else if (!Character.isSpaceChar(c) && !Character.isWhitespace(c)
                    && c != '-' && c != '－' && Character.getType(c) != Character.FORMAT) return false;
        }
        return n >= 4;
    }

    static boolean secret(String text) {
        return SECRET.matcher(text).find() || VerificationCode.marked(text);
    }

    static FreshPaste from(CharSequence raw, long copied, long now, long after) {
        if (raw==null || raw.length()==0 || raw.length()>MAX_LENGTH || !recent(copied,now,after)) return null;
        String text=raw.toString();
        if (secret(text)) return null;
        FreshPaste item=new FreshPaste(text,copied);
        return item.preview.isEmpty() ? null : item;
    }
}
