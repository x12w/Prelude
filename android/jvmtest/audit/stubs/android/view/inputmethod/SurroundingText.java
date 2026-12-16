package android.view.inputmethod;
public final class SurroundingText {
    private final String text;
    private final int start,end,offset;
    public SurroundingText(String text,int start,int end,int offset){
        this.text=text;this.start=start;this.end=end;this.offset=offset;
    }
    public CharSequence getText(){return text;}
    public int getSelectionStart(){return start;}
    public int getSelectionEnd(){return end;}
    public int getOffset(){return offset;}
}
