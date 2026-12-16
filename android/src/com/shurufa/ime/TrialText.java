package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.text.Layout;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.widget.EditText;
import android.widget.TextView;

/** A non-editable practice field. Its visual caret never opens another IME. */
final class TrialText extends TextView {
    interface Pick { void at(int index); }
    private int caret, last=-1;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);

    TrialText(PreludeUi ui) {
        super(ui.ctx);
        setTextSize(17);
        setTextColor(ui.text);
        setIncludeFontPadding(false);
        setSaveEnabled(false);
        paint.setColor(ui.accent);
        paint.setStrokeWidth(Math.max(1,ui.px(2)));
        paint.setStrokeCap(Paint.Cap.ROUND);
        setHorizontallyScrolling(true);
    }

    void present(String value,int position) {
        if (!value.contentEquals(getText())) { setText(value); last=-1; }
        caret=Math.min(value.length(),Math.max(0,position));
        if (last!=caret) {
            last=caret;
            post(new Runnable() { public void run() {
                if (getLayout()!=null) bringPointIntoView(caret);
                invalidate();
            } });
        }
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        Layout l=getLayout();
        if (l==null || length()==0 || caret>l.getText().length()) return;
        float w=paint.getStrokeWidth()*.5f;
        float x=getCompoundPaddingLeft()+l.getPrimaryHorizontal(caret);
        x=Math.min(getScrollX()+getWidth()-getCompoundPaddingRight()-w,
                Math.max(getScrollX()+getCompoundPaddingLeft()+w,x));
        float y=(getHeight()+getCompoundPaddingTop()-getCompoundPaddingBottom())*.5f;
        canvas.drawLine(x,y-getTextSize()*.52f,x,y+getTextSize()*.52f,paint);
    }

    /** Take ownership only after a predominantly horizontal drag. Vertical
     * drags, taps, selection handles and long presses stay with the platform. */
    static void attach(TextView field,Pick target) {
        int slop=ViewConfiguration.get(field.getContext()).getScaledTouchSlop();
        field.setOnTouchListener(new View.OnTouchListener() {
            float x,y;
            boolean armed,moving;
            int sent;
            private void pick(MotionEvent e) {
                int at=field.getOffsetForPosition(e.getX(),e.getY());
                if (at<0 || at>field.length() || sent==at) return;
                sent=at;
                target.at(at);
            }
            @Override public boolean onTouch(View v,MotionEvent event) {
                int action=event.getActionMasked();
                if (action==MotionEvent.ACTION_DOWN) {
                    x=event.getX(); y=event.getY();
                    sent=-1;
                    moving=false;
                    armed=field.length()>0 && (!(field instanceof EditText) || field.isFocused() && !field.hasSelection())
                            && v.getContext().getSharedPreferences("settings",0).getBoolean(TextEditing.SWIPE,true);
                    return false;
                }
                if (!armed) return false;
                if (action==MotionEvent.ACTION_CANCEL || event.getPointerCount()!=1) {
                    armed=false;
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                    return moving;
                }
                if (!moving && action==MotionEvent.ACTION_MOVE) {
                    float dx=Math.abs(event.getX()-x),dy=Math.abs(event.getY()-y);
                    if (dy>slop && dy>dx || event.getEventTime()-event.getDownTime()>ViewConfiguration.getLongPressTimeout()) {
                        armed=false;
                        return false;
                    }
                    if (dx>slop && dx>dy*1.2f) {
                        moving=true;
                        v.getParent().requestDisallowInterceptTouchEvent(true);
                        MotionEvent cancel=MotionEvent.obtain(event);
                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                        v.onTouchEvent(cancel);
                        cancel.recycle();
                    }
                }
                if (moving) pick(event);
                if (action==MotionEvent.ACTION_UP) {
                    armed=false;
                    if (moving) v.getParent().requestDisallowInterceptTouchEvent(false);
                    else if (field instanceof TrialText) pick(event);
                }
                return moving;
            }
        });
    }
}
