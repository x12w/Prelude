package com.shurufa.ime;

import android.content.SharedPreferences;
import android.view.Gravity;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/** Edit tap shortcuts in place. The long-press menu always contains every
 * enabled keyboard, including layouts deliberately omitted from this list. */
final class SwitchList extends LinearLayout {
    private final SettingsActivity host;
    private final PreludeUi ui;
    private final SharedPreferences prefs;
    private final KeyboardCheckPanel check;
    private List<String> order;

    SwitchList(SettingsActivity host,PreludeUi ui,SharedPreferences prefs,KeyboardCheckPanel check) {
        super(host);
        this.host=host;
        this.ui=ui;
        this.prefs=prefs;
        this.check=check;
        setOrientation(VERTICAL);
        setTag("switch.page");
        render();
    }

    static String summary(SharedPreferences p) {
        List<String> shortcuts=InputChoices.quick(p);
        if (shortcuts.isEmpty()) return I18n.t("仅打开菜单");
        if (InputChoices.automatic(p)) return I18n.t("自动")+" · "+I18n.format("已选 %d 种键盘",shortcuts.size());
        if (shortcuts.size()>3) return I18n.format("已选 %d 种键盘",shortcuts.size());
        java.util.ArrayList<String> names=new java.util.ArrayList<>();
        for (String mode:shortcuts) {
            String code=InputChoices.owner(mode);
            String name=SettingsActivity.methodName(mode);
            if ("en".equals(code)) name=I18n.name(code);
            else if (!"zh".equals(code)) name=I18n.name(code)+" "+name;
            names.add(name);
        }
        return String.join(" → ",names);
    }

    private void save(List<String> selection) {
        if (!InputChoices.setQuick(prefs,selection)) host.toast(I18n.t("键位已变化，请重新检查"));
        render();
    }

    private void render() {
        removeAllViews();
        order=InputChoices.quick(prefs);
        boolean automatic=InputChoices.automatic(prefs);
        boolean previous=InputChoices.hasPrevious(prefs);
        List<String> all=Arrays.asList(InputChoices.modes(prefs));
        LinearLayout controls=host.card();
        final Switch auto=host.makeSwitch();
        auto.setTag("switch.auto");
        auto.setContentDescription(I18n.t("每种语言一个键盘"));
        auto.setMinHeight(ui.px(48));
        auto.setChecked(automatic);
        TextView label=host.row(controls,R.drawable.ic_switch_ime,I18n.t("每种语言一个键盘"),
                automatic && previous ? I18n.t("关闭后恢复上次的自选列表。")
                        : I18n.t("自动使用各语言的首选键盘。编辑下方列表后改为自选。"),
                new OnClickListener() { public void onClick(View v) { auto.toggle(); } });
        ((LinearLayout)label.getParent()).addView(auto);
        auto.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton view,boolean on) {
                if (!on && InputChoices.restoreQuick(prefs)) render();
                else save(on ? null : order);
            }
        });
        host.switchRow(controls,R.drawable.ic_keyboard,I18n.t("滑动切换输入法"),
                I18n.t("在切换菜单上下左右滑动，松手切换到相邻键盘。"),ModeSwipe.ENABLED,false);
        host.switchRow(controls,R.drawable.ic_switch_ime,I18n.t("便捷切换"),
                I18n.t("长按切换键，菜单出现后直接滑动，松手切换到相邻键盘。"),ModeSwipe.QUICK,false);
        addView(controls);

        TextView tip=ui.label(I18n.t("点按切换键按顺序轮换，长按可选全部已启用的键盘。"),14,ui.dim,false);
        tip.setPadding(ui.px(12),ui.px(12),ui.px(12),ui.px(4));
        tip.setLineSpacing(0,1.12f);
        addView(tip);
        LinearLayout head=new LinearLayout(host);
        head.setGravity(Gravity.CENTER_VERTICAL);
        TextView title=host.header(I18n.t("点按切换")+" · "+order.size());
        title.setPadding(ui.px(12),ui.px(8),ui.px(4),ui.px(8));
        head.addView(title,new LayoutParams(0,-2,1));
        if (!order.isEmpty()) head.addView(action(I18n.t("仅打开菜单"),"menu",new OnClickListener() {
            public void onClick(View v) { save(Collections.<String>emptyList()); }
        }));
        if (order.isEmpty() && previous) head.addView(action(I18n.t("恢复列表"),"restore",new OnClickListener() {
            public void onClick(View v) { InputChoices.restoreQuick(prefs); render(); }
        }));
        if (order.size()!=all.size()) head.addView(action(I18n.t("全部"),"all",new OnClickListener() {
            public void onClick(View v) {
                for (String id:InputChoices.modes(prefs)) if (!order.contains(id)) order.add(id);
                save(order);
            }
        }));
        addView(head);
        LinearLayout active=host.card(), rest=host.card();
        for (String id:order) active.addView(line(id,order.indexOf(id)));
        for (String id:all) if (!order.contains(id)) rest.addView(line(id,-1));
        if (order.isEmpty() || order.size()==1) {
            TextView note=ui.label(order.isEmpty() ? I18n.t("点按或长按都会打开键盘菜单。")
                    : I18n.t("已在使用这个键盘时，点按会打开菜单。"),13,ui.dim,false);
            note.setPadding(ui.px(12),0,ui.px(12),ui.px(10));
            addView(note);
        }
        addView(active);
        if (rest.getChildCount()>0) {
            addView(host.header(I18n.t("其他已启用的键盘")));
            addView(rest);
        }
        addView(check);
    }

    private TextView action(String label,String tag,OnClickListener click) {
        TextView item=ui.pillButton(label,0,click);
        item.setTag("switch."+tag);
        item.setPadding(ui.px(6),ui.px(6),ui.px(6),ui.px(6));
        item.setTextSize(13);
        item.setTextColor(ui.accent);
        item.setMaxWidth(ui.px(Math.min(148,getResources().getConfiguration().screenWidthDp/3)));
        ui.fitLines(item,11,13,2);
        return item;
    }

    private LinearLayout line(final String id,final int index) {
        boolean in=index>=0;
        LinearLayout row=new LinearLayout(host);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(ui.px(66));
        row.setPadding(ui.px(12),ui.px(7),ui.px(4),ui.px(7));
        row.setTag("switch.row."+id);
        String code=InputChoices.owner(id);
        String title=SettingsActivity.methodName(id),language=I18n.name(code);
        String name=language+" · "+title;
        TextView prefix=ui.label(in ? Integer.toString(index+1) : code.toUpperCase(java.util.Locale.ROOT),
                in ? 14 : 12,in ? ui.onTonal : ui.dim,true);
        prefix.setBackground(ui.round(in ? ui.tonal : ui.field,12));
        prefix.setGravity(Gravity.CENTER);
        ui.fit(prefix,10,14);
        row.addView(prefix,new LayoutParams(ui.px(32),ui.px(32)));
        LinearLayout text=host.column();
        text.setPadding(ui.px(10),ui.px(1),ui.px(3),ui.px(1));
        text.addView(ui.label(title,15,ui.text,true));
        TextView sub=ui.label(language,13,ui.dim,false);
        sub.setPadding(0,ui.px(3),0,0);
        text.addView(sub);
        row.addView(text,new LayoutParams(0,-2,1));
        if (in) {
            arrow(row,id,index,-1,name);
            arrow(row,id,index,1,name);
        }
        OnClickListener change=new OnClickListener() { public void onClick(View v) {
            if (!order.remove(id)) order.add(id);
            save(order);
        } };
        ImageView pick=button(in ? R.drawable.ic_close : R.drawable.ic_layout_add,
                "switch.toggle."+id,I18n.t(in ? "移除" : "加入切换列表")+" · "+name,change);
        row.addView(pick);
        if (!in) {
            row.setOnClickListener(change);
            pick.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.setContentDescription(pick.getContentDescription());
        }
        return row;
    }

    private void arrow(LinearLayout row,final String id,final int index,final int delta,String name) {
        final int destination=index+delta;
        boolean allowed=destination>=0 && destination<order.size();
        ImageView move=button(R.drawable.ic_layout_down,"switch."+(delta<0 ? "up." : "down.")+id,
                I18n.t(delta<0 ? "上移" : "下移")+" · "+name,!allowed ? null : new OnClickListener() {
            public void onClick(View v) {
                Collections.swap(order,index,destination);
                save(order);
                final View moved=findViewWithTag("switch.row."+id);
                if (moved!=null) moved.post(new Runnable() { public void run() {
                    moved.requestRectangleOnScreen(new android.graphics.Rect(0,0,moved.getWidth(),moved.getHeight()),true);
                } });
            }
        });
        if (delta<0) move.setRotation(180);
        if (!allowed) move.setVisibility(INVISIBLE);
        row.addView(move);
    }

    private ImageView button(int icon,String tag,String description,OnClickListener action) {
        ImageView button=ui.icon(icon,ui.accent,48);
        button.setPadding(ui.px(13),ui.px(13),ui.px(13),ui.px(13));
        button.setBackground(ui.ripple(ui.round(0,24)));
        button.setTag(tag);
        button.setContentDescription(description);
        if (action!=null) button.setOnClickListener(action);
        return button;
    }
}
