package com.shurufa.ime;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;

import static com.shurufa.ime.PreludeUi.blend;
import static com.shurufa.ime.PresetLooks.*;

/**
 * 风格预设的绘制。键形、图层和底纹都来自 presets.json 生成的 PresetLooks，与桌面、iOS 的
 * prelude_presets.h 使用同一份配方。图层只解析一次，底纹画进一张缓存图。
 */
final class PresetMaterial extends EditionMaterial {
    private static final int PILL=1, MIXED=2, PIXEL=3, CUT=4, DECO=5, SLANT=6, TICKET=7, COOKIE=8, SKETCH=9,
            BLOB=10, PETAL=11, ARCH=12, IVORY=13, NOTE=14, TAPE=15, BRUSH=16, STICKER=17;
    private static final int[][] BLOBS = {{58,34,42,44,50,56,50,66},{46,38,54,34,42,66,58,62},{40,52,60,32,56,68,44,48}};
    private static final int[] SKETCHES = {255,15,15,225,225,15,15,255}, TURNED = {15,255,225,15,15,225,255,15};
    private static final int[] STROKE = {0,55,8,20,40,8,78,22,100,0,90,42,97,60,70,62,46,84,12,96};

    /** 一个图层：操作符、数值、颜色（相对当前键面，绘制时再取值）。 */
    private static final class Layer {
        char op;
        final float[] v = new float[9];
        Tone[] tones;
        float[] at;
        LinearGradient shader;
        int shaderKey;
    }
    private static final class Tone {
        char from, with;
        int mix, alpha = 255;
    }

    private final int preset, row2;
    private final int[] shape, inks;
    private final float[] insets;
    private final boolean dark, quiet;
    private final float dp;
    private final Layer[][] parts = new Layer[5][];
    private final char commandText, enterText, pickText;
    private final Paint ink = new Paint(Paint.ANTI_ALIAS_FLAG), picture = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Path path = new Path(), dash = new Path();
    private final Matrix matrix = new Matrix();
    private final PathMeasure measure = new PathMeasure();
    private final RectF box = new RectF();
    private final float[] radii = new float[8];
    private Bitmap scene;
    private int sceneWidth, sceneHeight;
    // 由 place() 给出，决定分区色和按列变化的键形。
    private float across;
    private int row, column;
    private boolean accented;

    PresetMaterial(PreludeUi ui, Skin skin) {
        super(ui, skin, COLORS[(skin.style - Skin.FIRST_PRESET) * 2 + (ui.dark ? 1 : 0)], ui.accent);
        preset = skin.style - Skin.FIRST_PRESET;
        dark = ui.dark;
        quiet = skin.quiet;
        dp = ui.dp;
        row2 = preset * 2 + (dark ? 1 : 0);
        shape = SHAPES[preset];
        insets = INSETS[preset];
        inks = INKS[row2];
        for (int i = 0; i < parts.length; i++) parts[i] = parse(LAYERS[row2][i]);
        String text = LAYERS[row2][TEXT];
        commandText = text.charAt(0);
        enterText = text.charAt(1);
        pickText = text.charAt(2);
    }

    // 只保留颜色和字体，绘制在 dp 坐标下进行，数值与 presets.json 一致。
    static int accent(int style, boolean dark) { return INKS[(style - Skin.FIRST_PRESET) * 2 + (dark ? 1 : 0)][0]; }
    static int barMuted(int style, boolean dark) { return INKS[(style - Skin.FIRST_PRESET) * 2 + (dark ? 1 : 0)][1]; }
    static int[] palette(int style, boolean dark) { return COLORS[(style - Skin.FIRST_PRESET) * 2 + (dark ? 1 : 0)]; }

    @Override float radius(RectF r) { return Math.min(shape[KEY_RADIUS] * dp, Math.min(r.width(), r.height()) * .5f); }
    @Override Typeface type(boolean small) {
        switch (shape[FONT]) {
            case 1: return small ? BOOK : SERIF;
            case 2: return TYPE;
            case 3: return ROUND;
            case 4: return Typeface.DEFAULT_BOLD;
            default: return small ? PreludeUi.MEDIUM : Typeface.DEFAULT;
        }
    }
    @Override void place(float across, int row, String code) {
        this.across = across;
        this.row = row;
        column = (int) (across * 10);
        accented = "SHIFT".equals(code) || "DEL".equals(code) || "d".equals(code) || "g".equals(code);
    }
    @Override int surface(int row, boolean function, boolean highlight, String code, boolean pressed) {
        int face = highlight ? accent : function ? colors[EditionLooks.MOD] : colors[EditionLooks.KEY];
        if (!function && !highlight && !"SPACE".equals(code)) {
            if (shape[FACES] == 1 && accented) face = inks[2];
            else if (shape[FACES] == 2 && column % 4 > 0) face = inks[1 + column % 4];
            else if (shape[FACES] == 3) face = inks[2 + Math.max(0, Math.min(7, (int) (across * 8)))];
        }
        return pressed ? blend(face, highlight ? colors[EditionLooks.ON] : accent, highlight ? .12f : .16f) : face;
    }
    @Override int foreground(boolean function, boolean highlighted) {
        return highlighted ? letter(enterText, 0, 0) : function ? letter(commandText, 0, 0) : colors[EditionLooks.INK];
    }
    @Override int hint() { return blend(colors[EditionLooks.MUTED], colors[EditionLooks.INK], .78f); }
    @Override int chosen() { return letter(pickText, 0, 0); }
    @Override int barInk() { return colors[EditionLooks.DECK_INK]; }
    @Override int barMuted() { return inks[1]; }
    @Override void bar(Canvas c, float width, float height) { }

    @Override void press(Canvas c, RectF r, float progress) {
        float s = 1 - .028f * progress;
        c.translate(0, .8f * dp * progress);
        c.scale(s, s, r.centerX(), r.centerY());
    }

    // —— 颜色与图层 ——
    private int letter(char s, int face, int text) {
        switch (s) {
            case 'f': return face;
            case 'k': return colors[EditionLooks.KEY];
            case 'm': return colors[EditionLooks.MOD];
            case 'a': return accent;
            case 'o': return colors[EditionLooks.ON];
            case 'i': return colors[EditionLooks.INK];
            case 'u': return colors[EditionLooks.MUTED];
            case 'd': return colors[EditionLooks.DECK];
            case 'b': return colors[EditionLooks.BASE];
            case 'e': return colors[EditionLooks.EDGE];
            case 's': return colors[EditionLooks.SIDE];
            case 't': return text;
            case 'w': return 0xFFFFFFFF;
            case 'c': return 0xFF111824;
            case 'r': return inks[2 + Math.max(0, Math.min(2, row))];
            case '0': case '1': case '2': return inks[2 + s - '0'];
            default: return 0xFF000000;
        }
    }
    private int tone(Tone t, int face, int text) {
        int color = letter(t.from, face, text);
        if (t.mix > 0) color = blend(color, letter(t.with, face, text), t.mix * .01f);
        return color & 0xFFFFFF | t.alpha << 24;
    }
    private static Tone tone(String s) {
        Tone t = new Tone();
        t.from = s.charAt(0);
        int star = s.indexOf('*');
        if (star > 0) { t.alpha = Math.round(Float.parseFloat(s.substring(star + 1)) * 2.55f); s = s.substring(0, star); }
        if (s.length() > 2) { t.with = s.charAt(2); t.mix = Integer.parseInt(s.substring(3)); }
        return t;
    }
    private static Layer[] parse(String recipe) {
        if (recipe.isEmpty()) return new Layer[0];
        String[] rows = recipe.split(";");
        Layer[] out = new Layer[rows.length];
        for (int i = 0; i < rows.length; i++) {
            String[] w = rows[i].split(" ");
            Layer l = out[i] = new Layer();
            l.op = w[0].charAt(0);
            if (l.op == 'V' || l.op == 'L') {
                int n = (w.length - 1) / 2;
                boolean tail = Float.parseFloat(w[2 * n]) < 100;
                l.tones = new Tone[tail ? n + 1 : n];
                l.at = new float[l.tones.length];
                for (int j = 0; j < n; j++) { l.tones[j] = tone(w[1 + 2 * j]); l.at[j] = Float.parseFloat(w[2 + 2 * j]) * .01f; }
                if (tail) { l.tones[n] = l.tones[n - 1]; l.at[n] = 1; }
                continue;
            }
            int n = l.op == 'F' ? 4 : l.op == 'P' ? 9 : l.op == 'S' || l.op == 'D' ? 2 : 5;
            for (int j = 0; j < n; j++) l.v[j] = Float.parseFloat(w[1 + j]);
            l.tones = new Tone[w.length - 1 - n];
            for (int j = 0; j < l.tones.length; j++) l.tones[j] = tone(w[1 + n + j]);
            if (l.tones.length > 1) l.at = new float[]{0, 1};
        }
        return out;
    }

    // —— 键形 ——
    private void corners(float a, float b, float c, float d) {
        radii[0] = radii[1] = a; radii[2] = radii[3] = b; radii[4] = radii[5] = c; radii[6] = radii[7] = d;
    }
    private void poly(float... v) {
        path.moveTo(v[0], v[1]);
        for (int i = 2; i < v.length; i += 2) path.lineTo(v[i], v[i + 1]);
        path.close();
    }
    /** r 为整个键（dp 坐标），四个内缩量可以为负。 */
    private boolean form(RectF r, int kind, float radius, int part, float il, float it, float ir, float ib) {
        float x = r.left + il, y = r.top + it, u = r.right - ir, b = r.bottom - ib, w = u - x, h = b - y;
        path.rewind();
        if (w <= 0 || h <= 0) return false;
        float in = Math.min(Math.min(il, ir), Math.min(it, ib)), turn = 0;
        boolean wide = part != LETTER, pick = part == PICK;
        int n = column;
        corners(radius, radius, radius, radius);
        switch (kind) {
            case PIXEL: {
                float q = Math.min(3, Math.min(w, h) * .2f);
                poly(x+q,y,u-q,y,u-q,y+q,u,y+q,u,b-q,u-q,b-q,u-q,b,x+q,b,x+q,b-q,x,b-q,x,y+q,x+q,y+q);
                return true;
            }
            case CUT: {
                float q = Math.min(pick ? 7 : 8, Math.min(w, h) * .4f);
                if (pick) poly(x+q,y,u,y,u,b-q,u-q,b,x,b,x,y+q);
                else poly(x,y,u-q,y,u,y+q,u,b,x+q,b,x,b-q);
                return true;
            }
            case DECO: {
                float q = Math.max(1, Math.min(5, Math.min(w, h) * .3f) - in * .6f);
                poly(x+q,y,u-q,y,u,y+q,u,b-q,u-q,b,x+q,b,x,b-q,x,y+q);
                return true;
            }
            case SLANT: {
                float k = .19438f, m = r.centerY();
                poly(x+(m-y)*k,y,u+(m-y)*k,y,u+(m-b)*k,b,x+(m-b)*k,b);
                return true;
            }
            case TICKET: {
                float q = Math.min(3.6f, h * .12f), c = Math.min(Math.max(0, radius - in), h * .25f), m = r.top + r.height() * .68f;
                corners(c, c, c, c);
                box.set(x, y, u, b);
                path.addRoundRect(box, radii, Path.Direction.CW);
                dash.rewind();
                dash.addCircle(x, m, q, Path.Direction.CW);
                dash.addCircle(u, m, q, Path.Direction.CW);
                path.op(dash, Path.Op.DIFFERENCE);
                return true;
            }
            case COOKIE: {
                float d = 2.6f, a = x + d, c = y + d, W = w - 2 * d, H = h - 2 * d;
                if (in > 2 || W <= 0 || H <= 0) { radius = in > 2 ? Math.max(2, radius - in) : 4; corners(radius, radius, radius, radius); break; }
                int cols = Math.max(2, Math.round(W / 7)), rows = Math.max(2, Math.round(H / 7));
                float p = W / cols, q = H / rows, k = d * 1.3333f;
                path.moveTo(a, c);
                for (int i = 0; i < cols; i++) path.cubicTo(a+i*p, c-k, a+(i+1)*p, c-k, a+(i+1)*p, c);
                for (int i = 0; i < rows; i++) path.cubicTo(a+W+k, c+i*q, a+W+k, c+(i+1)*q, a+W, c+(i+1)*q);
                for (int i = cols; i > 0; i--) path.cubicTo(a+i*p, c+H+k, a+(i-1)*p, c+H+k, a+(i-1)*p, c+H);
                for (int i = rows; i > 0; i--) path.cubicTo(a-k, c+i*q, a-k, c+(i-1)*q, a, c+(i-1)*q);
                path.close();
                return true;
            }
            case TAPE:
                path.moveTo(x, y);
                for (int i = 1; i <= 8; i++) path.lineTo(x + ((i & 1) == 1 ? w * .02f : 0), y + h * i / 8);
                for (int i = 8; i >= 0; i--) path.lineTo(u - ((i & 1) == 1 ? w * .02f : 0), y + h * i / 8);
                path.close();
                matrix.setRotate(-1.5f * Math.min(1, 46 / r.width()), r.centerX(), r.centerY());
                path.transform(matrix);
                return true;
            case BRUSH:
                for (int i = 0; i < STROKE.length; i += 2) {
                    float px = x + w * (.04f + .0096f * STROKE[i]), py = b - 6 + .06f * STROKE[i + 1];
                    if (i == 0) path.moveTo(px, py); else path.lineTo(px, py);
                }
                path.close();
                return true;
            case PILL: { float q = wide && !pick ? 22 : 99; corners(q, q, q, q); break; }
            case MIXED: {
                if (part == ENTER) { corners(14, 99, 99, 14); break; }
                float q = wide ? 99 : n % 3 == 0 ? 8 : n % 3 == 1 ? 18 : radius;
                corners(q, q, q, q);
                break;
            }
            case SKETCH:
                for (int i = 0; i < 8; i++) radii[i] = ((n & 1) == 1 ? TURNED : SKETCHES)[i] * ((i & 1) == 1 ? h : w) / 270;
                if ((n & 1) == 1) turn = -.6f;
                break;
            case BLOB:
                if (pick) corners(14, 9, 16, 8);
                else if (wide) corners(20, 13, 22, 12);
                else for (int i = 0; i < 8; i++) radii[i] = BLOBS[n % 3][i] * ((i & 1) == 1 ? h : w) * .01f;
                break;
            case PETAL: if (pick) corners(14, 4, 14, 4); else corners(17, 5, 17, 5); break;
            case ARCH: if (pick) corners(13, 13, 3, 3); else corners(17, 17, 4, 4); break;
            case IVORY: corners(1.5f, 1.5f, radius, radius); break;
            case NOTE:
                corners(1, 1, 9, 1); radii[5] = 3;
                if (!wide) turn = n % 4 == 1 ? 1.3f : n % 4 == 2 ? -1.2f : n % 4 == 3 ? .7f : 0;
                break;
            case STICKER: turn = n % 3 == 2 ? 1.6f : n % 4 == 0 ? -1.5f : 0; break;
        }
        for (int i = 0; i < 8; i++) if (radii[i] > 0) radii[i] = Math.max(0, radii[i] - in);
        float f = 1;
        f = Math.min(f, w / Math.max(w, Math.max(radii[0] + radii[2], radii[4] + radii[6])));
        f = Math.min(f, h / Math.max(h, Math.max(radii[1] + radii[7], radii[3] + radii[5])));
        for (int i = 0; i < 8; i++) radii[i] *= f;
        box.set(x, y, u, b);
        path.addRoundRect(box, radii, Path.Direction.CW);
        if (turn != 0) {
            matrix.setRotate(turn * Math.min(1, 46 / r.width()), r.centerX(), r.centerY());
            path.transform(matrix);
        }
        return true;
    }

    // —— 图层 ——
    private void gradient(Layer l, int face, int text, float x0, float y0, float x1, float y1) {
        int key = 1;
        for (Tone t : l.tones) key = key * 31 + tone(t, face, text);
        if (l.shader == null || l.shaderKey != key) {
            int[] c = new int[l.tones.length];
            for (int i = 0; i < c.length; i++) c[i] = tone(l.tones[i], face, text);
            boolean flat = l.op == 'L';
            l.shader = new LinearGradient(0, 0, flat ? 1 : 0, flat ? 0 : 1, c, l.at, Shader.TileMode.CLAMP);
            l.shaderKey = key;
        }
        matrix.setScale(Math.max(.01f, x1 - x0), Math.max(.01f, y1 - y0));
        matrix.postTranslate(x0, y0);
        l.shader.setLocalMatrix(matrix);
        ink.setColor(0xFF000000);
        ink.setShader(l.shader);
    }
    private void layers(Canvas c, Layer[] list, RectF r, int kind, float radius, int part, int face, int text) {
        ink.setStyle(Paint.Style.FILL);
        for (Layer l : list) {
            float[] v = l.v;
            switch (l.op) {
                case 'F':
                    if (!form(r, kind, radius, part, v[0], v[1], v[2], v[3])) break;
                    ink.setColor(tone(l.tones[0], face, text));
                    c.drawPath(path, ink);
                    break;
                case 'B': {
                    // 四层嵌套填充近似小范围模糊。月牙形内影保留为零的内缩，不会画出键外。
                    int color = tone(l.tones[0], face, text);
                    float alpha = (color >>> 24) / 255f, before = 0;
                    boolean inner = v[0] >= 0 && v[1] >= 0 && v[2] >= 0 && v[3] >= 0;
                    for (int i = 0; i < 4; i++) {
                        float g = v[4] * (.75f - .5f * i), goal = alpha * (i + 1) / 4, a = (goal - before) / (1 - before);
                        before = goal;
                        if (!form(r, kind, radius, part, soft(v[0], g, inner), soft(v[1], g, inner), soft(v[2], g, inner), soft(v[3], g, inner))) break;
                        ink.setColor(color & 0xFFFFFF | Math.round(a * 255) << 24);
                        c.drawPath(path, ink);
                    }
                    break;
                }
                case 'S': case 'D': {
                    float i = v[0] + v[1] * .5f;
                    if (!form(r, kind, radius, part, i, i, i, i)) break;
                    ink.setColor(tone(l.tones[0], face, text));
                    ink.setStyle(Paint.Style.STROKE);
                    ink.setStrokeWidth(v[1]);
                    if (l.op == 'S') c.drawPath(path, ink);
                    else {
                        dash.rewind();
                        measure.setPath(path, false);
                        for (float at = 0, end = measure.getLength(); at < end; at += 6) measure.getSegment(at, Math.min(end, at + 3), dash, true);
                        c.drawPath(dash, ink);
                    }
                    ink.setStyle(Paint.Style.FILL);
                    break;
                }
                case 'V': case 'L':
                    if (!form(r, kind, radius, part, 0, 0, 0, 0)) break;
                    gradient(l, face, text, r.left, r.top, r.right, r.bottom);
                    c.drawPath(path, ink);
                    ink.setShader(null);
                    break;
                case 'P': {
                    float w = r.width(), h = r.height();
                    box.set(r.left+w*v[0]+v[1], r.top+h*v[2]+v[3], r.left+w*v[4]+v[5], r.top+h*v[6]+v[7]);
                    if (box.isEmpty()) break;
                    if (l.tones.length > 1) gradient(l, face, text, box.left, box.top, box.right, box.bottom);
                    else ink.setColor(tone(l.tones[0], face, text));
                    float q = Math.min(v[8], Math.min(box.width(), box.height()) * .5f);
                    c.drawRoundRect(box, q, q, ink);
                    ink.setShader(null);
                    break;
                }
                case 'Q': {
                    float y = r.top + r.height() * v[2] + Math.min(v[3], r.height() * .17f), end = r.left + r.width() * v[1];
                    ink.setColor(tone(l.tones[0], face, text));
                    for (float x = r.left + r.width() * v[0]; x < end; x += 6) c.drawRect(x, y - v[4] * .5f, Math.min(end, x + 3), y + v[4] * .5f, ink);
                    break;
                }
            }
        }
    }
    private static float soft(float v, float g, boolean inner) { return !inner ? v - g : v > 0 ? Math.max(0, v - g) : 0; }

    private final RectF frame = new RectF();
    @Override void key(Canvas c, RectF r, int color, boolean function, boolean highlight,
             boolean pressed, boolean photo, boolean space, float pad, boolean roundFace) {
        if (r.isEmpty()) return;
        // 自选背景上的半透明键只画一层，避免下层透出来。
        if (photo || color >>> 24 < 255) {
            ink.setColor(color);
            c.drawRoundRect(r, radius(r), radius(r), ink);
            return;
        }
        int part = highlight ? ENTER : space ? SPACE : function ? COMMAND : LETTER;
        float slack = pad / dp, gx = Math.max(insets[0], -slack), gy = Math.max(insets[1], -slack);
        // 横屏矮键上的凸点按高度收小。
        float top = Math.min(insets[2], r.height() / dp * .06f);
        c.save();
        c.scale(dp, dp);
        frame.set(r.left / dp + gx, r.top / dp + gy + top, r.right / dp - gx, r.bottom / dp - gy);
        if (shape[BIG] == 1 && pressed && !highlight) {
            if (form(frame, 0, shape[KEY_RADIUS], part, 0, 0, 0, 0)) {
                ink.setColor(blend(colors[EditionLooks.DECK], accent, .16f));
                c.drawPath(path, ink);
            }
        } else layers(c, parts[part], frame, shape[KIND], shape[KEY_RADIUS], part, color, foreground(function, highlight));
        c.restore();
    }
    @Override void candidate(Canvas c, RectF rect, int color, boolean first, boolean pressed) {
        if (!first) {
            float q = Math.min(shape[PICK_RADIUS] * dp, rect.height() * .5f);
            ink.setColor(blend(colors[EditionLooks.DECK], accent, .14f));
            c.drawRoundRect(rect, q, q, ink);
            return;
        }
        c.save();
        c.scale(dp, dp);
        frame.set(rect.left / dp, rect.top / dp, rect.right / dp, rect.bottom / dp);
        layers(c, parts[PICK], frame, shape[PICK_KIND], shape[PICK_RADIUS], PICK, accent, chosen());
        if (pressed) {
            ink.setColor(chosen() & 0xFFFFFF | 0x26000000);
            if (form(frame, 0, shape[PICK_RADIUS], PICK, 0, 0, 0, 0)) c.drawPath(path, ink);
        }
        c.restore();
    }

    // —— 底纹 ——
    @Override void background(Canvas c, int width, int height) {
        c.drawColor(colors[EditionLooks.DECK]);
        if (quiet || shape[SCENE] < 0 || width <= 0 || height <= 0) return;
        if (scene == null || sceneWidth != width || sceneHeight != height) {
            // 平板全屏宽度时按比例缩小，一张底图不超过约 6 MB。
            float k = Math.min(1, 1440f / width);
            scene = Bitmap.createBitmap(Math.max(1, Math.round(width * k)), Math.max(1, Math.round(height * k)), Bitmap.Config.ARGB_8888);
            sceneWidth = width; sceneHeight = height;
            Canvas to = new Canvas(scene);
            to.scale(k * dp, k * dp);
            to.drawColor(colors[EditionLooks.DECK]);
            paint(to, width / dp, height / dp);
        }
        frame.set(0, 0, width, height);
        c.drawBitmap(scene, null, frame, picture);
    }
    private void paint(Canvas c, float w, float h) {
        int[] size = SIZES[shape[SCENE]], palette = SCENE_COLORS[row2];
        String s = SCENES[shape[SCENE]];
        boolean tile = size[2] == 1;
        float k = tile ? 1 : Math.max(w / size[0], h / size[1]), left = (w - size[0] * k) * .5f, top = h - size[1] * k;
        Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        pen.setStrokeJoin(Paint.Join.ROUND);
        Path one = new Path(), all = new Path();
        int[] at = {0};
        while (at[0] < s.length() && s.charAt(at[0]) == '@') {
            at[0]++;
            int color = palette[(int) number(s, at)];
            float stroke = number(s, at);
            at[0]++;
            one.rewind();
            while (at[0] < s.length() && s.charAt(at[0]) != '@') {
                char op = s.charAt(at[0]++);
                switch (op) {
                    case 'M': one.moveTo(left + number(s, at) * k, top + number(s, at) * k); break;
                    case 'L': one.lineTo(left + number(s, at) * k, top + number(s, at) * k); break;
                    case 'C': one.cubicTo(left + number(s, at) * k, top + number(s, at) * k, left + number(s, at) * k,
                            top + number(s, at) * k, left + number(s, at) * k, top + number(s, at) * k); break;
                    case 'O': one.addCircle(left + number(s, at) * k, top + number(s, at) * k, number(s, at) * k, Path.Direction.CW); break;
                    default: one.close();
                }
            }
            Path draw = one;
            if (tile) {
                draw = all;
                all.rewind();
                int before = (int) Math.ceil(Math.max(0, left) / size[0]), above = (int) Math.ceil(Math.max(0, top) / size[1]);
                for (int y = -above; y <= 0; y++) for (int x = -before; left + x * size[0] < w; x++) all.addPath(one, x * size[0], y * size[1]);
            }
            pen.setColor(color);
            pen.setStyle(stroke == 0 ? Paint.Style.FILL : Paint.Style.STROKE);
            pen.setStrokeWidth(Math.abs(stroke) * k);
            pen.setStrokeCap(stroke < 0 ? Paint.Cap.BUTT : Paint.Cap.ROUND);
            c.drawPath(draw, pen);
        }
        // 候选栏一带压淡底纹，保证候选字清楚。
        int deck = colors[EditionLooks.DECK] & 0xFFFFFF;
        pen.setStyle(Paint.Style.FILL);
        pen.setColor(0xFF000000);
        pen.setShader(new LinearGradient(0, 0, 0, 73, new int[]{deck | 0xD6000000, deck | 0xD6000000, deck},
                new float[]{0, .64f, 1}, Shader.TileMode.CLAMP));
        c.drawRect(0, 0, w, 73, pen);
    }
    private static float number(String s, int[] at) {
        int i = at[0];
        while (s.charAt(i) == ' ' || s.charAt(i) == ',') i++;
        boolean minus = s.charAt(i) == '-';
        if (minus) i++;
        float v = 0, k = 1;
        boolean fraction = false;
        for (; i < s.length(); i++) {
            char d = s.charAt(i);
            if (d == '.') fraction = true;
            else if (d < '0' || d > '9') break;
            else if (fraction) v += (d - '0') * (k *= .1f);
            else v = v * 10 + d - '0';
        }
        at[0] = i;
        return minus ? -v : v;
    }
}
