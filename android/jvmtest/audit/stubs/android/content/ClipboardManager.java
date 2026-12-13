package android.content;
public class ClipboardManager {
    public interface OnPrimaryClipChangedListener {void onPrimaryClipChanged();}
    private OnPrimaryClipChangedListener listener;
    public ClipData sample;
    public ClipData.Desc getPrimaryClipDescription(){return sample==null?null:sample.getDescription();}
    public ClipData getPrimaryClip(){return sample;}
    public void addPrimaryClipChangedListener(OnPrimaryClipChangedListener l){listener=l;}
    public void removePrimaryClipChangedListener(OnPrimaryClipChangedListener l){listener=null;}
    public void simulate(ClipData d){sample=d;listener.onPrimaryClipChanged();}
}
