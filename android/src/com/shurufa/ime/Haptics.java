package com.shurufa.ime;

import android.content.Context;
import android.os.Build;
import android.view.HapticFeedbackConstants;
import android.view.View;

/**
 * 按键振动。两条通道：
 *  - 系统触感：View.performHapticFeedback，由系统进程代为振动，不受"后台应用不得振动"限制；
 *    Android 13 起受系统"触摸反馈/键盘振动"开关控制。
 *  - 马达直驱：Vibrator(Manager) + VibrationEffect，可调强度；部分系统会把输入法当作后台进程而忽略。
 * 模式 0 自动（马达直驱；没有马达或调用失败时用系统触感）、1 只用系统触感、2 只用马达。
 * 0.1.24：系统触感在 Android 13+ 常被"键盘振动/触摸反馈"开关静默吞掉、却仍返回成功，导致自动模式不再回落到马达，
 * 所以自动改为马达优先；马达用 VibrationAttributes USAGE_PHYSICAL_EMULATION（API 33+，不受触摸反馈开关影响、
 * 允许非前台进程），旧系统不带 AudioAttributes（原来的 SONIFICATION 会被归为触摸反馈而被系统开关屏蔽）。
 * android-23 编译，26+ 的 API 全部反射调用。
 */
final class Haptics {
    static final int AUTO = 0, SYSTEM = 1, MOTOR = 2;
    static volatile String lastError;
    /** 键盘里最近一次振动的记录（设置页"测试振动"里显示，便于反馈问题） */
    static volatile String lastTap;

    private final Context ctx;
    private Object vibrator;               // android.os.Vibrator
    private Class<?> effCls;
    private java.lang.reflect.Method mOneShot, mPredef, mVibrateEff, mVibrateEffVA;
    private Object vibAttr;     // VibrationAttributes（API 33+）
    private Boolean amp;

    Haptics(Context c) { ctx = c.getApplicationContext() != null ? c.getApplicationContext() : c; }

    private Object vib() {
        if (vibrator != null) return vibrator;
        try {
            if (Build.VERSION.SDK_INT >= 31) {
                Object vm = ctx.getSystemService("vibrator_manager");
                if (vm != null) vibrator = vm.getClass().getMethod("getDefaultVibrator").invoke(vm);
            }
        } catch (Throwable t) { lastError = "VibratorManager: " + t; }
        if (vibrator == null) vibrator = ctx.getSystemService(Context.VIBRATOR_SERVICE);
        try {
            effCls = Class.forName("android.os.VibrationEffect");
            mOneShot = effCls.getMethod("createOneShot", long.class, int.class);
            if (Build.VERSION.SDK_INT >= 29) mPredef = effCls.getMethod("createPredefined", int.class);
            Class<?> vc = Class.forName("android.os.Vibrator");
            mVibrateEff = vc.getMethod("vibrate", effCls);
            if (Build.VERSION.SDK_INT >= 33) {
                Class<?> va = Class.forName("android.os.VibrationAttributes");
                int usage = va.getField("USAGE_PHYSICAL_EMULATION").getInt(null);
                vibAttr = va.getMethod("createForUsage", int.class).invoke(null, usage);
                mVibrateEffVA = vc.getMethod("vibrate", effCls, va);
            }
        } catch (Throwable t) { lastError = "VibrationEffect: " + t; }
        return vibrator;
    }

    boolean hasVibrator() {
        Object v = vib();
        try { return v != null && ((android.os.Vibrator) v).hasVibrator(); } catch (Throwable t) { return false; }
    }

    boolean hasAmplitude() {
        if (amp != null) return amp;
        Object v = vib();
        try { amp = (Boolean) Class.forName("android.os.Vibrator").getMethod("hasAmplitudeControl").invoke(v); }
        catch (Throwable t) { amp = false; }
        return amp;
    }

    /** 系统触感通道；返回系统是否接受。 */
    boolean system(View view, int level) {
        if (view == null) return false;
        int c = level <= 1 ? HapticFeedbackConstants.KEYBOARD_TAP
                : level == 2 ? HapticFeedbackConstants.VIRTUAL_KEY : HapticFeedbackConstants.LONG_PRESS;
        try {
            view.setHapticFeedbackEnabled(true);
            boolean ok = view.performHapticFeedback(c, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                    | HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
            lastTap = I18n.t("系统触感 ") + (ok ? I18n.t("系统已接受") : I18n.t("被拒绝")) + (view.isAttachedToWindow() ? "" : I18n.t("（视图未显示）")) + " " + time();
            return ok;
        } catch (Throwable t) { lastError = "performHapticFeedback: " + t; return false; }
    }

    /** 马达直驱通道；返回调用是否成功（系统仍可能静默忽略）。 */
    boolean motor(int level) {
        Object v = vib();
        if (v == null) { lastError = I18n.t("没有振动服务"); return false; }
        long ms = level <= 1 ? 22 : level == 2 ? 32 : 48;
        int a = level <= 1 ? 140 : level == 2 ? 210 : 255;
        try {
            Object eff;
            if (!hasAmplitude() && mPredef != null) {
                // 不能调幅的马达：用系统预设的"点击"效果（CLICK=0 / HEAVY_CLICK=5）；TICK 在不少机型上不振，不用
                eff = mPredef.invoke(null, level <= 2 ? 0 : 5);
            } else if (mOneShot != null) {
                eff = mOneShot.invoke(null, ms, hasAmplitude() ? a : -1);
            } else eff = null;
            String how;
            if (eff != null) {
                if (mVibrateEffVA != null && vibAttr != null) { mVibrateEffVA.invoke(v, eff, vibAttr); how = I18n.t("马达·物理按键模拟"); }
                else { mVibrateEff.invoke(v, eff); how = I18n.t("马达·效果"); }
            } else { ((android.os.Vibrator) v).vibrate(ms); how = I18n.t("马达·旧接口"); }
            lastTap = how + " " + (mPredef != null && !hasAmplitude() ? I18n.t("预设点击") : ms + "ms/" + a) + " " + time();
            return true;
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            lastError = "Vibrator: " + c;
            try { ((android.os.Vibrator) v).vibrate(ms); lastTap = I18n.t("马达·旧接口（回退）") + ms + "ms " + time(); return true; }
            catch (Throwable t2) { lastError = I18n.t("Vibrator(旧接口): ") + t2; return false; }
        }
    }

    /** 按设置振动一次。 */
    void tap(View view, int level, int mode) {
        if (level <= 0) return;
        if (mode == SYSTEM) { system(view, level); return; }
        boolean ok = hasVibrator() && motor(level);
        if (mode == AUTO && !ok) system(view, level);
    }

    private static String time() { return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(new java.util.Date()); }

    /** 诊断：系统里和振动相关的开关（值为 -1 表示该系统没有这项） */
    static String systemSwitches(Context c) {
        android.content.ContentResolver r = c.getContentResolver();
        StringBuilder b = new StringBuilder();
        String[][] keys = {{"haptic_feedback_enabled", I18n.t("触摸反馈")}, {"haptic_feedback_intensity", I18n.t("触摸振动强度")},
                {"keyboard_vibration_enabled", I18n.t("键盘振动")}, {"hardware_haptic_feedback_intensity", I18n.t("硬件反馈强度")}};
        for (String[] k : keys) {
            int v;
            try { v = android.provider.Settings.System.getInt(r, k[0], -1); } catch (Throwable t) { v = -1; }
            if (v < 0) continue;
            if (b.length() > 0) b.append("，");
            b.append(k[1]).append("=").append(v);
        }
        return b.length() == 0 ? I18n.t("读不到") : b.toString();
    }
}
