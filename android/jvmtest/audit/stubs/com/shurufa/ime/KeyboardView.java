package com.shurufa.ime;
import java.util.*;
public class KeyboardView extends android.view.View {
    public interface Listener {
        void onKey(String code);
        void onCandidate(int index);
        void onTool(String tool);
        void onClip(int index);
        void onStrokes(List<float[]> strokes,float side);
        float[] keyPrior();
        void onComposeTap(int index);
    }
    public List<String> candidates=new ArrayList<>(),clips=new ArrayList<>();
    public String composing="";
    public boolean privacy,highlight;
    public List<String> hints = new ArrayList<>();
    public KeyboardView(android.content.Context c,Listener l){}
    public void setState(String s,List<String> list){composing=s;candidates=new ArrayList<>(list);}
    public void setState(String s,List<String> list,List<String> hints){setState(s,list);this.hints=hints==null?new ArrayList<>():new ArrayList<>(hints);}
    public void setPrivacy(boolean active){privacy=active;}
    public int composeCursor=-1;
    public void setComposeCursor(int c){composeCursor=c;}
    public void setComposingOnly(String s){if(!secure && !composing.isEmpty() && composeCursor<0)composing=s;}
    public void setMode(String s){}
    public void setShapeListener(Runnable r){}
    public void showQuick(List<String> l){}
    public boolean isQuick(){return false;}
    public void setRecentEmoji(List<String> r){}
    public void showEmoji(){}
    public boolean isEmoji(){return false;}
    public boolean isFullHand(){return false;}
    public void setChinese(boolean b){}
    public void setHighlightFirst(boolean b){highlight=b;}
    public void setT9Syllables(List<String> l){}
    public void showClipboard(List<String> l){clips=new ArrayList<>(l);}
    public void setFeedback(int n,int m,boolean b){}
    public void hidePanel(){}
    public boolean showingCandidatesNow(){return !candidates.isEmpty();}
    public void holdCandidates(){composing="";}
    public void showToolsNow(){}
    public void extendHold(long ms){}
    public void reloadKeys() { }
    public void reloadTheme() { }
    public void showSymbols(){}
    public void showModes(){}
    public void clearInk(){}
    public void toggleShift(){}
    public boolean undoStroke(){return false;}
    public boolean isClipboard(){return false;}
    public void setClipOff(boolean b){}
    public void showMore(List<String> l, List<List<String>> i, int s){}
    public boolean isMore(){return false;}
    public boolean isModes(){return false;}
    public boolean isSymbols(){return false;}
    public boolean isShift(){return false;}
    public void consumeShift(){}
    public void setShift(boolean b){}
    public boolean isCapsLock(){return false;}
    public void setSecure(boolean b){secure=b;}
    public boolean secure;
}
