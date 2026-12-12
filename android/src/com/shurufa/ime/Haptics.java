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
 * 模式 0 自动（系统触感，失败时改马达）、1 只用系统触感、2 只用马达。
 * android-23 编译，26+ 的 API 全部反射调用。
 */
final class Haptics {
    static final int AUTO = 0, SYSTEM = 1, MOTOR = 2;
    static volatile String lastError;

    private final Context ctx;
    private Object vibrator;               // android.os.Vibrator
    private Class<?> effCls;
    private java.lang.reflect.Method mOneShot, mPredef, mVibrateEff, mVibrateEffAttr;
    private Object audioAttr;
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
            Class<?> aa = Class.forName("android.media.AudioAttributes");
            mVibrateEffAttr = vc.getMethod("vibrate", effCls, aa);
            // 按键音效类用途：系统按"触摸反馈"处理，而不是通知（不受勿扰拦截）
            audioAttr = new android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION).build();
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
            return view.performHapticFeedback(c, HapticFeedbackConstants.FLAG_IGNORE_VIEW_SETTING
                    | HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING);
        } catch (Throwable t) { lastError = "performHapticFeedback: " + t; return false; }
    }

    /** 马达直驱通道；返回调用是否成功（系统仍可能静默忽略）。 */
    boolean motor(int level) {
        Object v = vib();
        if (v == null) { lastError = "没有振动服务"; return false; }
        long ms = level <= 1 ? 15 : level == 2 ? 28 : 45;
        int a = level <= 1 ? 100 : level == 2 ? 200 : 255;
        try {
            Object eff;
            if (!hasAmplitude() && mPredef != null) {
                // 不能调幅的马达：用系统预设的"点击"效果（TICK=2 / CLICK=0 / HEAVY_CLICK=5），比短时长可感
                eff = mPredef.invoke(null, level <= 1 ? 2 : level == 2 ? 0 : 5);
            } else if (mOneShot != null) {
                eff = mOneShot.invoke(null, ms, hasAmplitude() ? a : -1);
            } else eff = null;
            if (eff != null) {
                if (mVibrateEffAttr != null && audioAttr != null) mVibrateEffAttr.invoke(v, eff, audioAttr);
                else mVibrateEff.invoke(v, eff);
            } else ((android.os.Vibrator) v).vibrate(ms);
            return true;
        } catch (Throwable t) {
            Throwable c = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            lastError = "Vibrator: " + c;
            try { ((android.os.Vibrator) v).vibrate(ms); return true; }
            catch (Throwable t2) { lastError = "Vibrator(旧接口): " + t2; return false; }
        }
    }

    /** 按设置振动一次。 */
    void tap(View view, int level, int mode) {
        if (level <= 0) return;
        if (mode == MOTOR) { motor(level); return; }
        boolean ok = system(view, level);
        if (mode == AUTO && !ok) motor(level);
    }
}
