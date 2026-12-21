package com.shurufa.ime;

/** One bounded slice from the current editor. Offsets are UTF-16, like InputConnection. */
final class FloatingText {
    static final int BEFORE=160, AFTER=80, SELECTION=80;
    final String text;
    final int start, end;
    // The displayed selection may be a single ellipsis. Keep both actual
    // endpoints instead of treating the visible text as the whole document.
    private final int left, right;

    private FloatingText(String text, int start, int end) {
        this(text,start,end,-1,-1);
    }

    private FloatingText(String text, int start, int end, int left, int right) {
        this.text=text;
        this.start=start;
        this.end=end;
        this.left=left;
        this.right=right;
    }

    FloatingText anchored(int first,int last) {
        return new FloatingText(text,start,end,Math.min(first,last),Math.max(first,last));
    }

    /** Translate a boundary in the rendered slice into an absolute editor
     * position. Nothing should move when the host supplied inconsistent data. */
    int editorOffset(int at) {
        int lo=Math.min(start,end), hi=Math.max(start,end);
        if (at<0 || at>text.length() || left<lo || right>Integer.MAX_VALUE-(text.length()-hi)) return -1;
        if (right-left!=hi-lo && !(hi==lo+1 && text.charAt(lo)=='…' && right>left)) return -1;
        if (at<=lo) return left-(lo-at);
        if (at>=hi) return right+(at-hi);
        return left+(at-lo);
    }

    static FloatingText surrounding(CharSequence text, int start, int end) {
        if (text==null || Math.min(start,end)<0 || Math.max(start,end)>text.length()) return null;
        int lo=Math.min(start,end), hi=Math.max(start,end);
        return parts(text.subSequence(Math.max(0,lo-BEFORE),lo),
                hi-lo>SELECTION ? "…" : text.subSequence(lo,hi),
                text.subSequence(hi,hi+Math.min(text.length()-hi,AFTER)), start>end);
    }

    static FloatingText parts(CharSequence before, CharSequence selected, CharSequence after, boolean reversed) {
        if (before==null && selected==null && after==null) return null;
        StringBuilder out=new StringBuilder();
        if (before!=null) append(out,before,Math.max(0,before.length()-BEFORE),before.length());
        int lo=out.length();
        if (selected!=null) {
            if (selected.length()>SELECTION) out.append('…');
            else append(out,selected,0,selected.length());
        }
        int hi=out.length();
        if (after!=null) append(out,after,0,Math.min(after.length(),AFTER));
        return new FloatingText(out.toString(),reversed ? hi : lo,reversed ? lo : hi);
    }

    // Strip spans, never retain the host Editable or split a supplementary character.
    private static void append(StringBuilder out, CharSequence value, int from, int to) {
        if (from<to && Character.isLowSurrogate(value.charAt(from))) from++;
        if (from<to && Character.isHighSurrogate(value.charAt(to-1))) to--;
        for (int i=from;i<to;i++) {
            char ch=value.charAt(i);
            if (ch=='\n' || ch=='\u2028' || ch=='\u2029') ch='↵';
            else if (ch=='\t' || ch=='\r') ch=' ';
            out.append(ch);
        }
    }

    boolean same(FloatingText other) {
        return other!=null && start==other.start && end==other.end && left==other.left
                && right==other.right && text.equals(other.text);
    }
}
