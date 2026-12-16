package android.view.inputmethod;
public class InputConnection {
    public String fixed="",composing="";
    public boolean accepts=true;
    public int reads;
    public int deletes,deleteUps;
    public boolean quote;
    public String after="",selected="";
    public boolean snapshot=true, permitsSelection=true, acceptsClose=true, unknownOffset;
    public int batch, batches, arrows;
    public boolean beginBatchEdit(){batch++;batches++;return true;}
    public boolean endBatchEdit(){batch--;return true;}
    public boolean commitText(CharSequence s,int position){
        if(!accepts || position==0 && !acceptsClose)return false;
        if(position==0) after=s.toString()+(after==null?"":after);
        else fixed+=s;
        composing="";selected="";
        return true;
    }
    public SurroundingText getSurroundingText(int left,int right,int flags){
        reads++;
        if(!snapshot || after==null)return null;
        String chosen=selected==null?"":selected, prefix=fixed+composing;
        int start=Math.max(0,prefix.length()-left);
        String s=prefix.substring(start)+chosen+after.substring(0,Math.min(right,after.length()));
        return new SurroundingText(s,prefix.length()-start,prefix.length()-start+chosen.length(),unknownOffset?-1:start);
    }
    public boolean setSelection(int a,int b){
        if(!permitsSelection || a!=b || after==null)return false;
        String text=fixed+composing+(selected==null?"":selected)+after;
        if(a<0 || a>text.length())return false;
        fixed=text.substring(0,a);after=text.substring(a);selected="";composing="";
        return true;
    }
    public void setComposingText(CharSequence s,int position){composing=s.toString();}
    public void finishComposingText(){fixed+=composing;composing="";}
    public CharSequence getTextBeforeCursor(int n,int flags){
        ++reads; String all=fixed+composing;
        return all.substring(Math.max(0,all.length()-n));
    }
    public void deleteSurroundingText(int n,int after){fixed=fixed.substring(0,Math.max(0,fixed.length()-n));}
    public CharSequence getTextAfterCursor(int n,int flags){reads++;return after==null?null:after.substring(0,Math.min(n,after.length()));}
    public CharSequence getSelectedText(int flags){reads++;return selected;}
    public boolean sendKeyEvent(android.view.KeyEvent k){
        if(k.type==android.view.KeyEvent.ACTION_DOWN && (k.code==android.view.KeyEvent.KEYCODE_DPAD_LEFT
                || k.code==android.view.KeyEvent.KEYCODE_DPAD_RIGHT)){
            arrows++;
            if(after!=null){
                if(k.code==android.view.KeyEvent.KEYCODE_DPAD_LEFT && fixed.length()>0){
                    int i=fixed.offsetByCodePoints(fixed.length(),-1);
                    after=fixed.substring(i)+after;fixed=fixed.substring(0,i);
                } else if(k.code==android.view.KeyEvent.KEYCODE_DPAD_RIGHT && after.length()>0){
                    int i=after.offsetByCodePoints(0,1);
                    fixed+=after.substring(0,i);after=after.substring(i);
                }
            }
        }
        if(k.type==android.view.KeyEvent.ACTION_UP && k.code==android.view.KeyEvent.KEYCODE_DEL) deleteUps++;
        if(k.type==android.view.KeyEvent.ACTION_DOWN && k.code==android.view.KeyEvent.KEYCODE_DEL) {
            deletes++;
            if(selected!=null && !selected.isEmpty())selected="";
            else if(!fixed.isEmpty()) fixed=fixed.substring(0,fixed.offsetByCodePoints(fixed.length(),-1));
            else if(after!=null && after.isEmpty()) quote=false;
        }
        return true;
    }
    public void performEditorAction(int a){}
}
