package android.content;
public class Intent {
    public static final int FLAG_ACTIVITY_NEW_TASK=0x10000000,FLAG_ACTIVITY_CLEAR_TOP=0x4000000;
    public Intent(Context ctx,Class<?> cls){}
    public void addFlags(int flags){}
    public Intent putExtra(String k,int v){return this;}
    public Intent putExtra(String k,String v){return this;}
}
