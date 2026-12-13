package com.shurufa.ime;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

/** 停靠键盘实尺试打。滑动、换肤只改本页草稿，点保存后才写设置。 */
public final class KeyboardSizeActivity extends Activity {
    private PreludeUi ui;
    private SharedPreferences prefs;
    private KeyboardSize size;
    private Skin.Profile profile;
    private KeyboardTrial trial;
    private LinearLayout controls, alignment, quick;
    private TextView restore;
    private int tab, minimumWidth, currentItem;
    private boolean compact, dense;
    private static final int ROW = 0, WIDTH = 1, BOTTOM = 2;
    private static final String[] ITEMS = {"按键行高", "键盘宽度", "底部留白", "对齐方式", "按键样式", "主题配色", "恢复默认尺寸", "还原当前方案"};
    private static final String[] POSITIONS = {"靠左", "居中", "靠右"};

    @Override protected void onCreate(Bundle saved) {
        ui = new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(saved);
        prefs = getSharedPreferences("settings", MODE_PRIVATE);
        size = KeyboardSize.read(prefs);
        String id = Skin.activeId(this);
        if (saved != null) {
            size = new KeyboardSize(saved.getInt("row"), saved.getInt("width"), saved.getInt("bottom"), saved.getInt("align"));
            id = saved.getString("profile", id);
            tab = saved.getInt("tab");
            currentItem = saved.getInt("item", tab == 0 ? ROW : 4);
        }
        profile = Skin.get(this, id);
        if (profile == null) profile = Skin.get(this, Skin.DEFAULT);
        int w = getResources().getConfiguration().screenWidthDp;
        int h = getResources().getConfiguration().screenHeightDp;
        minimumWidth = KeyboardSize.minWidth(w);
        compact = h < 635;
        dense = h < 708;
        getWindow().setStatusBarColor(ui.bg);
        getWindow().getDecorView().setSystemUiVisibility(ui.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | 0x10);
        LinearLayout page = column();
        page.setBackgroundColor(ui.bg);
        page.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView output = ui.label("", 17, ui.text, false);
        output.setHint(compact ? "试打" : "在下方键盘试打");
        trial = new KeyboardTrial(ui, output, size, profile);
        useProfile(profile, false);
        // 横屏把调节项和试打文字移到键盘上方，保留键盘实尺与所有滑动手势。
        if (compact) {
            boolean wide = w >= 540;
            quick = line();
            page.addView(toolbar(output, wide), new LinearLayout.LayoutParams(-1, -2));
            if (!wide) {
                quick.setPadding(ui.px(12), 0, ui.px(12), ui.px(4));
                page.addView(quick, new LinearLayout.LayoutParams(-1, -2));
            }
            drawQuick();
            page.addView(new View(this), new LinearLayout.LayoutParams(-1, 0, 1));
            page.addView(trial.dock, new LinearLayout.LayoutParams(-1, -2));
            setContentView(page);
            return;
        }
        page.addView(toolbar(output, false), contentWidth(w));
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setFadingEdgeLength(ui.px(12));
        LinearLayout body = column();
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        controls = column();
        controls.setPadding(ui.px(16), dense ? 0 : ui.px(5), ui.px(16), dense ? 0 : ui.px(10));
        body.addView(controls, contentWidth(w));
        scroll.addView(body);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        page.addView(field(output), contentWidth(w));
        page.addView(trial.dock, new LinearLayout.LayoutParams(-1, -2));
        drawControls();
        setContentView(page);
    }

    private LinearLayout.LayoutParams contentWidth(int w) {
        return new LinearLayout.LayoutParams(w > 640 ? ui.px(640) : -1, -2);
    }

    private LinearLayout column() {
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        return column;
    }

    private LinearLayout line() {
        LinearLayout line = new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);
        return line;
    }

    private ImageView action(int icon, String label, View.OnClickListener onClick) {
        ImageView v = ui.icon(icon, ui.dim, 22);
        int pad = ui.px(13);
        v.setPadding(pad, pad, pad, pad);
        v.setLayoutParams(new LinearLayout.LayoutParams(ui.px(48), ui.px(48)));
        v.setContentDescription(label);
        v.setBackground(ui.ripple(null));
        v.setOnClickListener(onClick);
        return v;
    }

    private LinearLayout toolbar(TextView output, boolean wide) {
        LinearLayout bar = line();
        bar.setPadding(ui.px(4), ui.px(5), ui.px(16), ui.px(5));
        bar.addView(action(R.drawable.ic_back, "返回，不保存", new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        }));
        if (wide) bar.addView(quick, new LinearLayout.LayoutParams(0, -2, 1.8f));
        bar.addView(compact ? field(output) : ui.label("键盘尺寸", 21, ui.text, true),
                new LinearLayout.LayoutParams(0, -2, 1));
        TextView save = ui.pillButton("保存", 1, new View.OnClickListener() {
            public void onClick(View v) {
                size.save(prefs);
                if (!profile.id.equals(Skin.activeId(KeyboardSizeActivity.this)))
                    Skin.activate(KeyboardSizeActivity.this, profile.id);
                setResult(RESULT_OK);
                finish();
            }
        });
        int pad = ui.px(compact ? 10 : 20);
        save.setPadding(pad, ui.px(8), pad, ui.px(8));
        save.setMinHeight(ui.px(40));
        bar.addView(save);
        return bar;
    }

    private LinearLayout field(TextView output) {
        LinearLayout shell = line();
        if (compact) shell.setPadding(ui.px(8), 0, ui.px(8), 0);
        else shell.setPadding(ui.px(16), ui.px(dense ? 3 : 6), ui.px(16), ui.px(dense ? 5 : 10));
        LinearLayout field = line();
        field.setBackground(ui.round(ui.field, 20));
        output.setSingleLine(true);
        output.setEllipsize(TextUtils.TruncateAt.START);
        output.setSaveEnabled(false);
        output.setHintTextColor(ui.dim);
        output.setGravity(Gravity.CENTER_VERTICAL);
        output.setPadding(ui.px(16), ui.px(8), 0, ui.px(8));
        output.setMinHeight(ui.px(48));
        field.addView(output, new LinearLayout.LayoutParams(0, -2, 1));
        field.addView(action(R.drawable.ic_close, "清空试打内容", new View.OnClickListener() {
            public void onClick(View v) { trial.clear(); }
        }));
        shell.addView(field, new LinearLayout.LayoutParams(-1, -2));
        return shell;
    }

    private LinearLayout choices(String[] names, int selected, final PreludeUi.OnPick listener) {
        LinearLayout options = line();
        options.setBackground(ui.round(ui.field, 22));
        int p = ui.px(3);
        options.setPadding(p, p, p, p);
        for (int i = 0; i < names.length; i++) {
            final int index = i;
            TextView option = ui.label(names[i], 14, ui.dim, true);
            option.setGravity(Gravity.CENTER);
            option.setMinHeight(ui.px(38));
            option.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { listener.pick(index); }
            });
            options.addView(option, new LinearLayout.LayoutParams(0, -2, 1));
        }
        choose(options, selected);
        return options;
    }

    private void choose(LinearLayout group, int index) {
        for (int i = 0; i < group.getChildCount(); i++) {
            TextView option = (TextView) group.getChildAt(i);
            boolean selected = i == index;
            option.setSelected(selected);
            option.setTextColor(selected ? ui.accent : ui.dim);
            option.setBackground(ui.ripple(selected ? ui.round(ui.surface, 20) : null));
        }
    }

    private void drawControls() {
        controls.removeAllViews();
        LinearLayout head = line();
        head.addView(choices(new String[]{"尺寸", "样式"}, tab, new PreludeUi.OnPick() {
            public void pick(int i) { if (tab != i) { tab = i; drawControls(); } }
        }), new LinearLayout.LayoutParams(0, -2, 1));
        restore = ui.pillButton(tab == 0 ? "恢复默认" : "还原方案", 0, new View.OnClickListener() {
            public void onClick(View v) {
                if (tab == 0) {
                    size = KeyboardSize.DEFAULT;
                    trial.dock.setSize(size);
                } else useProfile(Skin.get(KeyboardSizeActivity.this, Skin.activeId(KeyboardSizeActivity.this)), true);
                drawControls();
            }
        });
        restore.setTextSize(14);
        restore.setPadding(ui.px(16), 0, ui.px(4), 0);
        head.addView(restore);
        controls.addView(head);
        LinearLayout card = column();
        card.setBackground(ui.round(ui.card, 24));
        card.setPadding(ui.px(16), ui.px(dense ? 2 : 6), ui.px(16), ui.px(dense ? 6 : 12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = ui.px(dense ? 4 : 10);
        controls.addView(card, lp);
        if (tab == 0) {
            for (int item = ROW; item <= BOTTOM; item++) card.addView(slider(item));
            LinearLayout position = line();
            position.setMinimumHeight(ui.px(dense ? 44 : 52));
            position.addView(ui.label("对齐方式", 15, ui.text, true));
            alignment = alignmentChoices();
            LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(0, -2, 1);
            gap.leftMargin = ui.px(10);
            position.addView(alignment, gap);
            card.addView(position);
            refreshSize();
        } else {
            drawStyles(card);
        }
    }

    private LinearLayout alignmentChoices() {
        return choices(POSITIONS, size.align, new PreludeUi.OnPick() {
            public void pick(int align) {
                size = new KeyboardSize(size.row, size.width, size.bottom, align);
                choose(alignment, align);
                refreshSize();
            }
        });
    }

    private LinearLayout slider(final int item) {
        final String name = ITEMS[item];
        final int min = item == ROW ? KeyboardSize.MIN_ROW : item == WIDTH ? minimumWidth : 0;
        int max = item == ROW ? KeyboardSize.MAX_ROW : item == WIDTH ? 100 : KeyboardSize.MAX_BOTTOM;
        int value = item == ROW ? size.row : item == WIDTH ? Math.max(size.width, minimumWidth) : size.bottom;
        LinearLayout block = line();
        block.setMinimumHeight(ui.px(dense ? 48 : 56));
        if (!compact) block.addView(ui.label(name, 15, ui.text, true));
        final TextView number = ui.label("", 14, ui.accent, true);
        number.setGravity(Gravity.END);
        number.setFontFeatureSettings("tnum");
        number.setMinWidth((int) Math.ceil(number.getPaint().measureText("100 dp")));
        final String unit = item == WIDTH ? "%" : " dp";
        number.setText(value + unit);
        SeekBar slider = new SeekBar(this);
        slider.setMax(max - min);
        slider.setProgress(value - min);
        slider.setEnabled(max > min);
        slider.setProgressTintList(ColorStateList.valueOf(ui.accent));
        slider.setProgressBackgroundTintList(ColorStateList.valueOf(PreludeUi.blend(ui.card, ui.accent, .70f)));
        slider.setThumbTintList(ColorStateList.valueOf(ui.accent));
        slider.setContentDescription(name + " " + value + unit);
        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            public void onStartTrackingTouch(SeekBar bar) { }
            public void onStopTrackingTouch(SeekBar bar) { }
            public void onProgressChanged(SeekBar bar, int progress, boolean user) {
                int v = progress + min;
                number.setText(v + unit);
                bar.setContentDescription(name + " " + v + unit);
                size = new KeyboardSize(item == ROW ? v : size.row, item == WIDTH ? v : size.width,
                        item == BOTTOM ? v : size.bottom, size.align);
                refreshSize();
            }
        });
        block.addView(slider, new LinearLayout.LayoutParams(0, ui.px(48), 1));
        block.addView(number);
        return block;
    }

    private void refreshSize() {
        trial.dock.setSize(size);
        boolean movable = Math.max(minimumWidth, size.width) < 100;
        if (alignment != null) {
            alignment.setAlpha(movable ? 1 : .46f);
            for (int i = 0; i < alignment.getChildCount(); i++) alignment.getChildAt(i).setEnabled(movable);
        }
        if (!compact) setRestoreEnabled(!size.isDefault() || size.align != KeyboardSize.CENTER);
    }

    private void setRestoreEnabled(boolean enabled) {
        restore.setEnabled(enabled);
        restore.setTextColor(enabled ? ui.accent : ui.dim);
        restore.setAlpha(enabled ? 1 : .58f);
    }

    private void drawStyles(LinearLayout card) {
        TextView label = ui.label("按键样式", 15, ui.text, true);
        label.setPadding(0, ui.px(10), 0, ui.px(10));
        card.addView(label);
        final int style = profile.style;
        card.addView(choices(Skin.STYLES, profile.builtin() ? style : -1, new PreludeUi.OnPick() {
            public void pick(int i) {
                useProfile(Skin.get(KeyboardSizeActivity.this, Skin.presetId(i, profile.palette)), true);
                drawControls();
            }
        }));
        LinearLayout palette = line();
        palette.setPadding(0, ui.px(18), 0, ui.px(6));
        palette.addView(ui.label("主题配色", 15, ui.text, true), new LinearLayout.LayoutParams(0, -2, 1));
        TextView name = ui.label(profile.builtin() ? PreludeUi.COLORS[profile.palette] : profile.name, 14, ui.dim, false);
        name.setMaxWidth(ui.px(150));
        name.setMaxLines(1);
        name.setEllipsize(TextUtils.TruncateAt.END);
        palette.addView(name);
        card.addView(palette);
        card.addView(LookPicker.swatches(this, ui, style, profile.builtin() ? profile.palette : -1, new LookPicker.OnPick() {
            public void pick(Skin.Profile p) { useProfile(p, true); drawControls(); }
        }));
        TextView tip = ui.label("保存后，设置页也会使用所选配色。", 13, ui.dim, false);
        tip.setPadding(ui.px(6), ui.px(12), ui.px(6), 0);
        controls.addView(tip);
        setRestoreEnabled(!profile.id.equals(Skin.activeId(this)));
    }

    private void useProfile(Skin.Profile selected, boolean refresh) {
        if (selected == null) return;
        profile = selected;
        if (refresh) trial.preview(profile);
        getWindow().setNavigationBarColor(new PreludeUi(this, profile.palette).keyboard);
    }

    private void drawQuick() {
        quick.removeAllViews();
        alignment = null;
        TextView menu = ui.pillButton(ITEMS[currentItem], 2, new View.OnClickListener() {
            public void onClick(View v) {
                ui.choice("调整键盘", ITEMS, currentItem, new PreludeUi.OnPick() {
                    public void pick(int i) {
                        if (i == 6) { size = KeyboardSize.DEFAULT; currentItem = ROW; }
                        else if (i == 7) {
                            useProfile(Skin.get(KeyboardSizeActivity.this, Skin.activeId(KeyboardSizeActivity.this)), true);
                        } else currentItem = i;
                        tab = currentItem <= 3 ? 0 : 1;
                        drawQuick();
                    }
                }).show();
            }
        });
        menu.setTextSize(14);
        menu.setPadding(ui.px(9), 0, ui.px(9), 0);
        menu.setCompoundDrawables(ui.glyph(R.drawable.ic_tune, ui.onTonal, 16), null, null, null);
        menu.setCompoundDrawablePadding(ui.px(4));
        quick.addView(menu);
        View widget;
        if (currentItem <= BOTTOM) widget = slider(currentItem);
        else if (currentItem == 3) {
            if (Math.max(minimumWidth, size.width) < 100) widget = alignment = alignmentChoices();
            else widget = ui.pillButton("先缩小键盘宽度", 0, new View.OnClickListener() {
                public void onClick(View v) { currentItem = WIDTH; drawQuick(); }
            });
        } else if (currentItem == 4) {
            widget = choices(Skin.STYLES, profile.builtin() ? profile.style : -1, new PreludeUi.OnPick() {
                public void pick(int i) {
                    useProfile(Skin.get(KeyboardSizeActivity.this, Skin.presetId(i, profile.palette)), true);
                    drawQuick();
                }
            });
        } else {
            widget = ui.pillButton(profile.builtin() ? PreludeUi.COLORS[profile.palette] : profile.name, 0, new View.OnClickListener() {
                public void onClick(View v) {
                    ui.choice("主题配色", PreludeUi.COLORS, profile.builtin() ? profile.palette : -1, new PreludeUi.OnPick() {
                        public void pick(int i) {
                            useProfile(Skin.get(KeyboardSizeActivity.this, Skin.presetId(profile.style, i)), true);
                            drawQuick();
                        }
                    }).show();
                }
            });
        }
        quick.addView(widget, new LinearLayout.LayoutParams(0, -2, 1));
        refreshSize();
    }

    @Override protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putInt("row", size.row);
        b.putInt("width", size.width);
        b.putInt("bottom", size.bottom);
        b.putInt("align", size.align);
        b.putString("profile", profile.id);
        b.putInt("tab", tab);
        b.putInt("item", compact ? currentItem : tab == 0 ? ROW : 4);
    }

    @Override protected void onDestroy() {
        if (trial != null) trial.close();
        super.onDestroy();
    }
}
