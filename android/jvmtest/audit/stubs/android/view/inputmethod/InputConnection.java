package android.view.inputmethod;
public class InputConnection {
    public String fixed="",composing="";
    public boolean accepts=true;
    public int reads;
    public int deletes,deleteUps;
    public boolean quote;
    public String after="",selected="";
    private int composingCaret=-1;
    private int caret() { return composingCaret<0 ? composing.length() : Math.min(composing.length(),composingCaret); }
    private String beforeCaret() { return fixed+composing.substring(0,caret()); }
    private String afterCaret() { return composing.substring(caret())+after; }
    public boolean snapshot=true, permitsSelection=true, acceptsClose=true, unknownOffset;
    public int batch, batches, arrows;
    public boolean beginBatchEdit(){batch++;batches++;return true;}
    public boolean endBatchEdit(){batch--;return true;}
    public boolean commitText(CharSequence s,int position){
        if(!accepts || position==0 && !acceptsClose)return false;
        if(position==0) after=s.toString()+(after==null?"":after);
        else fixed+=s;
        composing="";selected="";composingCaret=-1;
        return true;
    }
    public SurroundingText getSurroundingText(int left,int right,int flags){
        reads++;
        if(!snapshot || after==null)return null;
        String chosen=selected==null?"":selected, prefix=beforeCaret(), suffix=afterCaret();
        int start=Math.max(0,prefix.length()-left);
        String s=prefix.substring(start)+chosen+suffix.substring(0,Math.min(right,suffix.length()));
        return new SurroundingText(s,prefix.length()-start,prefix.length()-start+chosen.length(),unknownOffset?-1:start);
    }
    public boolean extract=true, acceptsDelete=true, ignoreDelete;
    public ExtractedText getExtractedText(ExtractedTextRequest r,int flags) {
        reads++;
        if(!extract || after==null)return null;
        ExtractedText out=new ExtractedText();
        String left=beforeCaret(), middle=selected==null?"":selected;
        out.text=left+middle+afterCaret(); out.selectionStart=left.length();out.selectionEnd=left.length()+middle.length();
        return out;
    }
    public boolean performContextMenuAction(int action){
        if(action!=android.R.id.selectAll || after==null)return false;
        return setSelection(0,fixed.length()+composing.length()+(selected==null?0:selected.length())+after.length());
    }
    public boolean setSelection(int a,int b){
        if(!permitsSelection || after==null)return false;
        if(a==b && !composing.isEmpty() && a>=fixed.length() && a<=fixed.length()+composing.length()){
            composingCaret=a-fixed.length();
            return true;
        }
        String text=fixed+composing+(selected==null?"":selected)+after;
        if(a<0 || a>text.length() || b<0 || b>text.length())return false;
        fixed=text.substring(0,Math.min(a,b));after=text.substring(Math.max(a,b));
        selected=text.substring(Math.min(a,b),Math.max(a,b));composing="";composingCaret=-1;
        return true;
    }
    public boolean setComposingText(CharSequence s,int position){composing=s.toString();selected="";composingCaret=-1;return true;}
    public boolean finishComposingText(){
        if(!composing.isEmpty()) { after=afterCaret();fixed=beforeCaret(); }
        composing="";composingCaret=-1;return true;
    }
    public boolean setComposingRegion(int start,int end) {
        int at=beforeCaret().length();
        if(!setSelection(start,end))return false;
        composing=selected;selected="";
        composingCaret=at>=start && at<end?at-start:-1;
        return true;
    }
    public CharSequence getTextBeforeCursor(int n,int flags){
        ++reads; String all=beforeCaret();
        return all.substring(Math.max(0,all.length()-n));
    }
    public boolean deleteSurroundingText(int n,int right){
        if (!acceptsDelete)return false;
        if (ignoreDelete)return true;
        fixed=fixed.substring(0,Math.max(0,fixed.length()-n));
        if(after!=null)after=after.substring(Math.min(right,after.length()));
        return true;
    }
    public CharSequence getTextAfterCursor(int n,int flags){reads++;return after==null?null:afterCaret().substring(0,Math.min(n,afterCaret().length()));}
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
