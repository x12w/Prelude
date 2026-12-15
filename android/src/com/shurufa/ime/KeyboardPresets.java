package com.shurufa.ime;

import android.app.Dialog;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import static com.shurufa.ime.KeyboardLayout.*;

/** One draft for the whole selection. Preview and save use the same immutable
 * set of changes, so selecting a layout never writes the user's preferences. */
final class KeyboardPresets {
    private final SettingsActivity host;
    private final PreludeUi ui;
    private final SharedPreferences prefs;
    private KeyboardConsistency.Batch batch;
    private final Set<String> selected=new LinkedHashSet<>();
    private final Map<String,CheckBox> keyboards=new LinkedHashMap<>();
    private final TextView[] tiles=new TextView[PRESETS.length];
    private int preset;
    private boolean align;
    private Dialog dialog;
    private TextView count,all;
    private LinearLayout bottom,alignment;

    KeyboardPresets(SettingsActivity host,PreludeUi ui,SharedPreferences prefs) {
        this.host=host;
        this.ui=ui;
        this.prefs=prefs;
    }

    void link(LinearLayout parent) {
        TextView row=host.row(parent,R.drawable.ic_spark,I18n.t("批量键位预设"),
                I18n.t("为多个键盘套用同一套键位"),new View.OnClickListener() {
                    public void onClick(View v) { open(null); }
                });
        row.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
        ((View)row.getParent()).setTag("keyboard.presets");
    }

    void snapshot(Bundle out) {
        if (dialog==null || !dialog.isShowing()) return;
        out.putInt("presetChoice",preset);
        out.putBoolean("presetAlign",align);
        out.putStringArray("presetModes",selected.toArray(new String[0]));
    }

    void close() {
        if (dialog!=null) dialog.dismiss();
        dialog=null;
    }

    void open(Bundle state) {
        close();
        batch=new KeyboardConsistency.Batch(prefs);
        selected.clear();
        preset=UNIFIED;
        align=true;
        if (state==null) {
            int current=-1;
            for (String mode:batch.active) {
                KeyboardLayout page=batch.pages.get(mode);
                int which=page.preset();
                if (which<0) continue;
                if (current==-1) current=which;
                else if (current!=which) current=-2;
                selected.add(mode);
                KeyboardLayout aligned=new KeyboardLayout(page);
                aligned.presetCells(which,true);
                if (!page.cells.equals(aligned.cells)) align=false;
            }
            if (current>=0) preset=current;
            else align=true;
        } else {
            preset=state.getInt("presetChoice",UNIFIED);
            if (preset<0 || preset>=PRESETS.length) preset=UNIFIED;
            align=state.getBoolean("presetAlign",true);
            String[] ids=state.getStringArray("presetModes");
            if (ids!=null) for (String mode:ids) if (batch.pages.containsKey(mode)) selected.add(mode);
        }
        select();
    }

    private void select() {
        LinearLayout list=host.column();
        list.setTag("preset.sheet");
        // Keep each tile above 120 dp even on a compact phone.
        int cols=host.getResources().getConfiguration().screenWidthDp>=460 ? 3 : 2;
        int[] order={UNIFIED,STOCK,WECHAT_KEYS,SOGOU_KEYS,BAIDU_KEYS,GBOARD_KEYS};
        for (int i=0;i<order.length;i+=cols) {
            LinearLayout row=new LinearLayout(host);
            for (int j=0;j<cols && i+j<order.length;j++) {
                final int which=order[i+j];
                TextView tile=ui.label(I18n.t(PRESETS[which]),15,ui.text,true);
                tile.setGravity(Gravity.CENTER);
                tile.setMinHeight(ui.px(48));
                tile.setPadding(ui.px(8),ui.px(5),ui.px(8),ui.px(5));
                tile.setTag("preset.choice."+which);
                tile.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                    preset=which;
                    renderPreset();
                }});
                tiles[which]=tile;
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-1,1);
                if (j>0) lp.leftMargin=ui.px(6);
                row.addView(tile,lp);
            }
            row.setPadding(0,0,0,ui.px(6));
            list.addView(row);
        }
        bottom=host.column();
        bottom.setPadding(0,0,0,ui.px(8));
        list.addView(bottom);
        alignment=host.column();
        CheckBox common=check(I18n.t("对齐常用键"),"preset.align",align);
        common.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton v,boolean on) { align=on; drawBottom(); }
        });
        alignment.addView(common);
        TextView hint=ui.label(I18n.t("关闭后，九键、手写和假名键盘沿用各自的按键排布。"),13,ui.dim,false);
        hint.setPadding(ui.px(36),0,0,ui.px(6));
        alignment.addView(hint);
        list.addView(alignment);

        count=host.header("");
        count.setPadding(0,ui.px(6),0,ui.px(6));
        LinearLayout tools=new LinearLayout(host);
        tools.setGravity(Gravity.CENTER_VERTICAL);
        boolean paused=batch.active.size()!=batch.pages.size();
        if (paused) list.addView(count);
        else tools.addView(count,new LinearLayout.LayoutParams(0,-2,1));
        all=action(tools,"preset.all",I18n.t("全选"),new Runnable(){ public void run(){
            pick(selected.size()==batch.pages.size() ? java.util.Collections.<String>emptySet() : batch.pages.keySet());
        }});
        if (paused) action(tools,"preset.enabled",I18n.t("仅选已启用"),new Runnable(){ public void run(){ pick(batch.active); }});
        list.addView(tools);
        keyboards.clear();
        boolean disabled=false;
        for (final KeyboardLayout page:batch.pages.values()) {
            if (!disabled && !batch.active.contains(page.mode)) {
                disabled=true;
                list.addView(host.header(I18n.t("未启用")));
                list.addView(ui.label(I18n.t("调整键位不会启用这些键盘。"),13,ui.dim,false));
            }
            String name=KeyboardCheckPanel.name(page);
            if (page.preset()<0) name+=" · "+I18n.t("自定");
            CheckBox box=check(name,"preset.target."+page.mode,selected.contains(page.mode));
            box.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                public void onCheckedChanged(CompoundButton v,boolean on) {
                    if (on) selected.add(page.mode); else selected.remove(page.mode);
                    if (!bulkSelecting) updateCount();
                }
            });
            keyboards.put(page.mode,box);
            list.addView(box);
        }
        updateCount();
        renderPreset();
        dialog=ui.dialog(I18n.t("批量键位预设"),null,list,
                new PreludeUi.Btn(I18n.t("取消"),0,null),
                new PreludeUi.Btn(I18n.t("预览"),1,new Runnable(){ public void run(){ preview(); } },false));
        dialog.show();
    }

    private void renderPreset() {
        for (int i=0;i<tiles.length;i++) {
            boolean on=i==preset;
            TextView tile=tiles[i];
            tile.setSelected(on);
            tile.setTextColor(on ? ui.onTonal : ui.text);
            tile.setBackground(ui.ripple(ui.round(on ? ui.tonal : ui.card,16)));
            tile.setCompoundDrawables(on ? ui.glyph(R.drawable.ic_ok,ui.accent,18) : null,null,null,null);
        }
        alignment.setVisibility(preset==UNIFIED ? View.GONE : View.VISIBLE);
        drawBottom();
    }

    private void drawBottom() {
        bottom.removeAllViews();
        String mode=selected.isEmpty() ? batch.pages.keySet().iterator().next() : selected.iterator().next();
        KeyboardLayout example=new KeyboardLayout(batch.pages.get(mode));
        example.presetCells(preset,align);
        bottom.addView(KeyboardKeyPreview.bottom(ui,example));
    }

    private TextView action(LinearLayout row,String tag,String text,final Runnable action) {
        TextView item=ui.pillButton(text,0,new View.OnClickListener(){ public void onClick(View v){ action.run(); } });
        item.setTag(tag);
        item.setTextColor(ui.accent);
        item.setTextSize(14);
        item.setPadding(ui.px(4),ui.px(6),ui.px(4),ui.px(6));
        if (batch.active.size()==batch.pages.size()) {
            item.setMaxWidth(Math.min(ui.px(160),host.getResources().getDisplayMetrics().widthPixels*2/5));
            row.addView(item);
        } else row.addView(item,new LinearLayout.LayoutParams(0,-2,1));
        return item;
    }

    private CheckBox check(String text,String tag,boolean on) {
        CheckBox item=new CheckBox(host);
        item.setMinHeight(ui.px(48));
        item.setPadding(ui.px(6),ui.px(6),ui.px(3),ui.px(6));
        item.setSaveEnabled(false);
        item.setTextSize(15);
        item.setTextColor(ui.text);
        item.setText(text);
        item.setTag(tag);
        item.setButtonTintList(ColorStateList.valueOf(ui.accent));
        item.setChecked(on);
        return item;
    }

    private boolean bulkSelecting;
    private void pick(Set<String> modes) {
        bulkSelecting=true;
        for (Map.Entry<String,CheckBox> e:keyboards.entrySet()) e.getValue().setChecked(modes.contains(e.getKey()));
        bulkSelecting=false;
        updateCount();
    }

    private void updateCount() {
        count.setText(I18n.format("已选 %d 种键盘",selected.size()));
        drawBottom();
        all.setText(I18n.t(selected.size()==batch.pages.size() ? "清空选择" : "全选"));
    }

    private void preview() {
        if (selected.isEmpty()) { host.toast(I18n.t("请选择要调整的键盘")); return; }
        KeyboardConsistency.Change change=batch.prepare(prefs,selected,preset,align);
        if (change==null) {
            close();
            host.toast(I18n.t("键位已变化，请重新检查"));
            return;
        }
        if (change.after.isEmpty()) { host.toast(I18n.t("所选键盘已使用这套键位")); return; }
        String message=I18n.t(PRESETS[preset])+" · "+I18n.format("将调整 %d 个键盘",change.after.size())
                +"\n"+I18n.t("只换键位，保留配色、尺寸和符号映射。");
        for (String mode:change.after.keySet()) if (batch.pages.get(mode).preset()<0) {
            message+="\n"+I18n.t("所选自定布局和额外模块将被替换。");
            break;
        }
        close();
        dialog=KeyboardCheckPanel.confirm(host,ui,prefs,change,batch.pages,message,
                new Runnable(){ public void run(){ select(); } });
        dialog.show();
    }
}
