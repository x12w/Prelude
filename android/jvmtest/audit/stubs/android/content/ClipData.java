package android.content;
public class ClipData {
    public final String text;
    public final boolean sensitive;
    public long copied;
    public ClipData(String text,boolean sensitive){this.text=text;this.sensitive=sensitive;}
    public int getItemCount(){return 1;}
    public ClipData getItemAt(int i){return this;}
    public CharSequence getText(){return text;}
    public Object getUri(){return null;}
    public Object getIntent(){return null;}
    public CharSequence coerceToText(Context c){return text;}
    public Desc getDescription(){return new Desc();}
    public class Desc { public long getTimestamp(){return copied;} public Extras getExtras(){return new Extras();} }
    public class Extras { public boolean getBoolean(String k,boolean d){return k.equals("android.content.extra.IS_SENSITIVE")?sensitive:d;} }
}
