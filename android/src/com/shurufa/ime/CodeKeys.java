package com.shurufa.ime;

/**
 * Keyboards whose keys are not pinyin letters but whose result is: double pinyin and bopomofo.
 *
 * The pinyin input string stays the only state, so candidates, learning, undo and the output queue
 * work exactly as on the full keyboard. Each syllable is one segment. A trailing apostrophe means
 * that the last syllable is closed; without it the next key may still continue that syllable.
 */
abstract class CodeKeys {
    /** One edit. caret is a position in text, always on a segment boundary or at an open segment's end. */
    static final class Edit {
        final String text;
        final int caret;
        Edit(String text,int caret) { this.text=text; this.caret=caret; }
    }

    static boolean coded(String mode) { return "double".equals(mode) || "zhuyin".equals(mode); }

    static CodeKeys of(String mode,android.content.SharedPreferences prefs) {
        if ("double".equals(mode)) return DoublePinyin.get(DoublePinyin.selected(prefs));
        return "zhuyin".equals(mode) ? Bopomofo.KEYS : null;
    }

    /** The text that unresolved keys turn into when no candidate is taken. */
    static String literal(String mode,String input) {
        if ("stroke".equals(mode)) return StrokeTable.faces(input);
        return ("zhuyin".equals(mode) ? Bopomofo.KEYS.show(input) : input).replace("'","");
    }

    /** Recover physical keys at a composition boundary, including a T9 lock. */
    static String original(String mode, String input) {
        if ("t9".equals(mode)) return KeyGeometry.toT9(input.replace("'", ""));
        return coded(mode) || "stroke".equals(mode) ? literal(mode, input) : input;
    }

    /** The decoder treats a final separator as a request to match nothing beyond it and ranks whole
     * words lower. The mark only matters to the next key, so leave it out of a query. */
    static String query(String mode,String input) {
        if (coded(mode) && input.endsWith("'")) input=input.substring(0,input.length()-1);
        return "zhuyin".equals(mode) ? Bopomofo.reading(input) : input;
    }

    abstract boolean accepts(String key);
    /** @return the segments that replace an open segment ("" when there is none). null ignores the key. */
    protected abstract String extend(String open,String key);
    /** A trailing separator can be an explicit final key. An internal one may be automatic. */
    protected abstract String shorten(String segment,boolean separated,boolean atEnd);
    /** Whether a key may still continue this segment when the caret stands right behind it. */
    protected boolean openable(String segment) { return true; }
    /** What the input line shows for one segment. */
    protected String face(String segment) { return segment; }

    final Edit type(String text,int caret,String key) {
        int at=snap(text,caret);
        String left=text.substring(0,at), right=text.substring(at);
        int start=left.lastIndexOf('\'')+1;
        if (start<left.length() && !openable(left.substring(start))) { left+="'"; start=left.length(); }
        String next=extend(left.substring(start),key);
        if (next==null) return new Edit(text,at);
        return join(left.substring(0,start)+next,right);
    }

    final Edit erase(String text,int caret) {
        int at=snap(text,caret);
        if (at==0) return new Edit(text,0);
        String left=text.substring(0,at), right=text.substring(at);
        boolean closed=left.endsWith("'");
        if (closed) left=left.substring(0,left.length()-1);
        int start=left.lastIndexOf('\'')+1;
        String segment=left.substring(start);
        String rest=shorten(segment,closed,right.isEmpty());
        left=left.substring(0,start);
        // Only a deletion at the end reopens the previous syllable. In the
        // middle, keep its boundary so a replacement cannot merge into it.
        if (rest.isEmpty() && (right.isEmpty() || right.equals("'"))) left=reopen(left);
        return join(left+rest,right);
    }

    /** After a whole segment has gone, the one before it ends the text again. */
    protected String reopen(String left) {
        if (!left.endsWith("'")) return left;
        String previous=left.substring(left.lastIndexOf('\'',left.length()-2)+1,left.length()-1);
        return Syllables.ALL.contains(previous) ? left : left.substring(0,left.length()-1);
    }

    private static Edit join(String left,String right) {
        while (right.startsWith("'")) right=right.substring(1);
        if (left.isEmpty()) return new Edit(right,0);
        if (right.isEmpty()) return new Edit(left,left.length());
        return new Edit(left+(left.endsWith("'") ? "" : "'")+right,left.length());
    }

    /** A caret inside a syllable has no meaning in key codes. Move it to the nearer edge. */
    static int snap(String text,int caret) {
        if (caret<0 || caret>=text.length()) return text.length();
        int start=caret==0 ? 0 : text.lastIndexOf('\'',caret-1)+1;
        int end=text.indexOf('\'',caret);
        end=end<0 ? text.length() : end;
        return start==caret || caret-start<end-caret ? start : end;
    }

    /** One caret step is one syllable. */
    static int step(String text,int caret,int count) {
        int at=snap(text,caret);
        for (;count<0 && at>0;count++) {
            if (text.charAt(at-1)=='\'') at--;
            at=text.lastIndexOf('\'',at-1)+1;
        }
        for (;count>0 && at<text.length();count--) {
            if (text.charAt(at)=='\'') at++;
            int end=text.indexOf('\'',at);
            if (end<0 || end==text.length()-1) return text.length();
            // A completed a/e/o looks identical to the first key of a
            // double-pinyin pair. Land after its closing mark from either
            // direction. An edit still leaves the open key before the mark.
            at=end==at+1 && "aoe".indexOf(text.charAt(at))>=0 ? end+1 : end;
        }
        return at;
    }

    final String show(String text) {
        StringBuilder out=new StringBuilder();
        for (String segment:text.split("'")) {
            if (out.length()>0) out.append('\'');
            out.append(face(segment));
        }
        return out.toString();
    }

    /** Position of an input caret on the shown line, and back. */
    final int shown(String text,int caret) { return show(text.substring(0,snap(text,caret))).length(); }

    final int input(String text,int shown) {
        int best=0, distance=Integer.MAX_VALUE;
        for (int at=0;;at=step(text,at,1)) {
            int d=Math.abs(shown(text,at)-shown);
            if (d<distance) { distance=d; best=at; }
            if (at>=text.length()) return best;
        }
    }

    /** Follow the segment that type() will extend, including one in the middle of the draft. */
    final String openAt(String text,int caret) {
        int at=snap(text,caret);
        String segment=text.substring(text.lastIndexOf('\'',at-1)+1,at);
        return openable(segment) ? segment : "";
    }
}
