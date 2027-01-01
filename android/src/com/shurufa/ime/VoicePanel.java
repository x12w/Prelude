package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.text.Layout;
import android.text.StaticLayout;
import android.text.TextPaint;
import android.view.MotionEvent;

import static com.shurufa.ime.VoiceInput.*;

/** The voice keyboard: recognized text, one vibrating string, and three keys. */
final class VoicePanel {
    private static final float CANCEL_DP=56;

    private final KeyboardView view;
    private final float dp;
    private final RectF back=new RectF(), action=new RectF(), delete=new RectF(), enter=new RectF();
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final TextPaint text=new TextPaint(Paint.ANTI_ALIAS_FLAG);
    private final Path string=new Path();
    private int state;
    private String language="", heard="";
    private float loud, target;
    private RectF pressed;
    private int holder=-1;
    private float holdY;
    private boolean leaving;

    VoicePanel(KeyboardView view,float dp) { this.view=view; this.dp=dp; }

    void open(String language) {
        this.language=language;
        heard="";
        state=READY;
        loud=target=0;
        pressed=null;
        holder=-1;
        leaving=false;
    }

    void show(int state,String heard) {
        this.state=state;
        if (heard!=null) this.heard=heard;
        if (state!=LISTENING) target=0;
    }

    void level(float value) { target=value; }
    int state() { return state; }

    // —— Hold the space bar, slide up to discard ——

    void hold(int pointer,float rawY) { holder=pointer; holdY=rawY; leaving=false; }
    boolean held() { return holder>=0; }
    void letGo() { holder=-1; leaving=false; }

    /** @return the tool to run when the held finger is done, or null. */
    String hold(MotionEvent e) {
        int kind=e.getActionMasked();
        if (kind==MotionEvent.ACTION_MOVE && e.getPointerId(0)==holder) {
            leaving=holdY-e.getRawY()>CANCEL_DP*dp;
            return null;
        }
        if (kind==MotionEvent.ACTION_CANCEL || kind==MotionEvent.ACTION_DOWN) { letGo(); return "voice_cancel"; }
        if (kind!=MotionEvent.ACTION_UP && (kind!=MotionEvent.ACTION_POINTER_UP
                || e.getPointerId(e.getActionIndex())!=holder)) return null;
        boolean discard=leaving;
        letGo();
        return discard ? "voice_cancel" : "voice_done";
    }

    // —— Tapping ——

    void touch(int kind,float x,float y) {
        if (kind==MotionEvent.ACTION_DOWN) {
            pressed=null;
            for (RectF r:new RectF[]{back,action,delete,enter}) if (r.contains(x,y)) pressed=r;
        } else if (kind==MotionEvent.ACTION_MOVE) {
            if (pressed!=null && !pressed.contains(x,y)) pressed=null;
        } else pressed=null;
    }

    /** @return a tool name, or a key code after "key:", or null. */
    String hit(float x,float y) {
        RectF r=pressed;
        if (r==null || !r.contains(x,y)) return null;
        if (r==back) return "voice_close";
        if (r==delete) return "key:DEL";
        if (r==enter) return "key:ENTER";
        return actionName();
    }

    // Never export the recognized transcript as a control label.
    void describe(KeyboardAccess tree, KeyboardView.Listener listener) {
        tree.add("voiceBack", I18n.t("返回"), back, new Runnable() {
            public void run() { listener.onTool("voice_close"); }
        });
        tree.add("voiceDelete", I18n.t("删除"), delete, new Runnable() {
            public void run() { listener.onKey("DEL"); }
        });
        tree.add("voiceEnter", I18n.t("回车"), enter, new Runnable() {
            public void run() { listener.onKey("ENTER"); }
        });
        String command=actionName();
        if (command==null) return;
        String title="voice_setup".equals(command) ? I18n.t("语音设置") :
                "voice_done".equals(command) ? I18n.t("完成") : I18n.t("点按开始说话");
        tree.add(command, title, action, new Runnable() {
            public void run() { listener.onTool(command); }
        });
    }

    private String actionName() {
        if (state==MISSING || state==PERMISSION) return "voice_setup";
        return state==LISTENING ? "voice_done" : state==FINISHING ? null : "voice_start";
    }

    private String message() {
        switch (state) {
            case LISTENING: return leaving ? I18n.t("松开取消") : heard.isEmpty() ? I18n.t("请说话") : heard;
            case FINISHING: return heard.isEmpty() ? I18n.t("正在识别") : heard;
            case SILENT: return I18n.t("没有听清");
            case FAILED: return I18n.t("语音识别失败");
            case BUSY: return I18n.t("麦克风正被其他应用使用");
            case PERMISSION: return I18n.t("需要麦克风权限");
            case MISSING: return I18n.t("尚未安装此语言的语音模型");
            default: return I18n.t("点按开始说话");
        }
    }

    void draw(Canvas c,PreludeUi theme,float top,float head,float foot,int ink,int dim) {
        float w=view.getWidth(), bottom=view.getHeight()-foot;
        view.panelHeader(c,back,I18n.t("语音输入")+" · "+language,head);
        float side=48*dp, mid=bottom-side/2-10*dp;
        float half=Math.min(76*dp,w*.24f);
        action.set(w/2-half,mid-side/2,w/2+half,mid+side/2);
        delete.set(12*dp,mid-side/2,12*dp+side*1.25f,mid+side/2);
        enter.set(w-12*dp-side*1.25f,mid-side/2,w-12*dp,mid+side/2);

        boolean said=!heard.isEmpty() && (state==LISTENING || state==FINISHING) && !leaving;
        text.setColor(said ? ink : dim);
        text.setTextSize((said ? 18 : 15)*dp);
        text.setTypeface(PreludeUi.MEDIUM);
        float area=action.top-top-head;
        String line=message();
        int width=Math.max(1,(int)(w-32*dp));
        StaticLayout words=StaticLayout.Builder.obtain(line,0,line.length(),text,width)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).build();
        // The newest words matter most, so a long sentence scrolls up behind the header.
        float room=area*.52f, y=top+head+Math.max(0,(room-words.getHeight())/2);
        c.save();
        c.clipRect(0,top+head,w,top+head+room);
        c.translate(16*dp,words.getHeight()>room ? top+head+room-words.getHeight() : y);
        words.draw(c);
        c.restore();

        drawString(c,theme,top+head+area*.77f,area*.18f,dim,w);
        key(c,theme,delete,theme.keyFunc);
        view.drawBrandIcon(c,"backspace",delete.centerX(),delete.centerY(),23,theme.text);
        key(c,theme,enter,theme.keyFunc);
        view.drawBrandIcon(c,"enter",enter.centerX(),enter.centerY(),23,theme.text);
        boolean on=state==LISTENING && !leaving;
        key(c,theme,action,on ? theme.accent : theme.tonal);
        int tint=on ? theme.onAccent : theme.onTonal;
        if (state==MISSING || state==PERMISSION) {
            String label=state==MISSING ? I18n.t("语音设置") : I18n.t("去开启");
            text.setColor(tint);
            text.setTextSize(15*dp);
            float fit=action.width()-16*dp;
            if (text.measureText(label)>fit) text.setTextSize(15*dp*fit/text.measureText(label));
            c.drawText(label,action.centerX()-text.measureText(label)/2,
                    action.centerY()-(text.ascent()+text.descent())/2,text);
        } else if (state==LISTENING) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(tint);
            float s=6.5f*dp;
            c.drawRoundRect(action.centerX()-s,action.centerY()-s,action.centerX()+s,action.centerY()+s,2*dp,2*dp,paint);
        } else icon(c,action.centerX(),action.centerY(),1.15f,state==FINISHING ? dim : tint);
    }

    private void key(Canvas c,PreludeUi theme,RectF r,int color) {
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(pressed==r ? theme.keyPressed : color);
        c.drawRoundRect(r,16*dp,16*dp,paint);
    }

    /** The string of the app icon. It rests as a line and swings with the voice. */
    private void drawString(Canvas c,PreludeUi theme,float y,float reach,int dim,float w) {
        boolean still=view.motionScale()==0;
        loud+=(target-loud)*(still ? 1 : .22f);
        if (loud<.004f && target==0) loud=0;
        float left=w*.14f, span=w*.72f;
        float phase=still ? 1 : (android.os.SystemClock.uptimeMillis()%100000)/1000f*17;
        float swing=reach*loud*(float)Math.cos(phase);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(2.4f*dp);
        paint.setColor(state==LISTENING && !leaving ? theme.accent : dim);
        for (int ghost=0;ghost<(loud>0 ? 2 : 1);ghost++) {
            string.rewind();
            for (int i=0;i<=48;i++) {
                double t=i/48.0;
                double bend=Math.sin(Math.PI*t)*swing+Math.sin(3*Math.PI*t)*swing*.35;
                float py=y+(float)(ghost==0 ? bend : -bend*.6);
                if (i==0) string.moveTo(left,py); else string.lineTo(left+span*(float)t,py);
            }
            paint.setAlpha(ghost==0 ? 255 : 70);
            c.drawPath(string,paint);
        }
        paint.setAlpha(255);
        paint.setStyle(Paint.Style.FILL);
        if (!still && (loud>0 || target>0)) view.postInvalidateOnAnimation();
    }

    private final RectF capsule=new RectF();
    void icon(Canvas c,float x,float y,float scale,int color) {
        float u=dp*scale;
        paint.setColor(color);
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
        paint.setStrokeWidth(1.8f*u);
        capsule.set(x-3.3f*u,y-9.5f*u,x+3.3f*u,y+2*u);
        c.drawRoundRect(capsule,3.3f*u,3.3f*u,paint);
        capsule.set(x-6.8f*u,y-8*u,x+6.8f*u,y+5.6f*u);
        c.drawArc(capsule,12,156,false,paint);
        c.drawLine(x,y+5.6f*u,x,y+9*u,paint);
        paint.setStyle(Paint.Style.FILL);
    }
}
