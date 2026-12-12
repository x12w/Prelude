package android.inputmethodservice;
import android.view.inputmethod.*;
public class InputMethodService extends android.content.Context {
    public InputConnection editor;
    public EditorInfo info;
    public void onCreate(){}
    public android.view.View onCreateInputView(){return null;}
    public void onStartInputView(EditorInfo info,boolean restart){this.info=info;}
    public void onFinishInput(){}
    public void onUpdateSelection(int a,int b,int c,int d,int e,int f){}
    public void onDestroy(){}
    public void requestHideSelf(int flags){}
    public InputConnection getCurrentInputConnection(){return editor;}
    public EditorInfo getCurrentInputEditorInfo(){return info;}
}
