package android.view.inputmethod;
public class EditorInfo {
    public static final int IME_MASK_ACTION=255,IME_ACTION_NONE=1,IME_ACTION_UNSPECIFIED=0,IME_FLAG_NO_ENTER_ACTION=0x40000000;
    public int inputType,imeOptions;
    public int initialSelStart,initialSelEnd;
    public String packageName="test.editor";
    public CharSequence hintText;
}
