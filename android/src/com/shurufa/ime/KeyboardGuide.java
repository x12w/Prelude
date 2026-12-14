package com.shurufa.ime;

import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

/** 引导的调节、试打两页都使用真正的键盘和一块独立的文字区，不连接系统输入框。 */
final class KeyboardGuide implements KeyboardTrial.Host, KeyboardTrial.Observer {
    interface Host {
        void editKeyboard();
        void practiceProgress();
    }

    private final PreludeUi ui;
    private final Host host;
    private final KeyboardGuideState state;
    private final KeyboardTrial trial;
    private final boolean practice, compact, narrow, split, tight;
    private final LinearLayout controls;
    private final ScrollView scroll;
    private final FrameLayout paper;
    private final TextView output;
    private final TextView[] tasks = new TextView[KeyboardGuideState.TASKS.length];
    private final int side;
    private TextView feedback, help;
    private String preview;

    KeyboardGuide(PreludeUi ui, Host host, KeyboardGuideState state, boolean practice,
                  LinearLayout body, ScrollView scroll, LinearLayout keyboard, boolean split) {
        this.ui = ui;
        this.host = host;
        this.state = state;
        this.practice = practice;
        this.scroll = scroll;
        int width = ui.ctx.getResources().getDisplayMetrics().widthPixels;
        side = split ? ui.px(10) : Math.max(ui.px(16), (width - ui.px(600))/2);
        controls = column();
        controls.setPadding(side, ui.px(4), side, ui.px(4));
        body.addView(controls);
        output = ui.label("", 17, ui.text, false);
        output.setSingleLine();
        output.setEllipsize(TextUtils.TruncateAt.START);
        output.setHintTextColor(ui.dim);
        output.setGravity(Gravity.CENTER_VERTICAL);
        trial = new KeyboardTrial(ui, output, this);
        trial.setPrimary(state.primary());
        if (practice) trial.observe(this);
        android.content.res.Configuration config = ui.ctx.getResources().getConfiguration();
        int screen = config.screenHeightDp;
        this.split = split;
        tight = split && config.screenWidthDp < 660;
        // 优先保证最后一排完整可点。高度不足时只滚动选项，横屏左右分栏。
        KeyboardLayout primary = state.drafts.get(state.primary()).page;
        int expected = primary.size.row * primary.rows + primary.size.bottom + KeyboardSize.BAR + KeyboardSize.PAD * 2;
        compact = screen < 660 || split || (practice && screen < 400 + expected);
        narrow = tight || config.screenWidthDp < 350 || config.fontScale > 1.15f;
        paper = touchSurface();
        HandOverlay writing = new HandOverlay(ui.ctx, trial.keys);
        writing.setHint("在这里试写");
        paper.addView(writing);
        paper.setBackground(ui.round(ui.card, 20));
        trial.keys.setInkListener(new Runnable() { public void run() { writing.invalidate(); } });
        trial.keys.setShapeListener(new Runnable() { public void run() { updatePaper(); } });
        LinearLayout.LayoutParams inset = new LinearLayout.LayoutParams(-1, ui.px(138));
        inset.setMargins(side, ui.px(2), side, ui.px(6));
        keyboard.addView(paper, inset);
        fitHeight(ui.px(screen));

        LinearLayout field = row();
        field.setBackground(ui.round(ui.field, 22));
        field.setPadding(ui.px(16), 0, 0, 0);
        field.addView(output, new LinearLayout.LayoutParams(0, -1, 1));
        ImageView clear = ui.icon(R.drawable.ic_close, ui.dim, 20);
        clear.setPadding(ui.px(12), ui.px(12), ui.px(12), ui.px(12));
        clear.setBackground(ui.ripple(ui.round(ui.field, 22)));
        clear.setContentDescription("清空试打内容");
        clear.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (practice) exercise(state.task());
                else trial.clear();
            }
        });
        field.addView(clear, new LinearLayout.LayoutParams(ui.px(44), ui.px(44)));
        LinearLayout group = row();
        group.setPadding(side, ui.px(4), side, ui.px(7));
        group.addView(field, new LinearLayout.LayoutParams(0, -2, 1));
        if (!practice) {
            TextView edit = ui.pillButton("编辑布局", 2, new View.OnClickListener() {
                public void onClick(View v) { host.editKeyboard(); }
            });
            edit.setPadding(ui.px(10), 0, ui.px(10), 0);
            edit.setMinHeight(ui.px(44));
            edit.setTextSize(14);
            edit.setCompoundDrawablePadding(ui.px(5));
            edit.setCompoundDrawables(ui.glyph(R.drawable.ic_tune, ui.accent, 17), null, null, null);
            edit.setContentDescription("编辑布局，调整按键排布、宽度和留白");
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
            lp.leftMargin = ui.px(8);
            group.addView(edit, lp);
        }
        keyboard.addView(group);
        FrameLayout dock = touchSurface();
        dock.addView(trial.dock, new FrameLayout.LayoutParams(-1, -2));
        keyboard.addView(dock, new LinearLayout.LayoutParams(-1, -2));
        if (practice) exercise(state.task());
        else refresh();
    }

    void fitHeight(int available) {
        int limit = Math.max(ui.px(134), available - ui.px(split ? 56 : 298));
        trial.dock.setPreviewLimit(limit);
        int height = Math.min(ui.px(138), Math.max(ui.px(36), limit - ui.px(128)));
        LinearLayout.LayoutParams inset = (LinearLayout.LayoutParams) paper.getLayoutParams();
        if (inset.height != height) {
            inset.height = height;
            paper.setLayoutParams(inset);
        }
    }

    private FrameLayout touchSurface() {
        // 矮窗口可上下滚动整页。仅在键盘、书写区内部让上滑符号和笔画获得完整事件序列。
        return new FrameLayout(ui.ctx) {
            @Override public boolean dispatchTouchEvent(MotionEvent event) {
                if (event.getActionMasked() == MotionEvent.ACTION_DOWN)
                    getParent().requestDisallowInterceptTouchEvent(true);
                return super.dispatchTouchEvent(event);
            }
        };
    }

    void close() { trial.close(); }

    private LinearLayout column() {
        LinearLayout c = new LinearLayout(ui.ctx);
        c.setOrientation(LinearLayout.VERTICAL);
        return c;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(ui.ctx);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private void share(LinearLayout row, View child, int gap) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
        if (row.getChildCount() > 0) lp.leftMargin = ui.px(gap);
        row.addView(child, lp);
    }

    private TextView option(String text, boolean selected, View.OnClickListener click) {
        TextView t = ui.label(text, tight ? 12 : 14, selected ? ui.onAccent : ui.text, true);
        t.setBackground(ui.ripple(ui.round(selected ? ui.accent : ui.card, 20)));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(ui.px(42));
        if (tight) {
            t.setMaxLines(1);
            t.setPadding(ui.px(3), 0, ui.px(3), 0);
            t.setAutoSizeTextTypeUniformWithConfiguration(ui.px(10), ui.px(14), 1,
                    android.util.TypedValue.COMPLEX_UNIT_PX);
        }
        t.setSelected(selected);
        t.setOnClickListener(click);
        return t;
    }

    private void show(String mode) {
        preview = mode;
        trial.show(state.drafts.get(mode).page);
        updatePaper();
    }

    private void updatePaper() {
        paper.setVisibility(trial.keys.isFullHand() && trial.keys.onKeyboard() ? View.VISIBLE : View.GONE);
    }

    public void switchKeyboard(String mode) {
        if (practice) {
            show(mode);
            help.setText(instruction());
        } else {
            state.select(mode);
            refresh();
        }
    }

    public void chooseKeyboard() {
        ui.choice(practice ? "试打键盘" : "选择键盘", KeyboardLayout.NAMES,
                KeyboardLayout.index(preview), new PreludeUi.OnPick() {
            public void pick(int index) { switchKeyboard(KeyboardLayout.MODES[index]); }
        }).show();
    }

    private void refresh() {
        final KeyboardLayout page = state.page();
        controls.removeAllViews();
        show(page.mode);
        trial.setHint(narrow ? "试打" : "试打，下一步保存");
        LinearLayout modes = row();
        for (int i = 0; i < 3; i++) {
            final int index = i;
            boolean selected = i == Math.min(2, KeyboardLayout.index(page.mode));
            String name = i == 0 ? "全键" : i == 1 ? "九键" : selected ? page.name() : "更多";
            LinearLayout chip = row();
            chip.setGravity(Gravity.CENTER);
            chip.setMinimumHeight(ui.px(48));
            chip.setSelected(selected);
            chip.setBackground(ui.ripple(ui.round(selected ? ui.tonal : ui.card, 18)));
            chip.setContentDescription(i == 2 ? (selected ? page.name() + "，" : "") + "更多键盘" : KeyboardLayout.NAMES[i]);
            if (i < 2 && !tight) {
                LinearLayout.LayoutParams icon = new LinearLayout.LayoutParams(ui.px(31), ui.px(24));
                icon.rightMargin = ui.px(5);
                chip.addView(new KeyboardArt(ui, KeyboardLayout.MODES[i], false), icon);
            }
            if (tight && selected && i == 2 && name.equals("全屏手写")) name = "全屏";
            TextView label = ui.label(name, tight ? 13 : 15, selected ? ui.onTonal : ui.text, true);
            if (i == 2) label.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_layout_down, ui.dim, 17), null);
            chip.addView(label);
            chip.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) {
                    if (index == 2) chooseKeyboard(); else switchKeyboard(KeyboardLayout.MODES[index]);
                }
            });
            share(modes, chip, 6);
        }
        controls.addView(modes);
        LinearLayout mappings = row();
        mappings.setPadding(0, ui.px(9), 0, ui.px(8));
        share(mappings, picker("键位预设", page.presetName(), new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice("键位预设", KeyboardLayout.PRESETS, page.preset(), new PreludeUi.OnPick() {
                    public void pick(final int index) {
                        Runnable change = new Runnable() {
                            public void run() { page.presetCells(index); refresh(); }
                        };
                        replace(page.preset()<0, "键位", change);
                    }
                }).show();
            }
        }), 8);
        share(mappings, picker("符号预设", page.symbols.shortName(), new View.OnClickListener() {
            public void onClick(View v) {
                KeyboardSymbolPicker.presets(ui, page, new PreludeUi.OnPick() {
                    public void pick(final int index) {
                        Runnable change = new Runnable() {
                            public void run() { page.symbols.apply(index); refresh(); }
                        };
                        replace(page.symbols.customized(), "符号映射", change);
                    }
                });
            }
        }), 8);
        controls.addView(mappings);
        if (SeparatorKey.supported(page.mode)) {
            LinearLayout row=picker("分词键",SeparatorKey.summary(page),new View.OnClickListener() {
                public void onClick(View v) {
                    ui.choice("分词键",SeparatorKey.choices(page),SeparatorKey.position(page),new PreludeUi.OnPick() {
                        public void pick(int index) {
                            if (SeparatorKey.place(page,index)) refresh();
                            else android.widget.Toast.makeText(ui.ctx,"请在键盘自定义中为分词键留出空间",android.widget.Toast.LENGTH_SHORT).show();
                        }
                    }).show();
                }
            });
            LinearLayout.LayoutParams slot=new LinearLayout.LayoutParams(-1,-2);
            slot.bottomMargin=ui.px(8);
            controls.addView(row,slot);
        }
        LinearLayout card = column();
        card.setBackground(ui.round(ui.card, 20));
        card.setPadding(ui.px(10), ui.px(5), ui.px(10), ui.px(6));
        controls.addView(card);
        LinearLayout height = row();
        height.setMinimumHeight(ui.px(48));
        height.addView(ui.label("行高", 14, ui.text, true));
        final TextView value = ui.label(page.size.row + " dp", 14, ui.accent, true);
        value.setGravity(Gravity.END);
        SeekBar slider = new SeekBar(ui.ctx);
        slider.setMax(KeyboardSize.MAX_ROW - KeyboardSize.MIN_ROW);
        slider.setProgress(page.size.row - KeyboardSize.MIN_ROW);
        slider.setProgressTintList(ColorStateList.valueOf(ui.accent));
        slider.setThumbTintList(ColorStateList.valueOf(ui.accent));
        slider.setContentDescription("按键行高");
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onProgressChanged(SeekBar s,int progress,boolean user) {
                if (!user) return;
                state.setRow(KeyboardSize.MIN_ROW + progress);
                value.setText(page.size.row + " dp");
                trial.dock.setSize(page.size);
            }
            public void onStartTrackingTouch(SeekBar s) { }
            public void onStopTrackingTouch(SeekBar s) { }
        });
        height.addView(slider, new LinearLayout.LayoutParams(0, ui.px(46), 1));
        height.addView(value);
        card.addView(height);
        LinearLayout gestures = row();
        TextView gesture = ui.label(tight ? "符号手势" : "手势", 14, ui.text, true);
        gesture.setPadding(0, 0, ui.px(8), tight ? ui.px(5) : 0);
        if (tight) card.addView(gesture); else gestures.addView(gesture);
        for (int i = 0; i < KeyboardSymbols.BATCH.length; i++) {
            final int index = i;
            boolean active = i == page.symbols.gestures();
            TextView chip = option(KeyboardSymbols.BATCH[i], active, new View.OnClickListener() {
                public void onClick(View v) { page.symbols.gestures(index); refresh(); }
            });
            chip.setContentDescription("符号手势，" + KeyboardSymbols.BATCH[i]);
            if (!active) chip.setBackground(ui.ripple(ui.round(ui.field, 18)));
            share(gestures, chip, 3);
        }
        card.addView(gestures);
    }

    private LinearLayout picker(String title, String name, View.OnClickListener click) {
        LinearLayout box = row();
        box.setPadding(ui.px(tight ? 7 : 13), ui.px(9), ui.px(tight ? 4 : 10), ui.px(10));
        box.setBackground(ui.ripple(ui.round(ui.card, 18)));
        LinearLayout labels = column();
        labels.addView(ui.label(tight ? title.substring(0,2) : title, 12, ui.dim, false));
        String display = tight ? name.replace("输入法","").replace("键盘","").replace("闻弦默认","闻弦") : name;
        TextView label = ui.label(display, tight ? 13 : 16, ui.text, true);
        label.setPadding(0, ui.px(3), 0, 0);
        labels.addView(label);
        share(box, labels, 0);
        box.addView(ui.icon(R.drawable.ic_layout_down, ui.dim, 18));
        box.setContentDescription(title + "，" + name);
        box.setOnClickListener(click);
        return box;
    }

    private void replace(boolean custom, String what, Runnable change) {
        if (!custom) { change.run(); return; }
        ui.dialog("替换自定义" + what + "？", "仅替换" + state.page().name() + "的" + what + "。点下一步后保存。",
                null, new PreludeUi.Btn("取消", 0, null), new PreludeUi.Btn("替换", 1, change)).show();
    }

    void exercise(int index) {
        state.practice(index, state.passed());
        trial.clear();
        controls.removeAllViews();
        LinearLayout tabs = row();
        for (int i = 0; i < tasks.length; i++) {
            final int n = i;
            tasks[i] = option(KeyboardGuideState.TASKS[i], i==index, new View.OnClickListener() {
                public void onClick(View v) { if (state.task() != n) exercise(n); }
            });
            share(tabs, tasks[i], 4);
        }
        controls.addView(tabs);
        LinearLayout card = compact ? row() : column();
        int pad = ui.px(compact ? 7 : 16);
        card.setPadding(pad, pad, pad, pad);
        card.setBackground(ui.round(ui.card, 22));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.px(compact ? 6 : 14);
        controls.addView(card, lp);
        String target = KeyboardGuideState.TARGETS[index];
        if (!compact) card.addView(ui.label("试着输入", 14, ui.dim, false));
        TextView sample = ui.label(target, compact ? 20 : 30, ui.accent, true);
        sample.setContentDescription("试着输入 " + target);
        sample.setPadding(0, ui.px(5), compact ? ui.px(12) : 0, ui.px(8));
        card.addView(sample);
        show(state.trialMode());
        if (index == KeyboardGuideState.DIGITS) trial.keys.showNumbers();
        else if (index == KeyboardGuideState.SYMBOLS) trial.keys.showCommonSymbols();
        help = ui.label(instruction(), compact ? 13 : 14, ui.text, false);
        help.setLineSpacing(0, 1.16f);
        if (compact) {
            share(card, help, 0);
            feedback = help;
        } else {
            card.addView(help);
            feedback = ui.label("", 14, ui.dim, true);
            feedback.setPadding(ui.px(6), ui.px(14), ui.px(6), ui.px(8));
            controls.addView(feedback);
        }
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        trial.setHint("在键盘上试试");
        typed("", false);
        scroll.scrollTo(0, 0);
    }

    private String instruction() {
        switch (state.task()) {
            case KeyboardGuideState.ENGLISH:
                return preview.equals("english") ? "直接输入字母，大小写都可以。" : "点中英切换键，再输入英文。";
            case KeyboardGuideState.DIGITS:
                return state.drafts.get(preview).page.cells.containsKey("NUM") ?
                        "试试九格数字键盘。平时按 123 就能打开。" : "试试九格数字键盘。平时可以从符号页打开。";
            case KeyboardGuideState.SYMBOLS:
                return "依次输入问号、叹号，全角或半角都可以。";
            default:
                if (preview.equals("english")) return "先切换到中文键盘。";
                if (preview.equals("qwerty")) return "输入 nihao，再点选“你好”。";
                if (preview.equals("t9")) return "依次点 6 4 4 2 6，再点选“你好”。";
                if (preview.equals("wubi")) return "输入 wqvb，再点选“你好”。";
                return "依次写出两个字，点选候选字确认。";
        }
    }

    public void typed(String text, boolean composing) {
        int before = state.passed();
        int result = state.check(text, composing);
        if (before != state.passed() || text.isEmpty()) {
            for (int i = 0; i < tasks.length; i++) {
                String name = KeyboardGuideState.TASKS[i];
                tasks[i].setText(state.done(i) ? name + (tight ? "✓" : " ✓") : name);
                tasks[i].setContentDescription(name + (state.done(i) ? "，已完成" : "，待试打"));
            }
            host.practiceProgress();
        }
        boolean ok = result == KeyboardGuideState.MATCH;
        String tip = ok ? state.allDone() ? "四项都已完成，可以继续试打。" : "输入正确，可以试试下一项。" :
                result == KeyboardGuideState.DIFFERENT ? "和示例有点不同，可删除或清空重试。" :
                result == KeyboardGuideState.MORE ? "继续输入剩下的内容。" : "觉得不顺手？点上一步再调整。";
        if (ok && !state.allDone() && state.next() < 0) tip = "输入正确，还可以点上方标签试试其他项目。";
        if (compact && (result == KeyboardGuideState.WAITING || result == KeyboardGuideState.MORE))
            tip = instruction();
        if (!compact && text.isEmpty() && !composing && state.done(state.task()))
            tip = state.allDone() ? "四项都已完成，可以继续试打。" : "本项已完成，可以重试或试试下一项。";
        feedback.setTextColor(ok ? ui.accent : ui.dim);
        if (!tip.contentEquals(feedback.getText())) feedback.setText(tip);
    }
}
