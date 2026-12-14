package com.shurufa.ime;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import java.io.File;
import java.util.Arrays;

import static android.text.InputType.*;
import static com.shurufa.ime.ImeProbe.*;
import static com.shurufa.ime.PredictionProbe.*;

final class VerificationTests {
    private static ClipData sample(String text, boolean sensitive) {
        ClipData c=new ClipData(text,sensitive);
        c.copied=System.currentTimeMillis()-8;
        return c;
    }

    private static void focus(int type, int flags, String hint) throws Exception {
        EditorInfo field=new EditorInfo();
        field.inputType=type; field.imeOptions=flags; field.hintText=hint;
        ime.editor=new InputConnection();
        ime.onStartInputView(field,false);
        settled();
    }

    private static void ready() {
        ime.prefs.putLong("verification_after",System.currentTimeMillis()-FreshPaste.LIFETIME*2);
    }

    private static void parse() {
        for (String[] t : new String[][]{
                {"【示例】您的登录验证码为 012345，5 分钟内有效。","012345"},
                {"验证码：００２４","0024"}, {"短信校验码是 678-901。请勿转发","678901"},
                {"您的动态码【12 34 56】",null}, {"【123456】是您的验证码。","123456"},
                {"123456 是你的短信验证码","123456"}, {"验证码 1234 5678","12345678"},
                {"驗證碼：876543","876543"}, {"您的登录验证码是：9Ab32X","9Ab32X"},
                {"654321 is your verification code.","654321"}, {"OTP: 123 456","123456"},
                {"Your login code is 210987.","210987"}, {"Your code is 012345","012345"},
                {"012356 is your Example verification code","012356"},
                {"one-time password: aB1234","aB1234"}, {"验证码：123456，请在 3 分钟内使用","123456"},
                {"验证码123456，请勿告知他人。如非本人操作请忽略。","123456"},
                {"验证码是 123456，验证码为 987654",null}, {"验证码：123456 或 987654",null},
                {"验证码：123",null}, {"验证码 123456789",null}, {"订单号：123456，点击获取验证码",null},
                {"验证链接 https://sample.invalid/otp/123456",null}, {"验证码：https://sample.invalid/1234",null},
                {"验证码 2026-12",null}, {"验证码 123456 或 A123xB",null}, {"验证码：A1cD9F，另一个验证码是 B4cD1E",null},
                {"验证码是 123-456，请勿透露","123456"}, {"验证码：2026-12-14",null}, {"验证码：20261214",null}, {"验证码 12:45",null},
                {"验证码 138-1234-5678",null}, {"验证码：abcdefgh",null}, {"验证码 13812345678",null},
                {"无关的短数字 654321",null}, {"尾号1234，付款验证码已发送",null},
                {"没有验证码，只有金额 1000.00",null}, {"密码：123456",null}, {"取件码 654321",null}}) {
            String result=VerificationCode.extract(t[0],false);
            check(java.util.Objects.equals(t[1],result),"verification sample "+t[0]+" -> "+result);
            if (result!=null) check(FreshPaste.secret(t[0]),"exclude recognized messages from ordinary clipboard");
        }
        check(VerificationCode.extract("012345",false)==null,"no context");
        check("012345".equals(VerificationCode.extract(" ０１２-３４５ ",true)),"OTP field only");
        check(VerificationCode.extract("验证码 123456"+new String(new char[768]),true)==null,"bounded scan");
    }

    private static void inline() throws Exception {
        android.view.inputmethod.InlineSuggestionsResponse response=new android.view.inputmethod.InlineSuggestionsResponse();
        android.view.inputmethod.InlineSuggestionsResponse empty=new android.view.inputmethod.InlineSuggestionsResponse();
        empty.empty=true;
        ime.clipboardService.sample=null;
        ime.prefs.putBoolean("privacy",false).putBoolean("inline_autofill",true).putBoolean("clip_verification",true);
        for (String hint : new String[]{"密码","信用卡安全码","password or otp"}) {
            focus(TYPE_CLASS_TEXT,0,hint);
            check(ime.onCreateInlineSuggestionsRequest(null)==null,"no password inline");
            finish();
        }
        for (int type : new int[]{TYPE_CLASS_TEXT,PASSWORD,TYPE_CLASS_NUMBER|TYPE_NUMBER_VARIATION_PASSWORD}) {
            focus(type,type==TYPE_CLASS_TEXT ? PRIVATE : 0,"验证码");
            check(ime.onCreateInlineSuggestionsRequest(null)==null,"personalization forbidden");
            finish();
        }
        EditorInfo field=new EditorInfo();
        field.hintText="SMS verification code"; field.inputType=TYPE_CLASS_NUMBER;
        ime.editor=new InputConnection(); ime.info=field;
        android.os.Build.VERSION.SDK_INT=29;
        check(ime.onCreateInlineSuggestionsRequest(null)==null,"legacy platform");
        android.os.Build.VERSION.SDK_INT=34;
        // Android may dispatch the request spec before either lifecycle callback.
        check(ime.onCreateInlineSuggestionsRequest(null)!=null,"spec before start");
        ime.onStartInput(field,false); ime.onStartInputView(field,false); settled();
        ready(); ime.clipboardService.simulate(sample("【测试】验证码 123456",false));
        check(view.paste!=null && ime.onInlineSuggestionsResponse(response),"system may supersede cached local offer");
        Runnable old=InlineAutofill.deliver;
        check(ime.onInlineSuggestionsResponse(empty),"empty acknowledged");
        old.run(); check(!InlineAutofill.visible && view.paste!=null,"empty cancels pending inflation and restores local");
        check(ime.onInlineSuggestionsResponse(response),"next response");
        InlineAutofill.deliver.run(); check(InlineAutofill.visible,"system bar visible");
        InlineAutofill.close.run();
        check(!InlineAutofill.visible && view.paste!=null && !ime.onInlineSuggestionsResponse(response),"dismissed bar");
        check(ime.onCreateInlineSuggestionsRequest(null)!=null && ime.onInlineSuggestionsResponse(response),"new system request");
        old=InlineAutofill.deliver;
        ime.prefs.putBoolean("inline_autofill",false); old.run();
        check(!InlineAutofill.visible && ime.onCreateInlineSuggestionsRequest(null)==null,"inline toggle invalidates pending");
        ime.prefs.putBoolean("inline_autofill",true);
        ime.prefs.putBoolean("privacy",true);
        check(ime.onCreateInlineSuggestionsRequest(null)==null,"manual privacy");
        ime.prefs.putBoolean("privacy",false);
        ime.onCreateInlineSuggestionsRequest(null);
        ime.onInlineSuggestionsResponse(response); old=InlineAutofill.deliver;
        ime.onFinishInputView(false); old.run();
        check(!InlineAutofill.visible && !ime.onInlineSuggestionsResponse(response),"hidden editor");
        ime.onStartInputView(field,false); settled();
        ime.onCreateInlineSuggestionsRequest(null); ime.onInlineSuggestionsResponse(response);
        old=InlineAutofill.deliver;
        finish(); normal(); old.run();
        check(!InlineAutofill.visible && !ime.onInlineSuggestionsResponse(response),"late response after editor switch");
        ime.onCreateInlineSuggestionsRequest(null); ime.onInlineSuggestionsResponse(response);
        old=InlineAutofill.deliver;
        ime.editor=new InputConnection(); old.run();
        check(!InlineAutofill.visible && !ime.onInlineSuggestionsResponse(response),"connection replaced in same field");
        ime.onCreateInlineSuggestionsRequest(null); ime.onInlineSuggestionsResponse(response);
        old=InlineAutofill.deliver; type("n"); old.run();
        check(!InlineAutofill.visible,"typing invalidates delayed views");
        finish(); normal(); ready();
        ime.clipboardService.simulate(sample("验证码 123456",false));
        check(!view.privacy && view.paste!=null && view.paste.verification,"unmarked field with copied code");
        ime.onCreateInlineSuggestionsRequest(null); ime.onInlineSuggestionsResponse(response);
        InlineAutofill.deliver.run();
        ime.onInlineSuggestionsResponse(empty);
        ime.editor.fixed="765432"; ime.onUpdateSelection(0,0,6,6,-1,-1); settled();
        check(!InlineAutofill.visible && view.privacy && view.paste==null && view.candidates.isEmpty(),"external fill private after empty response");
        finish();
        ime.clipboardService.sample=null;
    }

    static void run() throws Exception {
        parse();
        inline();
        ClipboardManager cm=ime.clipboardService;
        cm.sample=null;
        ime.prefs.putBoolean("privacy",false).putBoolean("clip_record",false)
                .putBoolean("clip_quick",false).putBoolean("clip_verification",false);
        String sms="【测试】验证码为 002654。5 分钟内有效。";
        focus(TYPE_CLASS_NUMBER,0,"请输入验证码");
        int records=ShurufaIME.engine().user.records().size();
        int reads=cm.reads;
        cm.simulate(sample(sms,false));
        check(view.paste==null && cm.reads==reads,"opt out before content access");
        ime.prefs.putBoolean("clip_verification",true);
        ime.onWindowShown(); settled();
        check(view.paste==null,"no clip from before opt-in");
        ready(); cm.simulate(sample(sms,false)); settled();
        check(view.privacy && view.paste!=null && view.paste.verification && view.paste.preview.equals("6 位验证码")
                && view.paste.text.equals("002654") && ime.editor.fixed.isEmpty(),"masked offer without automatic commit");
        ime.editor.accepts=false; ime.onTool("paste_now");
        check(view.paste!=null && ime.editor.fixed.isEmpty(),"rejection permits a retry");
        ime.editor.accepts=true; ime.onTool("paste_now"); ime.onTool("paste_now"); settled();
        check(ime.editor.fixed.equals("002654") && view.paste==null && view.privacy && view.candidates.isEmpty(),
                "commit only code, once, stay private");
        check(records==ShurufaIME.engine().user.records().size(),"no learning");
        finish();
        focus(TYPE_CLASS_TEXT,0,"SMS verification code");
        check(view.paste==null,"no replay after successful fill");
        ready(); cm.simulate(sample("654321",false));
        check(view.paste!=null && view.paste.verification,"bare code in marked field");
        cm.sample=sample("543210",false); cm.sample.copied=view.paste.copied;
        ime.onTool("paste_now");
        check(view.paste==null && ime.editor.fixed.isEmpty(),"same stamp replacement");
        cm.simulate(sample(sms,false));
        ime.onWindowHidden(); ime.onTool("paste_now");
        check(view.paste==null && ime.editor.fixed.isEmpty(),"hidden offer invalid");
        ime.onWindowShown();
        check(view.paste!=null,"visible unconsumed fresh clip");
        ime.prefs.putBoolean("clip_verification",false);
        check(view.paste==null,"immediate revocation");
        ime.prefs.putBoolean("clip_verification",true);
        ready(); cm.simulate(sample(sms,false));
        reads=cm.reads;
        cm.simulate(sample(sms,true));
        check(view.paste==null && reads==cm.reads,"sensitive metadata before content");
        cm.simulate(sample(sms,false)); ime.info=new EditorInfo(); ime.onTool("paste_now");
        check(ime.editor.fixed.isEmpty() && view.paste==null,"changed target");
        finish();
        focus(TYPE_CLASS_TEXT,0,"验证码"); ready();
        ime.onUpdateSelection(0,0,2,2,-1,-1);
        cm.simulate(sample(sms,false));
        check(view.paste==null,"no new offer at nonzero position");
        ime.onUpdateSelection(2,2,0,0,-1,-1);
        cm.simulate(sample(sms,false)); check(view.paste!=null,"fresh offer after clearing");
        ime.editor=new InputConnection();
        ime.onTool("paste_now");
        check(ime.editor.fixed.isEmpty() && view.paste==null,"same editor, different connection");
        finish();
        for (String hint : Arrays.asList("登录密码或验证码","信用卡安全码","password / OTP","请输入口令")) {
            focus(TYPE_CLASS_TEXT,0,hint); ready(); reads=cm.reads;
            cm.simulate(sample(sms,false));
            check(view.paste==null && cm.reads==reads,"protected hint");
            finish();
        }
        for (int type : new int[]{TYPE_CLASS_TEXT, PASSWORD, TYPE_CLASS_NUMBER|TYPE_NUMBER_VARIATION_PASSWORD}) {
            focus(type,type==TYPE_CLASS_TEXT ? PRIVATE : 0,"短信验证码"); ready(); reads=cm.reads;
            cm.simulate(sample(sms,false)); ime.onTool("paste_now");
            check(view.paste==null && cm.reads==reads && ime.editor.fixed.isEmpty(),"private field");
            finish();
        }
        cm.sample=null;
        ime.prefs.putBoolean("clip_record",true).putBoolean("clip_quick",true);
        normal(); ready();
        ime.prefs.putLong("clip_after",System.currentTimeMillis()-500);
        cm.simulate(sample(sms,false)); settled();
        check(view.paste!=null && view.paste.verification && !new File(ime.getFilesDir(),"clips.txt").exists(),
                "no message in recording, code above ordinary paste");
        ime.prefs.putBoolean("privacy",true); reads=cm.reads;
        cm.simulate(sample(sms,false));
        check(view.paste==null && cm.reads==reads,"manual privacy");
        ime.prefs.putBoolean("privacy",false);
        ready(); cm.simulate(sample(sms,false));
        ime.onTool("paste_now"); settled();
        check(ime.editor.fixed.equals("002654") && view.privacy && view.candidates.isEmpty(),"unmarked text field protected after fill");
        finish();
        cm.sample=null;
        ime.prefs.putBoolean("clip_verification",false).putBoolean("clip_record",false);
    }
}
