package com.shurufa.ime;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.text.InputType;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputConnectionWrapper;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;

/** Fixed, artificial text in the benchmark APK's own process. No input extras. */
public final class ContextFixture extends Activity {
    private static final String END="，行李已经全都收拾好了，明天早上你要是有空的话，能不能提前半个小时开车送我去";
    static final String WAIT="你能不能再";
    static final String PICKUP="我下楼";
    static final String WEATHER="外面";
    static final String TRAIN="我买了明早的火车票"+END;
    static final String FLIGHT="我买了明早的飞机票"+END;
    static final String EARLY="明天出门记得一定要注意";
    static final String CALL="今天我来得有些晚，路上又特别堵，担心你找不到这栋楼的入口，等我到了公司再给你打";
    static final String DOCUMENT=CALL+"\n"+CALL+"\n"+EARLY+"\n"+FLIGHT+"\n"+TRAIN;
    private EditText editor;
    private boolean normalRead, restrictedRead;

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        if ("close".equals(getIntent().getAction())) {
            finish();
            return;
        }
        openEditor("open");
    }

    private void openEditor(String mode) {
        boolean password="protected".equals(mode);
        boolean noLearn="noLearning".equals(mode);
        boolean restricted=password || noLearn;
        editor=new EditText(this) {
            @Override public InputConnection onCreateInputConnection(EditorInfo info) {
                InputConnection base=super.onCreateInputConnection(info);
                if (base==null) return null;
                // The fixture and the keyboard live in different processes.
                // Report only whether a before-cursor read was requested.
                info.privateImeOptions="return".equals(mode) && (restrictedRead || !normalRead)
                        ? "unexpectedRead" : mode;
                return new InputConnectionWrapper(base,false) {
                    @Override public CharSequence getTextBeforeCursor(int length,int flags) {
                        if (restricted) {
                            restrictedRead=true;
                            return "";
                        }
                        normalRead=true;
                        return super.getTextBeforeCursor(length,flags);
                    }
                };
            }
        };
        editor.setInputType(InputType.TYPE_CLASS_TEXT | (password ? InputType.TYPE_TEXT_VARIATION_PASSWORD
                : InputType.TYPE_TEXT_FLAG_MULTI_LINE));
        editor.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | (noLearn ? EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING : 0));
        editor.setText(restricted ? CALL : "dialogue".equals(mode) ? "" : "wait".equals(mode) ? WAIT
                : "pickup".equals(mode) ? PICKUP : "weather".equals(mode) ? WEATHER
                : "return".equals(mode) ? FLIGHT : DOCUMENT);
        editor.setSelection(editor.length());
        editor.setSaveEnabled(false);
        setContentView(editor);
        editor.requestFocus();
    }

    @Override public void onWindowFocusChanged(boolean yes) {
        super.onWindowFocusChanged(yes);
        if (yes && editor!=null) editor.post(()->getSystemService(InputMethodManager.class).showSoftInput(editor,0));
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if ("close".equals(intent.getAction())) {
            finish();
            return;
        }
        InputMethodManager imm=getSystemService(InputMethodManager.class);
        String mode=intent.getAction();
        if ("protected".equals(mode) || "noLearning".equals(mode) || "return".equals(mode)
                || "dialogue".equals(mode) || "wait".equals(mode) || "pickup".equals(mode)
                || "weather".equals(mode)) {
            openEditor(mode);
            editor.post(()->imm.showSoftInput(editor,0));
            return;
        }
        imm.restartInput(editor);
        imm.showSoftInput(editor,0);
    }
}
