package android.inputmethodservice;
import android.view.inputmethod.*;
public class InputMethodService extends android.content.Context {
    public InputConnection editor;
    public EditorInfo info;
    public void onCreate(){}
    public android.view.View onCreateInputView(){return null;}
    public void onWindowShown(){}
    public void onWindowHidden(){}
    public void onStartInput(EditorInfo info,boolean restart){this.info=info;}
    public void onFinishInputView(boolean finishing){}
    public InlineSuggestionsRequest onCreateInlineSuggestionsRequest(android.os.Bundle extras){return null;}
    public boolean onInlineSuggestionsResponse(InlineSuggestionsResponse response){return false;}
    public void onStartInputView(EditorInfo info,boolean restart){this.info=info;}
    public void onFinishInput(){}
    public void onUpdateSelection(int a,int b,int c,int d,int e,int f){}
    // InputMethodService.doFinishInput may run inside the framework's onDestroy.
    public static final int TRIM_MEMORY_RUNNING_LOW=10;
    public void onTrimMemory(int level) { }
    public void onDestroy(){if (editor!=null) onFinishInput();}
    public static class Insets { public int contentTopInsets, visibleTopInsets, touchableInsets; public static final int TOUCHABLE_INSETS_FRAME=0; }
    public void onComputeInsets(Insets out){}
    public boolean onEvaluateFullscreenMode(){return false;}
    public void updateFullscreenMode(){}
    public void onConfigurationChanged(android.content.res.Configuration c){}
    public void sendDownUpKeyEvents(int key) {
        if (editor==null) return;
        editor.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN,key));
        editor.sendKeyEvent(new android.view.KeyEvent(android.view.KeyEvent.ACTION_UP,key));
    }
    public void requestHideSelf(int flags){}
    public InputConnection getCurrentInputConnection(){return editor;}
    public EditorInfo getCurrentInputEditorInfo(){return info;}
}
