package android.view;
public class KeyEvent {
    public static final int ACTION_DOWN=0,ACTION_UP=1,KEYCODE_DEL=67,KEYCODE_ENTER=66;
    public final int type,code;
    public KeyEvent(int type,int code){this.type=type;this.code=code;}
}
