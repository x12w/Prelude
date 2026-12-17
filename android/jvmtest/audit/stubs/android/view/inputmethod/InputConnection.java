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
    public boolean extract=true, acceptsDelete=true, ignoreDelete;
    public ExtractedText getExtractedText(ExtractedTextRequest r,int flags) {
        reads++;
        if(!extract || after==null)return null;
        ExtractedText out=new ExtractedText();
        String left=fixed+composing, middle=selected==null?"":selected;
        out.text=left+middle+after; out.selectionStart=left.length();out.selectionEnd=left.length()+middle.length();
        return out;
    }
    public boolean performContextMenuAction(int action){
        if(action!=android.R.id.selectAll || after==null)return false;
        return setSelection(0,fixed.length()+composing.length()+(selected==null?0:selected.length())+after.length());
    }
    public boolean setSelection(int a,int b){
        if(!permitsSelection || after==null)return false;
        String text=fixed+composing+(selected==null?"":selected)+after;
        if(a<0 || a>text.length() || b<0 || b>text.length())return false;
        fixed=text.substring(0,Math.min(a,b));after=text.substring(Math.max(a,b));
        selected=text.substring(Math.min(a,b),Math.max(a,b));composing="";
        return true;
    }
    public void setComposingText(CharSequence s,int position){composing=s.toString();}
    public void finishComposingText(){fixed+=composing;composing="";}
    public CharSequence getTextBeforeCursor(int n,int flags){
        ++reads; String all=fixed+composing;
        return all.substring(Math.max(0,all.length()-n));
    }
    public boolean deleteSurroundingText(int n,int right){
        if (!acceptsDelete)return false;
        if (ignoreDelete)return true;
        fixed=fixed.substring(0,Math.max(0,fixed.length()-n));
        if(after!=null)after=after.substring(Math.min(right,after.length()));
        return true;
    }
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
            if (!acceptsDelete || ignoreDelete)return acceptsDelete;
            if(selected!=null && !selected.isEmpty())selected="";
            else if(!fixed.isEmpty()) fixed=fixed.substring(0,fixed.offsetByCodePoints(fixed.length(),-1));
            else if(after!=null && after.isEmpty()) quote=false;
        }
        return true;
    }
    public void performEditorAction(int a){}
}
