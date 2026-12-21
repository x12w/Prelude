package com.shurufa.ime;
final class FullHand {
    private final KeyboardView kb;
    FullHand(android.inputmethodservice.InputMethodService ims, KeyboardView kb){this.kb=kb;}
    android.view.View root(){return kb;}
    interface Host { void dockFloating(); }
    void setHost(Host h){}
    void configured(boolean ready){kb.configured=ready;}
    private boolean floating;
    android.view.inputmethod.InputConnection preview;
    void setFloating(boolean on){floating=on;}
    boolean isFloating(){return floating;}
    void showPreview(android.view.inputmethod.InputConnection editor,int start,int end){preview=editor;}
    void previewEdit(){}
    void previewSelection(int start,int end){}
    void previewTheme(){}
    void applyAlpha(){}
    void refreshSize(){}
    void clearInline(){InlineAutofill.visible=false;}
    void update(boolean secure){}
    void insets(android.inputmethodservice.InputMethodService.Insets out){}
}
