package com.shurufa.ime;

import android.content.ClipData;
import android.content.ClipboardManager;
import java.io.File;
import java.util.Arrays;
import static android.text.InputType.TYPE_CLASS_TEXT;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

final class FreshPasteTests {
    private static ClipData copy(String text,boolean sensitive,long age) {
        ClipData item=new ClipData(text,sensitive);
        item.copied=System.currentTimeMillis()-age;
        return item;
    }

    private static void ready() {
        ime.prefs.putLong("paste_after",System.currentTimeMillis()-FreshPaste.LIFETIME*2);
    }

    static void run() throws Exception {
        long now=500000L;
        check(!FreshPaste.recent(now,now,now) && FreshPaste.recent(now,now,0)
                && !FreshPaste.recent(now+1,now,0) && !FreshPaste.recent(0,now,0)
                && !FreshPaste.recent(now-FreshPaste.LIFETIME,now,0),"timestamps and expiry");
        for(String raw : Arrays.asList("", "\t \n", "验证码 123456", "OTP 654321", "password: synthetic",
                "验证码：模拟", new String(new char[32769]))) {
            check(FreshPaste.from(raw,now,now,0)==null,"filter unsafe or blank");
        }
        check(!FreshPaste.from("123456",now,now,0).preview.contains("123456"),"mask short numbers");
        for (String hidden : Arrays.asList("１２３ ４５６", " 0123 ", "12\u200B-34", "\t12345678\n")) {
            FreshPaste item=FreshPaste.from(hidden, now, now, 0);
            check(item!=null && item.preview.equals("一段数字") && item.text.equals(hidden), "short number mask only");
        }
        for (String ordinary : Arrays.asList("123", "123456789", "有 1234 人", "123.45"))
            check(!FreshPaste.shortNumber(ordinary), "ordinary copy remains available");
        ClipboardManager cm=ime.clipboardService;
        ime.prefs.putBoolean("clip_record",false).putBoolean("clip_quick",true);
        cm.sample=null;
        normal(); ready();
        String raw="  \u0014-[拥抱]🤗\n  ";
        cm.simulate(copy(raw,false,5)); settled();
        check(view.paste!=null && view.paste.preview.contains("[表情]") && view.paste.text.equals(raw)
                && !new File(ime.getFilesDir(),"clips.txt").exists(), "fresh text without storage");
        ime.onTool("paste_now"); settled();
        check(ime.editor.fixed.equals(raw) && view.paste==null && ShurufaIME.engine().user.records().isEmpty(),
                "once and without learning");
        ime.onWindowHidden(); ime.onWindowShown();
        check(view.paste==null,"consumed item stays dismissed");
        ready(); cm.simulate(copy("first",false,50));
        cm.sample=copy("changed",false,1);
        ime.onTool("paste_now"); settled();
        check(ime.editor.fixed.equals(raw) && view.paste==null,"replaced without notification");
        ready(); cm.simulate(copy("public",false,1));
        check(view.paste!=null,"new copy");
        int sensitiveReads=cm.reads;
        cm.simulate(copy("secret",true,0));
        check(sensitiveReads==cm.reads,"sensitive metadata checked before reading content");
        check(view.paste==null,"sensitive replacement hides previous preview");
        cm.simulate(copy("old",false,FreshPaste.LIFETIME+200));
        check(view.paste==null,"expired copy not shown");
        cm.simulate(copy("undated",false,0)); cm.simulate(new ClipData("undated",false));
        check(view.paste==null,"undated copy not shown");
        ime.onWindowHidden(); int reads=cm.reads;
        ready(); cm.simulate(copy("while hidden",false,5));
        check(cm.reads==reads && view.paste==null,"no hidden access");
        ime.onWindowShown();
        check(view.paste!=null && view.paste.text.equals("while hidden"),"catch up on open");
        ime.onTool("paste_dismiss"); ime.onWindowShown();
        check(view.paste==null,"dismiss sticky until next copy");
        ready(); cm.simulate(copy("retry",false,1));
        ime.editor.accepts=false; ime.onTool("paste_now"); settled();
        check(view.paste!=null && ime.editor.fixed.equals(raw),"rejected paste can retry");
        ime.editor.accepts=true;
        cm.denied=true; ime.onTool("paste_now"); cm.denied=false;
        check(view.paste==null && ime.editor.fixed.equals(raw),"permission revoked");
        ready(); cm.simulate(copy("typed",false,1)); type("ni"); settled();
        check(view.paste==null && !view.composing.isEmpty(),"typing takes priority");
        cm.simulate(copy("mid-typing",false,0));
        check(view.paste==null,"no interruption during composition");
        finish();
        for(int flags:new int[]{PRIVATE,0}) {
            reads=cm.reads;
            start(flags==PRIVATE?TYPE_CLASS_TEXT:PASSWORD,flags); settled();
            cm.simulate(copy("protected",false,5));
            ime.onWindowShown(); ime.onTool("paste_now");
            check(view.paste==null && cm.reads==reads && ime.editor.fixed.isEmpty(),"protected editor");
            finish(); normal(); check(view.paste==null,"private boundary"); finish();
        }
        ime.prefs.putBoolean("clip_quick",false); reads=cm.reads;
        normal(); cm.simulate(copy("off",false,5)); ime.onWindowShown();
        check(view.paste==null && cm.reads==reads,"both clipboard options disabled");
        ime.prefs.putBoolean("clip_quick",true);
        ime.onWindowShown();
        check(view.paste==null,"re-enable does not resurrect");
        ime.prefs.putBoolean("predict_empty",false); settled();
        ready(); cm.simulate(copy("toolbar",false,5));
        check(view.paste!=null && view.candidates.isEmpty(),"also available in toolbar-only mode");
        ime.prefs.putBoolean("clip_record",true);
        ime.prefs.putLong("clip_after",System.currentTimeMillis()-200);
        cm.simulate(copy("１２３ ４５６",false,5)); settled();
        check(view.paste!=null && view.paste.preview.equals("一段数字")
                && ClipboardHistory.timestamps(ime).isEmpty(),"short numbers stay out of history");
        ime.prefs.putBoolean("clip_record",false);
        ime.prefs.putBoolean("privacy",true); settled();
        check(view.paste==null,"privacy change invalidates offer");
        cm.sample=null;
        ime.prefs.putBoolean("privacy",false).putBoolean("predict_empty",true);
        finish();
    }
}
