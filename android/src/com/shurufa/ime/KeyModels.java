package com.shurufa.ime;

import android.content.Context;
import java.io.IOException;
import java.io.InputStream;

/** Process-wide next-key predictors. Only the serial decoder replaces
 * sessions. Settings and the keyboard read the same availability flags. */
final class KeyModels {
    private static volatile KeyPredictor bundled;
    private static volatile boolean enabled;
    private static volatile English english=new English("",null);

    private static final class English {
        final String revision;
        final KeyPredictor model;
        English(String revision,KeyPredictor model) { this.revision=revision; this.model=model; }
    }

    private KeyModels() {}

    static boolean matches(String revision,boolean separate) {
        English current=english;
        return current.revision.equals(revision) && (current.model!=null)==separate;
    }

    static KeyPredictor downloaded() { return english.model; }
    static KeyPredictor select(boolean useEnglish) {
        KeyPredictor local=useEnglish ? downloaded() : null;
        return local!=null ? local : bundled;
    }

    static String status(boolean useEnglish) {
        if (!enabled) return "首次打开键盘时加载";
        KeyPredictor keys=select(useEnglish);
        return keys!=null && keys.available() ? "本机运行" : "模型不可用，使用基础判定";
    }

    static void replaceEnglish(KeyPredictor next,String revision) {
        KeyPredictor old=downloaded();
        english=new English(revision,next);
        if (old!=null && old!=next) old.close();
    }

    static void prepare(Context context,int before,int requested) {
        if ((requested & InputChoices.KEY_MODEL)==0) {
            enabled=false;
            KeyPredictor old=bundled;
            bundled=null;
            if (old!=null) old.close();
            return;
        }
        KeyPredictor model=bundled;
        boolean fresh=model==null;
        if (fresh) {
            try { model=new KeyPredictor(ModelAssets.bytes(context,"keys.onnx")); }
            catch (Exception | LinkageError unavailable) { enabled=true; return; }
        }
        if (fresh || before<0 || ((before^requested) & InputChoices.ZH)!=0) {
            try (InputStream data=(requested & InputChoices.ZH)==0 ? null
                    : context.getAssets().open("daily-initials.bin")) {
                model.loadInitials(data);
            } catch (IOException ignored) { } // The independent neural prior remains usable.
        }
        bundled=model;
        enabled=true;
    }
}
