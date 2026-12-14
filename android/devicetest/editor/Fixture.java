package org.prelude.imefixture;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

/** 隔离模拟器专用的宿主编辑器。只在手动点击复制时写入合成文本。 */
public final class Fixture extends Activity implements View.OnClickListener {
    private static final String[] SAMPLES = {
        "[拥抱][拥抱][拥抱]", "\u0014-\u0014-\u0014-", "\u0014-[拥抱][拥抱]",
        " \t[拥抱]\r\n\\[拥抱]\t🤗 "
    };
    private static final String SMS="【演示】您的登录验证码为 002654，5 分钟内有效。";
    private final int[] types = {InputType.TYPE_CLASS_TEXT, InputType.TYPE_CLASS_NUMBER,
            InputType.TYPE_CLASS_PHONE, InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD};
    private TextView status;
    private EditText editor;
    private boolean quote = true, soft;
    private int downs, ups, dismissed, sample = -1, type;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(this);
        status.setTextSize(16);
        status.setMinLines(3);
        box.addView(status);
        row(box,0,new String[]{"文字","标记","混排","空白"});
        row(box,4,new String[]{"引用","含字","数字","电话","PIN"});
        editor = new EditText(this) {
            @Override public boolean dispatchKeyEvent(KeyEvent event) {
                if (event.getKeyCode() != KeyEvent.KEYCODE_DEL) return super.dispatchKeyEvent(event);
                if (event.getAction() == KeyEvent.ACTION_DOWN) {
                    downs++;
                    soft = (event.getFlags() & KeyEvent.FLAG_SOFT_KEYBOARD) != 0;
                    if (length()==0 && quote) {
                        quote = false;
                        dismissed++;
                        update();
                        return true;
                    }
                } else if (event.getAction() == KeyEvent.ACTION_UP) ups++;
                boolean consumed = super.dispatchKeyEvent(event);
                update();
                return consumed;
            }
        };
        editor.setSaveEnabled(false);
        editor.setHint("输入测试");
        editor.addTextChangedListener(new TextWatcher() {
            public void beforeTextChanged(CharSequence s,int i,int j,int k) { }
            public void onTextChanged(CharSequence s,int i,int j,int k) { }
            public void afterTextChanged(Editable s) { update(); }
        });
        box.addView(editor);
        row(box,9,new String[]{"验证码框","复制短信","双码短信","敏感剪贴板"});
        setContentView(box);
        reset(0,false);
    }

    private void row(LinearLayout box, int first, String[] names) {
        LinearLayout row = new LinearLayout(this);
        box.addView(row);
        for (String name : names) {
            Button button = new Button(this);
            button.setText(name);
            button.setTag(first++);
            button.setOnClickListener(this);
            row.addView(button, new LinearLayout.LayoutParams(0,-2,1));
        }
    }

    private void reset(int input, boolean text) {
        quote = input == 0;
        sample = -1;
        type = input;
        downs = ups = dismissed = 0;
        soft = false;
        editor.setHint("输入测试");
        editor.setAutofillHints((String[])null);
        editor.setInputType(types[input]);
        editor.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        editor.setText(text ? "字" : "");
        editor.setSelection(editor.length());
        editor.requestFocus();
        InputMethodManager imm = getSystemService(InputMethodManager.class);
        imm.restartInput(editor);
        imm.showSoftInput(editor,0);
        update();
    }

    @Override public void onClick(View v) {
        int id = (Integer)v.getTag();
        if (id==9) {
            reset(1,false);
            editor.setHint("请输入验证码");
            editor.setAutofillHints("smsOTPCode");
            getSystemService(InputMethodManager.class).restartInput(editor);
            return;
        }
        if (id>=10) {
            editor.setText("");
            sample=-1;
            ClipData data=ClipData.newPlainText("fixture",id==11 ? SMS+" 或 654321" : SMS);
            if (id==12) {
                android.os.PersistableBundle extras=new android.os.PersistableBundle();
                extras.putBoolean("android.content.extra.IS_SENSITIVE",true);
                data.getDescription().setExtras(extras);
            }
            getSystemService(ClipboardManager.class).setPrimaryClip(data);
            return;
        }
        if (id >= 4) { reset(Math.max(0,id-5),id==5); return; }
        editor.setText("");
        sample = id;
        getSystemService(ClipboardManager.class).setPrimaryClip(ClipData.newPlainText("fixture", SAMPLES[id]));
        update();
    }

    private void update() {
        String text = editor.getText().toString();
        status.setText("quote=" + quote + " dismissed=" + dismissed + " type=" + type
                + "\nDEL=" + downs + "/" + ups + " soft=" + soft
                + "\nsample=" + sample + " length=" + text.length()
                + " exact=" + (sample >= 0 && text.equals(SAMPLES[sample])));
    }
}
