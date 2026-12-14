package android.view.inputmethod;
public class InputConnection {
    public String fixed="",composing="";
    public boolean accepts=true;
    public int reads;
    public int deletes,deleteUps;
    public boolean quote;
    public String after="",selected="";
    public boolean commitText(CharSequence s,int position){if(!accepts)return false;fixed+=s;composing="";return true;}
    public void setComposingText(CharSequence s,int position){composing=s.toString();}
    public void finishComposingText(){fixed+=composing;composing="";}
    public CharSequence getTextBeforeCursor(int n,int flags){
        ++reads; String all=fixed+composing;
        return all.substring(Math.max(0,all.length()-n));
    }
    public void deleteSurroundingText(int n,int after){fixed=fixed.substring(0,Math.max(0,fixed.length()-n));}
    public CharSequence getTextAfterCursor(int n,int flags){reads++;return after==null?null:after.substring(0,Math.min(n,after.length()));}
    public CharSequence getSelectedText(int flags){reads++;return selected;}
    public void sendKeyEvent(android.view.KeyEvent k){
        if(k.type==android.view.KeyEvent.ACTION_UP && k.code==android.view.KeyEvent.KEYCODE_DEL) deleteUps++;
        if(k.type==android.view.KeyEvent.ACTION_DOWN && k.code==android.view.KeyEvent.KEYCODE_DEL) {
            deletes++;
            if(selected!=null && !selected.isEmpty())selected="";
            else if(!fixed.isEmpty()) fixed=fixed.substring(0,fixed.offsetByCodePoints(fixed.length(),-1));
            else if(after!=null && after.isEmpty()) quote=false;
        }
    }
    public void performEditorAction(int a){}
}
