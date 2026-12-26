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
        default void onCursorMove(int steps) { }
        default boolean voiceReady() { return false; }
        default boolean hasDraft() { return false; }
        default boolean canUndoDelete() { return false; }
        default boolean deletingSelection() { return false; }
        default DeletePreview.Source beginDeletePreview(boolean restore) { return null; }
    }
    public List<String> candidates=new ArrayList<>(),clips=new ArrayList<>();
    public String composing="";
    public boolean privacy,highlight;
    void expireDeletePreview() { }
    public List<String> hints = new ArrayList<>();
    public KeyboardView(android.content.Context c,Listener l){}
    void setHandCandidates(List<String> list,List<String> readings){setState("",list,readings,false);}
    public void setState(String s,List<String> list){composing=s;candidates=new ArrayList<>(list);}
    public void setState(String s,List<String> list,List<String> hints){setState(s,list);this.hints=hints==null?new ArrayList<>():new ArrayList<>(hints);}
    private boolean held;
    public int toolTransitions;
    public void setState(String s,List<String> list,List<String> hints,boolean waiting){
        boolean was=showingCandidatesNow();
        if (was && waiting && list.isEmpty() && (s.isEmpty() || !candidates.isEmpty())) { held=true; composing=s; return; }
        held=false;
        setState(s,list,hints);
        if(was && !showingCandidatesNow()) toolTransitions++;
    }
    public void setPrivacy(boolean active){privacy=active;}
    public int composeCursor=-1;
    public void setComposeCursor(int c){composeCursor=c;}
    public void setComposingOnly(String s){if(!secure && !composing.isEmpty() && composeCursor<0)composing=s;}
    boolean nativeMode,configured;
    String layout;
    public void setMode(String s){layout=s;}
    void switchTo(String target){setChinese(!target.equals("english")); if(nativeMode)setMode(target);}
    public void setShapeListener(Runnable r){}
    String codeOpen="";
    void setCodeOpen(String open){codeOpen=open;}
    boolean voice;
    int voiceState;
    String voiceText="";
    public void showVoice(String language){voice=true;voiceText="";}
    public boolean isVoice(){return voice;}
    void setVoice(int state,String text){voiceState=state;if(text!=null)voiceText=text;}
    void setVoiceLevel(float level){}
    public void showQuick(List<String> l){}
    public boolean isQuick(){return false;}
    boolean expressions;
    List<String> emojiRecent, faceRecent;
    public void setRecentEmoji(List<String> r){emojiRecent=r==null?null:new java.util.ArrayList<>(r);}
    public void setRecentKaomoji(List<String> r){faceRecent=r==null?null:new java.util.ArrayList<>(r);}
    public void showEmoji(){expressions=true;}
    public boolean isEmoji(){return expressions;}
    public boolean isFullHand(){return false;}
    public boolean canSplit(){return false;}
    public boolean useSplit(){return false;}
    public boolean splitMovable(){return false;}
    void reloadSplit() {}
    void syncSplitSource() {}
    public void announceForAccessibility(CharSequence text){}
    void rememberSwitchKey(){}
    void clearSwitchKey(){}
    private final ShiftState capitals = new ShiftState();
    public void setChinese(boolean b){nativeMode=b;capitals.reset();}
    public void setHighlightFirst(boolean b){highlight=b;}
    public void setT9Syllables(List<String> l){}
    public void showClipboard(List<String> l){clips=new ArrayList<>(l);}
    public void setFeedback(int n,int m,boolean b){}
    public void hidePanel(){voice=false;more=false;numeric=false;expressions=false;moreHints=null;}
    List<String> moreHints;
    void showHandMore(List<String> labels, List<String> readings) {
        showMore(Collections.singletonList("手写"),Collections.singletonList(labels),0,true,false);
        moreHints=readings;
    }
    void showShapeMore() {
        showMore(Collections.singletonList("全部"),Collections.singletonList(candidates),0,true,false);
        moreHints=hints.isEmpty() ? null : hints;
    }
    public boolean showingCandidatesNow(){return held || !candidates.isEmpty() || !composing.isEmpty();}
    public boolean holding(){return held;}
    public void showToolsNow(){if(held){held=false;toolTransitions++;composing="";candidates=new ArrayList<>();hints=new ArrayList<>();}}
    boolean hideKey = true;
    void setShowHideKey(boolean b) { hideKey=b; }
    public void reloadKeys() { }
    void cancelTouch() { }
    public void reloadLayout() { }
    public void reloadTheme() { }
    public boolean numeric;
    public String utility="";
    public void setUtility(String m){utility=m;}
    public void showNumbers(){numeric=true;}
    public void showSymbols(){numeric=false;}
    public void showModes(){}
    final List<float[]> strokes=new ArrayList<>();
    public List<float[]> inkStrokes(){return strokes;}
    void setInk(List<float[]> ink){strokes.clear();strokes.addAll(ink);}
    public void clearInk(){strokes.clear();}
    public void toggleShift(){capitals.tap();}
    public boolean undoStroke(){return false;}
    public boolean isClipboard(){return false;}
    FreshPaste paste;
    void setPaste(FreshPaste item){paste=item;}
    public void setClipOff(boolean b){}
    public List<List<String>> groups=new ArrayList<>();
    public List<String> groupLabels = new ArrayList<>();
    public boolean more, browsing, loading;
    public int resets, selected;
    public void showMore(List<String> l, List<List<String>> i, int s, boolean reset, boolean waiting){
        if(reset){ resets++; browsing=false; }
        groupLabels=l;groups=i;selected=s;more=true;loading=waiting;
    }
    public void waitForMore(){loading=true;}
    public boolean browsingMore(){return browsing;}
    public boolean isMore(){return more;}
    public boolean isModes(){return false;}
    public boolean isSymbols(){return false;}
    public boolean isShift(){return capitals.upper();}
    public void consumeShift(){capitals.consume();}
    public void setShift(boolean b){capitals.automatic(b);}
    public boolean isCapsLock(){return capitals.locked();}
    public void setSecure(boolean b){secure=b;held=false;composing="";candidates.clear();hints.clear();}
    public boolean secure;
}
