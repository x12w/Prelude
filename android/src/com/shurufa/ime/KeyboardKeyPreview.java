package com.shurufa.ime;

import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;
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

    // 缩略图按实际底栏顺序绘制，不借用任何颜色方案或符号映射。
    static View bottom(PreludeUi ui,KeyboardLayout page,int index) {
        KeyboardLayout sample=new KeyboardLayout(page);
        if (page.preset()!=index) sample.presetCells(index);
        return bottom(ui,sample);
    }

    static View bottom(PreludeUi ui,KeyboardLayout sample) {
        LinearLayout row = new LinearLayout(ui.ctx);
        row.setPadding(0, ui.px(6), 0, 0);
        for (int x = 0; x < KeyboardLayout.WIDTH; ) {
            String key = sample.at(x, sample.height() - 1);
            KeyboardLayout.Box box = sample.cells.get(key);
            String label = key.equals("LANG") ? (sample.profile!=null ? sample.profile.tag() :
                    "english".equals(sample.mode) ? "EN" : "中") : key.equals("NUM") ? "123" : key.equals("SYM") ? sample.symbols.symbolIcon("?!")
                    : key.equals("SPACE") ? "␣" : (key.equals("COMMA") || key.equals("DOT")) ? sample.symbols.get(key,KeyboardSymbols.TAP)
                    : key.equals("EMOJI") ? "☺\uFE0E" : key.equals("SEP") ? "ʼ"
                    : key.equals("DEL") ? "⌫" : key.equals("CLEAR") ? "×" : "↵";
            boolean number = key.equals("NUM");
            TextView tag = ui.label(label, number ? 9 : 10, number ? ui.onAccent : ui.dim, number);
            tag.setSingleLine(true);
            tag.setGravity(Gravity.CENTER);
            tag.setAutoSizeTextTypeUniformWithConfiguration(6, 10, 1, android.util.TypedValue.COMPLEX_UNIT_DIP);
            tag.setBackground(ui.round(number ? ui.accent : ui.card, 4));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.px(19), box.w);
            if (x > 0) lp.leftMargin = ui.px(2);
            row.addView(tag, lp);
            x = box.right();
        }
        return row;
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
            String glyph=id.equals("LANG") ? "◎" : id.equals("SYM") ? current.symbols.symbolIcon("?!") : id.equals("NUM") ? "123"
                    : id.equals("DEL") ? "⌫" : id.equals("ENTER") ? "↵" : id.equals("SHIFT") ? "⇧"
                    : (id.equals("COMMA") || id.equals("DOT")) ? current.symbols.get(id,KeyboardSymbols.TAP)
                    : id.equals("CLEAR") ? "×" : id.equals("SPACE") ? "␣" : id.equals("EMOJI") ? "☺\uFE0E" : id.equals("SEP") ? "ʼ" : "";
            if (glyph.isEmpty()) continue;
            p.setColor(changed ? ui.onAccent : ui.text);
            p.setTextAlign(Paint.Align.CENTER);
            p.setTextSize(Math.min(h*.55f,width/(glyph.length()*.65f+0.5f)));
            canvas.drawText(glyph,x+width*.5f,y+h*.5f-(p.ascent()+p.descent())*.5f,p);
        }
    }
}
