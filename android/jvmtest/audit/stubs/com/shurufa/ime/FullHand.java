package com.shurufa.ime;
final class FullHand {
    private final KeyboardView kb;
    FullHand(android.inputmethodservice.InputMethodService ims, KeyboardView kb){this.kb=kb;}
    android.view.View root(){return kb;}
    void update(boolean secure){}
    void insets(android.inputmethodservice.InputMethodService.Insets out){}
}
