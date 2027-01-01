package com.shurufa.ime;

import android.content.SharedPreferences;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;

/** Build only the requested general settings page. Home does not read personal data. */
final class GeneralSettings {
    private final SettingsActivity a;
    private final PreludeUi ui;
    private final SharedPreferences prefs;

    GeneralSettings(SettingsActivity a,PreludeUi ui,SharedPreferences prefs) {
        this.a=a;
        this.ui=ui;
        this.prefs=prefs;
    }

    void build(LinearLayout page,SettingsSection section) {
        switch (section) {
            case TYPING: typing(page); break;
            case FEEDBACK: feedback(page); break;
            case WINDOW: window(page); break;
            case QUICK: buildQuick(page); break;
            case PRIVACY: privacy(page); break;
            default: throw new AssertionError(section);
        }
    }

    private void typing(LinearLayout page) {
        page.addView(a.header(I18n.t("键盘")));
        LinearLayout p = a.card();
        a.switchRow(p,R.drawable.ic_text,I18n.t("自动补全成对符号"),I18n.t("输入左括号或引号时补齐另一半，光标两侧都有文字时除外"),TextEditing.PAIRS,true);
        a.switchRow(p,R.drawable.ic_edit,I18n.t("滑动移动光标"),I18n.t("在空格键或输入行上左右滑动"),TextEditing.SWIPE,true);
        a.deleteGestureRow(p);
        a.switchRow(p, R.drawable.ic_keyboard, I18n.t("输入时显示收起键"), I18n.t("在候选栏右侧显示收起键盘按钮"), "show_hide_key", true);
        page.addView(p);

        page.addView(a.header(I18n.t("未完成的输入")));
        LinearLayout unfinished=a.card();
        a.switchRow(unfinished,R.drawable.ic_backspace,I18n.t("退格撤销选词"),
                I18n.t("拼音还没选完时，按删除键先撤销上一次选词"),CompositionExit.UNDO_PICK,true);
        for (final String event:new String[]{CompositionExit.SWITCH,CompositionExit.HIDE,CompositionExit.MOVE}) {
            boolean switching=CompositionExit.SWITCH.equals(event), moving=CompositionExit.MOVE.equals(event);
            a.choiceRow(unfinished,moving ? R.drawable.ic_edit : switching ? R.drawable.ic_keyboard : R.drawable.ic_layout_down,
                    I18n.t(moving ? "点击输入框移动光标时" : switching ? "切换输入法时" : "收起键盘时"),
                    null,moving ? CompositionExit.MOVE_LABELS : CompositionExit.LABELS,
                    CompositionExit.read(prefs,event),new PreludeUi.OnPick() {
                public void pick(int i) { prefs.edit().putInt(event,i).apply(); }
            });
            unfinished.getChildAt(unfinished.getChildCount()-1).setTag(event);
        }
        page.addView(unfinished);
        TextView explanation=ui.label(I18n.t("切换、收起或移动光标时，保留已选的词。英文直接输入，不受这些设置影响。"),13,ui.dim,false);
        explanation.setPadding(ui.px(14),ui.px(6),ui.px(14),0);
        page.addView(explanation);
    }

    private void feedback(LinearLayout page) {
        LinearLayout f = a.card();
        final String[] vibs = {I18n.t("关闭"), I18n.t("轻"), I18n.t("中"), I18n.t("强")};
        a.valueRow(f, R.drawable.ic_vibrate, I18n.t("振动强度"), null, vibs, null, "vib", 2);
        a.valueRow(f, R.drawable.ic_vibrate, I18n.t("振动方式"), I18n.t("自动模式优先使用马达"), new String[]{I18n.t("自动"), I18n.t("系统触感"), I18n.t("马达直驱")}, null, "vib_mode", 0);
        a.row(f, R.drawable.ic_vibrate, I18n.t("测试振动"), null, new View.OnClickListener() {
            public void onClick(View v) { vibTest(); }
        });
        a.switchRow(f, R.drawable.ic_audio, I18n.t("按键音"), null, "key_sound", false);
        page.addView(f);
    }

    private void window(LinearLayout page) {
        page.addView(a.header(I18n.t("悬浮与横屏")));
        LinearLayout fl = a.card();
        a.switchRow(fl, R.drawable.ic_window_float, I18n.t("悬浮键盘"), I18n.t("拖动顶部横条移动，拖动斜箭头调整大小，双击箭头还原"), "float_on", false);
        a.switchRow(fl, R.drawable.ic_keyboard, I18n.t("横屏时自动悬浮"), I18n.t("竖屏时保持常规布局"), "float_landscape", false);
        a.switchRow(fl, R.drawable.ic_window_preview, I18n.t("输入预览"),
                I18n.t("轻点悬浮或横屏键盘上方的预览文字可移动光标。隐私模式下隐藏预览"), "float_preview", true);
        a.valueRow(fl, R.drawable.ic_palette, I18n.t("不透明度"), null,
                new String[]{"100%", "90%", "80%", "70%", "60%", "50%"}, new int[]{100, 90, 80, 70, 60, 50}, "float_alpha", 1);
        page.addView(fl);

        page.addView(a.header(I18n.t("分体键盘")));
        LinearLayout split=a.card();
        a.switchRow(split,R.drawable.ic_window_split,I18n.t("横屏分体"),
                I18n.t("将全键键盘分到两侧，滑动任一侧可浏览全部候选"),KeyboardSplit.ENABLED,false);
        a.valueRow(split,R.drawable.ic_window_position,I18n.t("键盘位置"),I18n.t("悬浮时分别移动两侧，拖动任一斜箭头同步缩放"),
                new String[]{I18n.t("贴靠底部两侧"),I18n.t("独立悬浮")},null,KeyboardSplit.POSITION,0);
        a.valueRow(split,R.drawable.ic_window_spacing,I18n.t("分体间距"),I18n.t("空间不足时自动缩小间距"),
                new String[]{"12%","20%","28%","36%","44%"},KeyboardSplit.GAPS,KeyboardSplit.GAP,2);
        a.valueRow(split,R.drawable.ic_window_side,I18n.t("输入预览位置"),I18n.t("同时决定数字、符号等面板的显示位置"),
                new String[]{I18n.t("左侧"),I18n.t("右侧")},null,KeyboardSplit.HEADER,0);
        final ArrayList<String> modes=new ArrayList<>();
        for (String mode:InputChoices.modes(prefs)) if (KeyboardLayout.read(prefs,mode).splitCapable()) modes.add(mode);
        if (!modes.isEmpty()) {
            TextView edit=a.row(split,R.drawable.ic_edit,I18n.t("分体键位"),I18n.t("为每种全键键盘单独排布左右两侧的按键"),
                    new View.OnClickListener() {
                        public void onClick(View v) {
                            if (modes.size()==1) { a.openKeyboardEditor(modes.get(0),KeyboardSizeActivity.OPEN_SPLIT); return; }
                            String[] names=new String[modes.size()];
                            for (int i=0;i<names.length;i++) names[i]=KeyboardLabels.methodName(modes.get(i));
                            ui.choice(I18n.t("分体键位"),names,-1,new PreludeUi.OnPick() {
                                public void pick(int i) { a.openKeyboardEditor(modes.get(i),KeyboardSizeActivity.OPEN_SPLIT); }
                            }).show();
                        }
                    });
            edit.setCompoundDrawables(null,null,ui.glyph(R.drawable.ic_next,ui.dim,19),null);
            ((View)edit.getParent()).setTag("split.edit");
        }
        page.addView(split);
    }

    private void privacy(LinearLayout page) {
        LinearLayout d = a.card();
        a.switchRow(d, R.drawable.ic_shield, I18n.t("隐私模式"), I18n.t("暂停学习和剪贴板记录，密码框自动开启"), "privacy", false);
        if (android.os.Build.VERSION.SDK_INT>=30)
            a.info(I18n.t("在键盘顶栏显示系统自动填充服务提供的建议。可用内容取决于当前应用和系统服务，点按后由系统填入。关闭此项只影响键盘内的建议。"))
                    .switchRow(d, R.drawable.ic_shield, I18n.t("系统自动填充建议"), I18n.t("优先显示系统提供的填充项"), "inline_autofill", true);
        page.addView(d);
        page.addView(a.header(I18n.t("剪贴板")));
        LinearLayout clips=a.card();
        a.info(I18n.t("键盘打开时，在顶栏预览两分钟内刚复制的普通文本，轻点粘贴。关闭记录也能用，快捷项本身不会写入历史。密码框、隐私模式和标为敏感的内容不显示。"))
                .switchRow(clips, R.drawable.ic_clip, I18n.t("快捷粘贴"), I18n.t("在顶栏显示刚复制的文本"), "clip_quick", true);
        a.info(I18n.t("仅在键盘打开时识别两分钟内主动复制的短信，点按才填入。不会读取短信或通知，不记录验证码。跳过密码框、隐私模式和标为敏感的内容。"))
                .switchRow(clips, R.drawable.ic_clip, I18n.t("识别剪贴板验证码"), I18n.t("从刚复制的短信中提取，点按填入"), "clip_verification", false);
        a.switchRow(clips, R.drawable.ic_clip, I18n.t("记录剪贴板"), I18n.t("只记录开启后的新复制，跳过敏感内容和 4 至 8 位短数字"), "clip_record", false);
        a.valueRow(clips, R.drawable.ic_clip, I18n.t("剪贴板容量"), I18n.t("超出后删除最早的记录"),
                new String[]{I18n.t("10 条"), I18n.t("30 条"), I18n.t("50 条"), I18n.t("100 条")}, new int[]{10, 30, 50, 100}, "clip_max", 1, new SettingsActivity.Guard() {
                    public String warn(int max) {
                        int drop = ClipboardHistory.timestamps(a).size() - max;
                        return drop > 0 ? I18n.format("现有记录超出新容量，将永久删除最早的 %d 条剪贴板记录。",drop) : null;
                    }
                });
        a.valueRow(clips, R.drawable.ic_delay, I18n.t("过期时间"), I18n.t("到期自动删除"),
                new String[]{I18n.t("10 分钟"), I18n.t("1 小时"), I18n.t("1 天"), I18n.t("7 天"), I18n.t("永不过期")}, new int[]{10, 60, 1440, 10080, 0}, "clip_ttl", 1, new SettingsActivity.Guard() {
                    public String warn(int minutes) {
                        if (minutes <= 0) return null;
                        long now = System.currentTimeMillis();
                        int drop = 0;
                        for (long t : ClipboardHistory.timestamps(a)) if (now - t >= minutes * 60000L) drop++;
                        return drop > 0 ? I18n.format("有 %d 条剪贴板记录超过新期限，将立即永久删除。",drop) : null;
                    }
                });
        page.addView(clips);
        page.addView(a.header(I18n.t("个人学习")));
        LinearLayout learned=a.card();
        a.clearLearningRow(learned);
        page.addView(learned);
    }

    // —— 快速输入 ——
    private void buildQuick(LinearLayout page) {
        LinearLayout c = a.card();
        final List<String> items = QuickText.list(a);
        for (int i = 0; i < items.size(); i++) {
            final int idx = i;
            a.row(c, R.drawable.ic_text, items.get(i).replace('\n', ' '), null, new View.OnClickListener() {
                public void onClick(View v) { quickDialog(idx); }
            });
        }
        a.row(c, R.drawable.ic_edit, I18n.t("添加常用文本"), items.isEmpty() ? I18n.t("邮箱、手机号、地址等，在键盘顶栏一键输入") : null, new View.OnClickListener() {
            public void onClick(View v) { quickDialog(-1); }
        });
        page.addView(c);
    }

    /** 新增（idx < 0）或编辑一条快速输入 */
    private void quickDialog(final int idx) {
        final List<String> items = QuickText.list(a);
        final EditText f = ui.field(I18n.t("例如 name@example.com"), idx >= 0 ? items.get(idx) : "");
        f.setMinLines(1);
        f.setMaxLines(4);
        PreludeUi.Btn ok = new PreludeUi.Btn(I18n.t("保存"), 1, new Runnable() {
            public void run() {
                String t = f.getText().toString().trim();
                if (t.isEmpty()) return;
                if (idx >= 0) items.set(idx, t); else items.add(t);
                QuickText.save(a, items);
                a.refreshSection(SettingsSection.QUICK);
            }
        });
        if (idx < 0) ui.dialog(I18n.t("添加快速输入"), null, f, new PreludeUi.Btn(I18n.t("取消"), 0, null), ok).show();
        else ui.dialog(I18n.t("编辑快速输入"), null, f, new PreludeUi.Btn(I18n.t("删除"), 0, new Runnable() {
            public void run() { items.remove(idx); QuickText.save(a, items); a.refreshSection(SettingsSection.QUICK); }
        }), new PreludeUi.Btn(I18n.t("取消"), 0, null), ok).show();
    }

    /** 测试振动：分别试两条通道，并显示设备信息，方便判断是哪一环没生效。 */
    private void vibTest() {
        final Haptics h = new Haptics(a);
        final int level = Math.max(1, prefs.getInt("vib", 2));
        LinearLayout body = new LinearLayout(a);
        body.setOrientation(LinearLayout.VERTICAL);
        final TextView info = ui.label("", 14, ui.dim, false);
        info.setLineSpacing(0, 1.22f);
        final Runnable show = new Runnable() {
            public void run() {
                String err = Haptics.lastError;
                info.setText(I18n.t("振动马达：") + (h.hasVibrator() ? I18n.t("有") : I18n.t("未检测到"))
                        + I18n.t("\n强度可调：") + (h.hasAmplitude() ? I18n.t("是") : I18n.t("否（用系统预设效果）"))
                        + I18n.t("\n系统版本：Android ") + android.os.Build.VERSION.RELEASE + "（API " + android.os.Build.VERSION.SDK_INT + "）"
                        + I18n.t("\n机型：") + android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL
                        + I18n.t("\n系统开关：") + Haptics.systemSwitches(a)
                        + I18n.t("\n振动方式：") + new String[]{I18n.t("自动"), I18n.t("系统触感"), I18n.t("马达直驱")}[Math.max(0, Math.min(2, prefs.getInt("vib_mode", 0)))]
                        + I18n.t("，强度 ") + prefs.getInt("vib", 2)
                        + I18n.t("\n键盘最近一次：") + (Haptics.lastTap != null ? Haptics.lastTap : I18n.t("还没有记录（先在键盘上按几个键）"))
                        + (err != null ? I18n.t("\n最近错误：") + err : ""));
            }
        };
        show.run();
        body.addView(info);
        LinearLayout btns = new LinearLayout(a);
        btns.setPadding(0, ui.px(14), 0, 0);
        TextView sys = ui.pillButton(I18n.t("系统触感"), 0, new View.OnClickListener() {
            public void onClick(View v) {
                boolean ok = h.system(v, level);
                if (!ok) Haptics.lastError = I18n.t("系统触感被拒绝（可能关闭了系统触摸反馈）");
                show.run();
            }
        });
        TextView mot = ui.pillButton(I18n.t("马达直驱"), 1, new View.OnClickListener() {
            public void onClick(View v) { h.motor(level); show.run(); }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        lp.rightMargin = ui.px(8);
        btns.addView(sys, lp);
        btns.addView(mot, new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(btns);
        TextView tip = ui.label(I18n.t("哪个按钮有振动，就在\u201c振动方式\u201d里选它。都没有：打开系统设置里的触摸反馈/键盘振动，关闭省电和勿扰后再试。"), 13, ui.dim, false);
        tip.setPadding(0, ui.px(14), 0, 0);
        body.addView(tip);
        ui.dialog(I18n.t("测试振动"), null, body, new PreludeUi.Btn(I18n.t("完成"), 1, null)).show();
    }
}
