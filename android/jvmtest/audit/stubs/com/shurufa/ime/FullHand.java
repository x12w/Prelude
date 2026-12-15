package com.shurufa.ime;
final class FullHand {
    private final KeyboardView kb;
    FullHand(android.inputmethodservice.InputMethodService ims, KeyboardView kb){this.kb=kb;}
    android.view.View root(){return kb;}
    interface Host { void dockFloating(); }
    void setHost(Host h){}
    void configured(boolean ready){kb.configured=ready;}
    void setFloating(boolean on){}
    boolean isFloating(){return false;}
    void applyAlpha(){}
    void refreshSize(){}
    void clearInline(){InlineAutofill.visible=false;}
    void update(boolean secure){}
    void insets(android.inputmethodservice.InputMethodService.Insets out){}
}
