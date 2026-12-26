package com.shurufa.ime;

import android.content.Context;

/** Voice packages are separate downloads. A provider is registered by the decoder that can run
 * them. Without one, the voice keyboard says so and never asks for the microphone. */
final class SpeechModels {
    interface Provider {
        /** Cheap, and safe on the main thread. */
        boolean installed(Context context,String language);
        /** Runs on the recognition thread. */
        SpeechEngine open(Context context,String language) throws Exception;
    }

    static volatile Provider provider;

    static boolean installed(Context context,String language) {
        Provider p=provider;
        return p!=null && p.installed(context,language);
    }

    static SpeechEngine open(Context context,String language) throws Exception {
        Provider p=provider;
        return p==null ? null : p.open(context,language);
    }

    /** Is there a model for at least one language of the app? */
    static boolean any(Context context) {
        if (provider==null) return false;
        for (String code:LANGUAGES) if (installed(context,code)) return true;
        return false;
    }

    static final String[] LANGUAGES={"zh","en","ja","ko","es","fr","de","pt","ru"};

    private SpeechModels() { }
}
