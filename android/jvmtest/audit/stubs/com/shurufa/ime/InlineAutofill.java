package com.shurufa.ime;

import android.view.inputmethod.InlineSuggestionsRequest;
import android.view.inputmethod.InlineSuggestionsResponse;
import java.util.function.BooleanSupplier;

final class InlineAutofill {
    static boolean visible;
    static Runnable deliver, close;
    static InlineSuggestionsRequest request(android.content.Context context){return new InlineSuggestionsRequest();}
    static boolean empty(InlineSuggestionsResponse response){return response==null || response.empty;}
    static boolean show(FullHand host, KeyboardView keyboard, InlineSuggestionsResponse response,
                        BooleanSupplier valid, Runnable dismiss) {
        deliver=() -> { if (valid.getAsBoolean()) visible=true; };
        close=() -> { if (valid.getAsBoolean()) dismiss.run(); };
        return true;
    }
}
