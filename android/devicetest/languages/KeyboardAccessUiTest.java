package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Drive the actual virtual nodes through Android's accessibility service. */
public final class KeyboardAccessUiTest extends Instrumentation implements KeyboardView.Listener {
    private Activity host;
    private KeyboardView keyboard;
    private UiAutomation automation;
    private volatile String last;
    private int checks;
    private boolean disposable;

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        disposable = args != null && "yes".equals(args.getString("disposable"));
        start();
    }

    @Override public void onKey(String code) { last = code; }
    @Override public void onCandidate(int index) { last = "pick:" + index; }
    @Override public void onTool(String tool) { last = "tool:" + tool; }
    @Override public void onClip(int index) { last = "clip:" + index; }
    @Override public void onComposeTap(int index) { last = "cursor:" + index; }
    @Override public void onStrokes(List<float[]> strokes, float size) {}
    @Override public float[] keyPrior() { return null; }

    private void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
        checks++;
    }

    private AccessibilityNodeInfo find(AccessibilityNodeInfo node, String name) {
        if (node == null) return null;
        if (node.isClickable() && name.equalsIgnoreCase(String.valueOf(node.getContentDescription()))) return node;
        for (int i=0; i<node.getChildCount(); i++) {
            AccessibilityNodeInfo result = find(node.getChild(i), name);
            if (result != null) return result;
        }
        return null;
    }

    private AccessibilityNodeInfo target(String title) {
        for (int attempt=0; attempt<12; attempt++) {
            AccessibilityNodeInfo node = find(automation.getRootInActiveWindow(), title);
            if (node != null) {
                Rect rect = new Rect();
                node.getBoundsInScreen(rect);
                check(node.isVisibleToUser() && !rect.isEmpty(), "missing visible bounds for " + title);
                return node;
            }
            SystemClock.sleep(80);
        }
        throw new AssertionError("missing node " + title);
    }

    private void click(String title, String expected) {
        last = null;
        check(target(title).performAction(AccessibilityNodeInfo.ACTION_CLICK), "click " + title);
        check(expected.equals(last), "expected " + expected + ", got " + last);
    }

    private void change(final Runnable action) {
        runOnMainSync(action);
        waitForIdleSync();
        SystemClock.sleep(225);
    }

    private void exercise() {
        change(new Runnable() {
            @Override public void run() {
                keyboard = new KeyboardView(host, KeyboardAccessUiTest.this);
                keyboard.setFeedback(0, 0, false);
                keyboard.switchTo("qwerty");
                host.setContentView(keyboard, new ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
        });
        click("n", "n");
        click(I18n.t("删除"), "DEL");
        click(I18n.t("回车"), "ENTER");
        click(I18n.t("空格"), "SPACE");
        AccessibilityNodeInfo lang = target(I18n.t("切换输入法"));
        check(lang.isLongClickable() && lang.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
                && "tool:mode".equals(last), "long press language");
        change(new Runnable() { public void run() {
            keyboard.setState("nihao", Arrays.asList("你好", "拟好"));
        }});
        AccessibilityNodeInfo candidate = target("你好");
        check(candidate.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS), "focus candidate");
        change(new Runnable() { public void run() {
            keyboard.setState("nihao", Arrays.asList("拟好", "你好"));
        }});
        check(candidate.refresh() && candidate.isAccessibilityFocused(), "focus follows reordered candidate");
        click("你好", "pick:1");
        click(I18n.t("展开候选"), "tool:expand");
        change(new Runnable() { public void run() {
            keyboard.setState("zai", Collections.singletonList("在"));
        }});
        check(!candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK), "retired candidate must not commit");
        target("在");
        change(new Runnable() { public void run() {
            keyboard.showMore(Arrays.asList("全部", "拼音"), Arrays.asList(
                    Arrays.asList("在家", "再见"), Collections.singletonList("再来")), 0);
        }});
        click("再见", "tool:more:0:1");
        AccessibilityNodeInfo expanded = target("在家");
        click(I18n.t("拼音"), "tool:moretab:1");
        target("再来");
        check(!expanded.performAction(AccessibilityNodeInfo.ACTION_CLICK), "stale expanded choice");
        change(new Runnable() { public void run() {
            keyboard.hidePanel();
            keyboard.setPrivacy(true);
            keyboard.setState("private", Collections.singletonList("隐私词条"));
        }});
        check(find(automation.getRootInActiveWindow(), "隐私词条")==null, "private word exposed");
        change(new Runnable() { public void run() {
            keyboard.setPrivacy(false);
            keyboard.setSecure(true);
            keyboard.setState("secret", Collections.singletonList("密码候选"));
        }});
        check(find(automation.getRootInActiveWindow(), "密码候选")==null, "password candidate exposed");
        click("a", "a");
        change(new Runnable() { public void run() {
            keyboard.setSecure(false);
            keyboard.showClipboard(Collections.singletonList("剪贴板内容"));
        }});
        check(find(automation.getRootInActiveWindow(), "剪贴板内容")==null, "clipboard text exposed");
        click(I18n.t("返回"), "tool:clipboard");
        change(new Runnable() { public void run() {
            keyboard.showQuick(Collections.singletonList("我的短语样例"));
        }});
        check(find(automation.getRootInActiveWindow(), "我的短语样例")==null, "saved phrase exposed");
        change(new Runnable() { public void run() { keyboard.showNumbers(); }});
        click("7", "7");
        click(I18n.t("删除"), "DEL");
        AccessibilityNodeInfo seven = target("7");
        change(new Runnable() { public void run() { keyboard.showCommonSymbols(); }});
        check(!seven.performAction(AccessibilityNodeInfo.ACTION_CLICK), "stale number pad");
        click("😀", "tool:emoji");
        change(new Runnable() { public void run() { keyboard.showEmoji(); }});
        target(I18n.t("颜文字"));
        click(I18n.t("空格"), "SPACE");
        change(new Runnable() { public void run() {
            keyboard.showVoice("zh");
            keyboard.setVoice(VoiceInput.LISTENING, "隐私听写样例");
        }});
        check(find(automation.getRootInActiveWindow(), "隐私听写样例")==null, "transcript exposed");
        click(I18n.t("返回"), "tool:voice_close");
        change(new Runnable() { public void run() { keyboard.showModes(); }});
        click(I18n.t("管理"), "tool:languages");
        change(new Runnable() { public void run() {
            keyboard.hidePanel();
            keyboard.switchTo("t9");
        }});
        click("ABC", "T2");
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        int status = Activity.RESULT_CANCELED;
        try {
            check(disposable && "com.shurufa.ime.prediction".equals(getTargetContext().getPackageName()),
                    "disposable preview only");
            I18n.load(getTargetContext());
            automation = getUiAutomation();
            host = startActivitySync(new Intent().setClassName(getTargetContext(),"com.shurufa.ime.InterestActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK));
            exercise();
            status = Activity.RESULT_OK;
        } catch (Throwable e) {
            result.putString("failure", android.util.Log.getStackTraceString(e));
        } finally {
            if (host != null) runOnMainSync(new Runnable() { public void run() { host.finish(); } });
            result.putInt("checks", checks);
            finish(status, result);
        }
    }
}
