package com.shurufa.ime;

/** 一个输入会话内的大小写状态。锁定由两次按键触发，不依赖设备速度或双击时间。 */
final class ShiftState {
    private enum State { LOWER, ONCE, LOCKED, AUTO, AUTO_CANCELLED }
    private State state = State.LOWER;

    boolean upper() { return state == State.ONCE || state == State.LOCKED || state == State.AUTO; }
    boolean locked() { return state == State.LOCKED; }
    void reset() { state = State.LOWER; }

    void tap() {
        switch (state) {
            case LOCKED: reset(); break;
            case AUTO: state = State.AUTO_CANCELLED; break;
            case AUTO_CANCELLED:
            case ONCE: state = State.LOCKED; break;
            default: state = State.ONCE;
        }
    }

    /** 句首自动大写不覆盖用户显式打开的单次大写或锁定。 */
    void automatic(boolean enabled) {
        if (!locked() && state != State.ONCE) state = enabled ? State.AUTO : State.LOWER;
    }

    void consume() { if (!locked()) reset(); }
}
