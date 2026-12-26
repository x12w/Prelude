package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static com.shurufa.ime.KeyboardLayout.*;

/**
 * Inspect the actual key faces, including both outer padding and the gutters.
 * Keep this stricter usability check separate from file/rectangle validation:
 * users must be able to load and repair their own older boards without data loss.
 */
final class KeyboardFit {
    private final float scaleX, scaleY;
    private final int letterLimit;
    private final boolean full, keypad, bopomofo;
    private final String sideKey;
    private static final int GUTTER=2*KeyboardSize.PAD;

    KeyboardFit(KeyboardLayout page, int widthDp, int heightDp, int sharedRows) {
        this(page,page.size,widthDp,heightDp,sharedRows);
    }

    KeyboardFit(KeyboardLayout page, KeyboardSize size, int widthDp, int heightDp, int sharedRows) {
        int width=size.pixelsWide(Math.max(1,widthDp),1);
        float row=size.rowPixels(Math.max(page.rows,sharedRows),1,KeyboardSize.heightLimit(heightDp));
        scaleX=Math.max(1,width-GUTTER)/(float)WIDTH;
        scaleY=row/ROW;
        full=page.mode.equals("fullhand");
        keypad=page.profile!=null && page.profile.keypad();
        sideKey=keypad ? page.profile.side() : "";
        // Script density is a property of the alphabet, never of how many
        // extra keys the user happens to squeeze into the row.
        bopomofo=page.mode.equals("zhuyin");
        // Ten symbols share the row with the common 162-unit delete key.
        int limit=bopomofo ? (WIDTH-162)/10 : 100;
        if (page.profile!=null) {
            String[] rows=page.profile.rows;
            for (int i=0;i<rows.length;i++) {
                int available=i==rows.length-1 ? WIDTH-2*162 : WIDTH;
                limit=Math.min(limit,Math.max(80,available/rows[i].length()));
            }
        }
        letterLimit=limit;
    }

    static KeyboardFit reference(KeyboardLayout page) { return new KeyboardFit(page,360,640,1); }

    // Both a ratio of the available board and a visible size in dp. Cap the
    // latter at the script's designed pitch for narrow screens and one-hand mode.
    private static int need(int relative, int faceDp, int cap, float scale) {
        return Math.min(cap,Math.max(relative,(int)Math.ceil((faceDp+GUTTER)/scale)));
    }

    int width(String id) {
        if (KeyboardLibrary.tool(id)!=null) return need(100,26,108,scaleX);
        switch (id) {
            case PAD: return need(500,148,610,scaleX);
            case RAIL: return need(144,38,162,scaleX);
            case "SPACE": return need(172,52,184,scaleX);
            case "SHIFT": case "DEL":
                return full ? need(100,25,108,scaleX) : need(120,32,bopomofo ? 120 : 128,scaleX);
            case "SEP": return 108;
            case "ENTER": return need(114,30,128,scaleX);
            case "LANG": return 108;
            case "COMMA": case "DOT":
                return full ? need(84,21,86,scaleX) : need(90,23,100,scaleX);
            case "NUM": case "SYM":
                return full ? need(90,23,94,scaleX) : need(106,28,108,scaleX);
            case "CLEAR": return need(100,26,108,scaleX);
            case "LEFT": case "RIGHT": case "EMOJI": return need(100,26,108,scaleX);
            default:
                // The side control shares the delete column, not the 3 × 4 letter grid.
                if (id.equals(sideKey)) return need(120,32,128,scaleX);
                if (KeyboardSymbols.t9(id) || KeyboardSymbols.stroke(id) || (keypad && id.length()==1)) return need(158,44,190,scaleX);
                if (KeyboardSymbols.shortcut(id) || KeyboardSymbols.digit(id)) return need(92,24,100,scaleX);
                return need(92,24,letterLimit,scaleX);
        }
    }

    int height(String id) {
        if (PAD.equals(id)) return need(220,114,280,scaleY);
        if (RAIL.equals(id)) return need(190,92,250,scaleY);
        return need(80,34,96,scaleY);
    }

    int faceWidth(Box box) { return Math.max(0,Math.round(box.w*scaleX-GUTTER)); }
    int faceHeight(Box box) { return Math.max(0,Math.round(box.h*scaleY-GUTTER)); }
    boolean fits(String id, Box box) { return box.w>=width(id) && box.h>=height(id); }

    List<String> small(KeyboardLayout page) {
        List<String> keys=new ArrayList<>();
        for (Map.Entry<String,Box> entry:page.cells.entrySet())
            if (!fits(entry.getKey(),entry.getValue())) keys.add(entry.getKey());
        return keys;
    }

    // Reuse the layout editor's shared-edge solver. Changes are atomic even
    // when a tall side key, handwriting pad or a full row makes repair impossible.
    KeyboardLayout repair(KeyboardLayout page) {
        KeyboardLayout copy=new KeyboardLayout(page);
        for (boolean vertical:new boolean[]{false,true}) {
            boolean required=false;
            for (Map.Entry<String,Box> e:copy.cells.entrySet()) {
                if (vertical ? e.getValue().h<height(e.getKey()) : e.getValue().w<width(e.getKey())) {
                    required=true;
                    break;
                }
            }
            if (required && !new KeyboardFlow(copy,vertical,Collections.<String,Integer>emptyMap(),this).apply(copy))
                return null;
        }
        return small(copy).isEmpty() && copy.geometryProblem()==null ? copy : null;
    }
}
