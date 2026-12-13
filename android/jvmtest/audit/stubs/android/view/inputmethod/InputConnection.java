package android.view.inputmethod;
public class InputConnection {
    public String fixed="",composing="";
    public boolean accepts=true;
    public int reads;
    public boolean commitText(CharSequence s,int position){if(!accepts)return false;fixed+=s;composing="";return true;}
    public void setComposingText(CharSequence s,int position){composing=s.toString();}
    public void finishComposingText(){fixed+=composing;composing="";}
    public CharSequence getTextBeforeCursor(int n,int flags){
        ++reads; String all=fixed+composing;
        return all.substring(Math.max(0,all.length()-n));
    }
    public void deleteSurroundingText(int n,int after){fixed=fixed.substring(0,Math.max(0,fixed.length()-n));}
    public void sendKeyEvent(android.view.KeyEvent k){}
    public void performEditorAction(int a){}
}
