package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import java.util.Map;
import static com.shurufa.ime.KeyboardLayout.*;

/** The two sides use the same scale, alignment and bottom baseline. Neither
 * preview reads or saves a layout through the editor. */
final class KeyboardKeyPreview extends View {
    private final PreludeUi ui;
    private final KeyboardLayout current,other;
    private final Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);

    KeyboardKeyPreview(PreludeUi ui,KeyboardLayout current,KeyboardLayout other) {
        super(ui.ctx);
        this.ui=ui; this.current=current; this.other=other;
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
    }

    private int height(KeyboardLayout page) { return page.size.row*page.rows+page.size.bottom; }

    @Override protected void onDraw(Canvas canvas) {
        float scale=Math.min((getWidth()-ui.px(6))/360f,(getHeight()-ui.px(6))/(float)Math.max(height(current),height(other)));
        int w=current.size.pixelsWide(360,1);
        float dx=(getWidth()-360*scale)*.5f+scale*(current.size.leftInset(360-w)+KeyboardSize.PAD);
        float right=scale*(w-2*KeyboardSize.PAD)/WIDTH;
        float dy=getHeight()-ui.px(3)-scale*height(current);
        float row=scale*current.size.row/ROW;
        float gap=Math.max(1,scale*2);
        for (Map.Entry<String,Box> cell:current.cells.entrySet()) {
            String id=cell.getKey();
            Box b=cell.getValue(),old=other.cells.get(id);
            boolean changed=old==null || b.x!=old.x || b.w!=old.w || b.h!=old.h
                    || current.height()-b.y!=other.height()-old.y;
            p.setColor(changed ? ui.accent : PreludeUi.blend(ui.dim,ui.card,.55f));
            float x=dx+right*b.x,y=dy+row*b.y,width=right*b.w,h=row*b.h;
            canvas.drawRoundRect(x+gap,y+gap,x+width-gap,y+h-gap,2*gap,2*gap,p);
            String glyph=id.equals("LANG") ? "◎" : id.equals("SYM") ? "?!" : id.equals("NUM") ? "123"
                    : id.equals("DEL") ? "⌫" : id.equals("ENTER") ? "↵" : id.equals("SHIFT") ? "⇧"
                    : id.equals("SPACE") ? "␣" : id.equals("EMOJI") ? "☺" : id.equals("SEP") ? "ʼ" : "";
            if (glyph.isEmpty()) continue;
            p.setColor(changed ? ui.onAccent : ui.text);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(Math.min(h*.55f,width/(glyph.length()*.65f+0.5f)));
            canvas.drawText(glyph,x+width*.5f,y+h*.5f-(p.ascent()+p.descent())*.5f,p);
        }
    }
}
