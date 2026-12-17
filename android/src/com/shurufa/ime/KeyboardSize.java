package com.shurufa.ime;

import android.content.SharedPreferences;

/** 停靠键盘的尺寸。保存的是与屏幕无关的偏好，窗口太小时只限制当次布局。 */
final class KeyboardSize {
    static final int MIN_ROW = 44, BASE_ROW = 54, MAX_ROW = 72;
    static final int MIN_WIDTH = 75, MAX_BOTTOM = 64;
    static final int LEFT = 0, CENTER = 1, RIGHT = 2;
    static final int BAR = 48, PAD = 3;
    static final KeyboardSize DEFAULT = new KeyboardSize(BASE_ROW, 100, 0, CENTER);
    private static final String PREFIX = "keyboard_size_";
    final int row, width, bottom, align;
    // A language switch can briefly share the previous window's row budget.
    // This value is never encoded or written back to the user's preferences.
    final int alignmentRows;

    KeyboardSize(int row, int width, int bottom, int align) {
        this(row,width,bottom,align,1);
    }

    KeyboardSize(int row,int width,int bottom,int align,int alignmentRows) {
        this.alignmentRows=alignmentRows;
        this.row = Math.max(MIN_ROW, Math.min(MAX_ROW, row));
        this.width = Math.max(MIN_WIDTH, Math.min(100, width));
        this.bottom = Math.max(0, Math.min(MAX_BOTTOM, bottom));
        this.align = align == LEFT || align == RIGHT ? align : CENTER;
    }

    static boolean setting(String key) { return key != null && key.startsWith(PREFIX); }

    static KeyboardSize read(SharedPreferences p) {
        return new KeyboardSize(p.getInt(PREFIX+"row", BASE_ROW), p.getInt(PREFIX+"width", 100),
                p.getInt(PREFIX+"bottom", 0), p.getInt(PREFIX+"align", CENTER));
    }

    void save(SharedPreferences p) {
        p.edit().putInt(PREFIX+"row", row).putInt(PREFIX+"width", width)
                .putInt(PREFIX+"bottom", bottom).putInt(PREFIX+"align", align).apply();
    }

    boolean isDefault() { return row == BASE_ROW && width == 100 && bottom == 0; }

    // 每行十个字母，过窄时功能键和九键的四字母标签会挤在一起。
    static int minWidth(int screenDp) {
        return Math.min(100, Math.max(MIN_WIDTH, (int) Math.ceil(27200.0 / Math.max(1, screenDp))));
    }

    int pixelsWide(int available, float density) {
        int min = minWidth(Math.round(available / density));
        return Math.round(available * (Math.max(min, width) / 100f));
    }

    int leftInset(int free) { return align == LEFT ? 0 : align == RIGHT ? free : free / 2; }

    static int heightLimit(int screenDp) { return Math.max(180,screenDp-60); }

    /** Leave room for the host editor. In a short landscape window reduce the
     * reserve before sacrificing the preview or making the rows too small. */
    static int dockPreview(int available,float dp,int rows) {
        int room=available-Math.round((28+BAR+2*PAD+rows*26)*dp);
        return room<Math.round(34*dp) ? 0 : Math.min(Math.round(42*dp),room);
    }

    /** Share the available height between the two window modes. On short
     * screens, give up spare drag range before shrinking the keys. */
    static final class WindowFit {
        final int grip,preview,keyboard,expanded;

        WindowFit(int height,float dp,int rows,boolean movable,boolean showPreview) {
            int minimum=Math.round((BAR+2*PAD+30*rows)*dp);
            int travel=movable ? Math.round(8*dp) : 0;
            boolean compact=height<minimum+travel+Math.round((26+42)*dp);
            grip=movable ? Math.round((compact ? 24 : 26)*dp) : 0;
            int spare=height-grip-minimum-travel;
            preview=showPreview && spare>=Math.round(34*dp) ? Math.min(spare,Math.round(42*dp)) : 0;
            int space=height-grip-preview;
            int preferred=Math.round((BAR+2*PAD+32*rows)*dp);
            int reserve=movable ? Math.max(travel,Math.min(Math.round(36*dp),space-preferred)) : 0;
            keyboard=space-Math.max(0,Math.min(reserve,space-minimum));
            // After an explicit resize the user can spend the extra drag room on taller keys.
            expanded=Math.max(keyboard,space-travel);
        }
    }

    /** 高度不足时先减少底部留白，再压缩按键行。候选栏独立保留。 */
    float rowPixels(int rows, float dp, int limit) {
        float budget = limit - (BAR + PAD * 2) * dp;
        return Math.min(row * dp, Math.max(20 * dp, budget / Math.max(rows,alignmentRows)));
    }

    int dockBottom(int budgetRows,float visibleRow,float dp,int limit) {
        return bottomPixels((int)((BAR+2*PAD)*dp+visibleRow*budgetRows),dp,limit);
    }

    int bottomPixels(int keysHeight, float dp, int limit) {
        return Math.min(Math.round(bottom * dp), Math.max(0, limit - keysHeight));
    }
}
