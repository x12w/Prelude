package com.shurufa.ime;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;

import java.io.File;
import java.io.FileOutputStream;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

/** Run with --builtin fixtures. All writes use a temporary skin directory and preferences. */
public final class LookUiTest extends Instrumentation {
    private int checks;
    private Throwable failure;

    private void check(boolean ok,String message) {
        if (!ok) throw new AssertionError(message);
        checks++;
    }

    private void presets(Context c) {
        c.getSharedPreferences("settings",0).edit().putInt("palette",1).apply();
        check(Skin.CLASSIC==4 && Skin.FROSTED==5 && Skin.LIQUID==6
                && Skin.MECHANICAL==7 && Skin.CONTRAST==8,"persistent style IDs");
        String[] legacy={"bamboo","wisteria","coral","graphite","sakura","amber","indigo","minimal","ink"};
        int[] styles={0,0,0,0,2,0,2,1,1}, colors={1,2,3,4,5,6,7,0,4};
        for (int i=0;i<legacy.length;i++) {
            Skin.Profile p=Skin.get(c,"preset_"+legacy[i]);
            check(p!=null && p.style==styles[i] && p.palette==colors[i],legacy[i]);
        }
        for (int style=0;style<Skin.STYLES.length;style++) {
            List<Skin.Profile> row=Skin.presets(style);
            check(row.size()==16,"palette count "+style);
            for (int i=0;i<row.size();i++) {
                String id="preset_s"+style+"_p"+i;
                check(id.equals(row.get(i).id) && row.get(i).builtin(),id);
                Skin.activate(c,id);
                Skin skin=Skin.load(c);
                check(id.equals(Skin.activeId(c)) && skin.style==style
                        && skin.palette==i && PreludeUi.paletteOf(c)==i,"restore "+id);
            }
        }
        check(Skin.get(c,"preset_s100_p1")==null && Skin.get(c,"preset_s16_p9999999999999")==null,
                "malformed preset ids");
        Skin.activate(c,Skin.DEFAULT);
        check(PreludeUi.paletteOf(c)==1,"switching presets preserves the original default palette");
    }

    private void picker(Context c) {
        Skin.activate(c,Skin.presetId(Skin.LIQUID,2));
        final Skin.Profile[] clicked=new Skin.Profile[1];
        ViewGroup gallery=LookPicker.styleCards(c,new PreludeUi(c),Skin.activeId(c),576,new LookPicker.OnPick() {
            public void pick(Skin.Profile p) { clicked[0]=p; }
        });
        gallery.measure(View.MeasureSpec.makeMeasureSpec(576,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
        gallery.layout(0,0,576,gallery.getMeasuredHeight());
        HashSet<Integer> found=new HashSet<>();
        int colors=0;
        for (int i=1;i<gallery.getChildCount();i++) {
            ViewGroup group=(ViewGroup)gallery.getChildAt(i);
            for (int j=0;j<group.getChildCount();j++) {
                View target=group.getChildAt(j);
                if (target instanceof android.widget.Space) continue;
                check(target.getWidth()>=64 && target.getHeight()>0 && target.performClick(),"clickable style or palette");
                Skin.Profile p=clicked[0];
                if (i<=2) check(p.palette==colors++ && p.style==Skin.LIQUID,"palette retains key shape");
                else check(p.palette==2 && found.add(p.style)
                        && target.isSelected()==(p.style==Skin.LIQUID),"style retains palette");
            }
        }
        check(colors==16 && found.size()==Skin.FIRST_PRESET,"complete style gallery");
        presetGallery(c);
    }

    private void presetGallery(Context c) {
        Skin.activate(c,Skin.presetId(Skin.FIRST_PRESET+3,2));
        final Skin.Profile[] clicked=new Skin.Profile[1];
        ViewGroup plain=LookPicker.styleCards(c,new PreludeUi(c),Skin.activeId(c),576,new LookPicker.OnPick() {
            public void pick(Skin.Profile p) { clicked[0]=p; }
        });
        ((ViewGroup)plain.getChildAt(1)).getChildAt(0).performClick();
        check(clicked[0]!=null && !Skin.fixed(clicked[0].style),"presets hide the shared palette");
        HashSet<Integer> found=new HashSet<>();
        final int[] group={0};
        ViewGroup gallery=LookPicker.presetCards(c,new PreludeUi(c),Skin.activeId(c),576,0,new LookPicker.OnPick() {
            public void pick(Skin.Profile p) { clicked[0]=p; }
        },new PreludeUi.OnPick() { public void pick(int i) { group[0]=i; } });
        ViewGroup chips=(ViewGroup)((ViewGroup)gallery.getChildAt(0)).getChildAt(0), grid=(ViewGroup)gallery.getChildAt(1);
        check(chips.getChildCount()==PresetLooks.GROUPS.length,"preset groups");
        for (int g=0;g<chips.getChildCount();g++) {
            chips.getChildAt(g).performClick();
            check(group[0]==g && chips.getChildAt(g).isSelected(),"select preset group");
            if (g==0) {
                ViewGroup first=(ViewGroup)((ViewGroup)grid.getChildAt(0)).getChildAt(0);
                ((android.widget.TextView)first.getChildAt(1)).setText("Long name\nSecond line");
            }
            gallery.measure(View.MeasureSpec.makeMeasureSpec(576,View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0,View.MeasureSpec.UNSPECIFIED));
            gallery.layout(0,0,576,gallery.getMeasuredHeight());
            for (int i=0;i<grid.getChildCount();i++) {
                ViewGroup row=(ViewGroup)grid.getChildAt(i);
                for (int j=0;j<row.getChildCount();j++) {
                    check(row.getHeight()>0 && row.getChildAt(j).getHeight()==row.getHeight(),
                            "equal card heights for translated labels");
                    check(row.getChildAt(j).performClick(),"clickable preset");
                    Skin.Profile p=clicked[0];
                    check(p.palette==2 && LookPicker.groupOf(p.style)==g && found.add(p.style)
                            && row.getChildAt(j).isSelected()==(p.style==Skin.FIRST_PRESET+3),"preset "+p.name);
                }
            }
        }
        check(found.size()==PresetLooks.NAMES.length,"complete preset gallery");
    }

    /** 主要文字、候选、角标和展开面板在各自底色上的对比度。 */
    private void presetInk(Context c) {
        for (int mode=1;mode<=2;mode++) {
            c.getSharedPreferences("settings",0).edit().putInt("theme_mode",mode).apply();
            for (int style=Skin.FIRST_PRESET;style<Skin.STYLES.length;style++) {
                String name=Skin.STYLES[style]+" "+mode;
                PreludeUi ui=new PreludeUi(c,0,null,style);
                EditionMaterial look=KeyMaterial.create(ui,Skin.load(c,Skin.get(c,Skin.presetId(style,0)))).edition;
                int[] k=look.colors;
                check(ratio(k[EditionLooks.INK],k[EditionLooks.KEY])>=4.5,"key ink "+name);
                check(ratio(look.barInk(),k[EditionLooks.DECK])>=4.5,"bar ink "+name);
                check(ratio(ui.text,ui.key)>=4.5 && ratio(ui.text,ui.keyFunc)>=4.5 && ratio(ui.text,ui.bg)>=4.5
                        && ratio(ui.text,ui.keyPressed)>=4.5,"panel ink "+name);
                check(ratio(ui.onAccent,ui.accent)>=4.5,"accent ink "+name);
                check(ratio(ui.dim,ui.key)>=3 && ratio(ui.dim,ui.bg)>=3,"panel detail "+name);
                check(ratio(look.hint(),k[EditionLooks.KEY])>=3,"key hint "+name);
            }
        }
    }

    private void perStyle(Context c) {
        Skin.activate(c,Skin.presetId(Skin.LIQUID,3));
        check(Skin.galleryPalette(c,Skin.PIXEL,3)==3,"shared color by default");
        Skin.rememberColors(c,true);
        check(Skin.galleryPalette(c,Skin.PIXEL,3)==Skin.suggestedPalette(Skin.PIXEL),
                "new style offers recommended color");
        check(Skin.galleryPalette(c,Skin.LIQUID,0)==3,"enabling preserves current color");
        Skin.activate(c,Skin.presetId(Skin.PIXEL,7));
        Skin.Profile personal=Skin.create(c,"per-style test",null);
        personal.palette=10;
        personal.style=Skin.PIXEL;
        Skin.save(c,personal);
        Skin.activate(c,personal.id);
        check(Skin.galleryPalette(c,Skin.PIXEL,10)==7,"custom profile cannot overwrite preset");
        Skin.delete(c,personal.id);
        Skin.activate(c,Skin.presetId(Skin.LIQUID,3));
        ViewGroup gallery=LookPicker.styleCards(c,new PreludeUi(c),Skin.activeId(c),576,new LookPicker.OnPick() {
            public void pick(Skin.Profile p) {
                if(p.style==Skin.PIXEL) Skin.activate(c,p.id);
            }
        });
        for(int i=3;i<gallery.getChildCount();++i) {
            ViewGroup row=(ViewGroup)gallery.getChildAt(i);
            for(int j=0;j<row.getChildCount();++j) row.getChildAt(j).performClick();
        }
        check(Skin.presetId(Skin.PIXEL,7).equals(Skin.activeId(c)),"gallery click restores saved palette");
        Skin.rememberColors(c,false);
        check(Skin.galleryPalette(c,Skin.LIQUID,7)==7,"switching back to shared color");
    }

    private void previews(Context c) throws java.io.IOException {
        HashSet<Integer> images=new HashSet<>();
        int height=0;
        for (int mode=1;mode<=2;mode++) {
            c.getSharedPreferences("settings",0).edit().putInt("theme_mode",mode).apply();
            for (int style=0;style<Skin.STYLES.length;style++) {
                Skin.Profile p=Skin.get(c,Skin.presetId(style,0));
                Bitmap b=LookPicker.thumbnail(c,p,720);
                try {
                    if (height==0) height=b.getHeight();
                    check(b.getWidth()==720 && b.getHeight()==height,"keyboard dimensions "+p.name);
                    // Compare only the keys, independent of candidate transitions and locale.
                    int top=2*KeyboardSize.BAR;
                    int[] pixels=new int[720*(height-top)];
                    b.getPixels(pixels,0,720,0,top,720,height-top);
                    check(images.add(Arrays.hashCode(pixels)),"duplicate keyboard "+mode+" "+p.name);
                    if (capturePresets && Skin.fixed(style)) {
                        File png=new File(c.getExternalFilesDir(null),"preset-"+style+"-"+mode+".png");
                        try (FileOutputStream stream=new FileOutputStream(png)) {
                            check(b.compress(Bitmap.CompressFormat.PNG,100,stream),"write "+png.getName());
                        }
                    }
                } finally { b.recycle(); }
                if (style>=Skin.FROSTED) split(LookPicker.preview(c,p));
            }
        }
    }

    private boolean capture,capturePresets;
    private static double ratio(int ink, int background) {
        double a=android.graphics.Color.luminance(ink), b=android.graphics.Color.luminance(background);
        return (Math.max(a,b)+.05)/(Math.min(a,b)+.05);
    }

    private void edition(Context c) throws Exception {
        SharedPreferences prefs=c.getSharedPreferences("settings",0);
        for (int mode=1;mode<=2;mode++) for(int style=Skin.PORCELAIN;style<=Skin.NEON;style++) {
            prefs.edit().putInt("theme_mode",mode).putBoolean(Skin.QUIET,false).apply();
            check(Skin.suggestedPalette(style)==style-1,"recommended accent");
            for(int i=0;i<16;i++) {
                Skin.Profile p=Skin.get(c,Skin.presetId(style,i));
                EditionMaterial look=KeyMaterial.create(new PreludeUi(c,i),Skin.load(c,p)).edition;
                int key=look.surface(0,false,false,"A",false), enter=look.surface(0,true,true,"ENTER",false);
                int func=look.surface(1,true,false,"DEL",false);
                String label=style+"-"+mode+"-"+i;
                check(ratio(look.foreground(false,false),key)>=4.5,"key contrast "+label);
                check(ratio(look.foreground(true,true),enter)>=4.5,"enter contrast "+label);
                check(ratio(look.foreground(true,false),func)>=4.5,"function contrast "+label);
                check(ratio(look.chosen(),style==Skin.BARE?look.colors[EditionLooks.BASE]:enter)>=4.5,
                        "candidate contrast "+label);
            }
            Skin.Profile p=Skin.get(c,Skin.presetId(style,Skin.suggestedPalette(style)));
            Bitmap normal=LookPicker.thumbnail(c,p,720);
            prefs.edit().putBoolean(Skin.QUIET,true).apply();
            Bitmap quiet=LookPicker.thumbnail(c,p,720);
            try {
                check(normal.getHeight()==quiet.getHeight(),"decoration retains key geometry");
                if (style!=Skin.GRID) check(!normal.sameAs(quiet),"simplified "+p.name);
                if (capture) try (FileOutputStream stream=new FileOutputStream(
                        new File(c.getExternalFilesDir(null),"look-"+style+"-"+mode+".png"))) {
                    check(normal.compress(Bitmap.CompressFormat.PNG,100,stream),"save appearance fixture");
                }
            } finally { normal.recycle(); quiet.recycle(); }
        }
        prefs.edit().remove(Skin.QUIET).apply();
    }

    private void transparency(Context c) {
        SharedPreferences prefs=c.getSharedPreferences("settings",0);
        int[] suggested={0,2,1,4};
        for (int style=Skin.FROSTED;style<=Skin.CONTRAST;style++) {
            check(Skin.suggestedPalette(style)==suggested[style-Skin.FROSTED],"recommended palette");
            Skin.Profile p=Skin.get(c,Skin.presetId(style,6));
            for (int mode=1;mode<=2;mode++) {
                prefs.edit().putInt("theme_mode",mode).putBoolean(Skin.REDUCE_TRANSPARENCY,false).apply();
                Bitmap original=LookPicker.thumbnail(c,p,720);
                prefs.edit().putBoolean(Skin.REDUCE_TRANSPARENCY,true).apply();
                Skin s=Skin.load(c,p);
                check(s.reduceTransparency==Skin.glass(style) && s.palette==6,"independent opacity");
                Bitmap reduced=LookPicker.thumbnail(c,p,720);
                try { check(original.sameAs(reduced)!=Skin.glass(style),"only glass surfaces change"); }
                finally { original.recycle(); reduced.recycle(); }
            }
        }
        prefs.edit().remove(Skin.REDUCE_TRANSPARENCY).apply();
    }

    private void split(KeyboardView v) {
        int w=1440,h=640;
        KeyboardSplit.Windows panes=new KeyboardSplit.Windows(v.splitLayout(w,0),w,h,2,
                v.heightFor(90)-2*KeyboardSize.BAR,0,0,false,0,0,0,0);
        v.setFloating(true,90,panes);
        v.measure(View.MeasureSpec.makeMeasureSpec(w,View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h,View.MeasureSpec.EXACTLY));
        v.layout(0,0,w,h);
        Bitmap b=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);
        try {
            v.draw(new Canvas(b));
            check(b.getPixel(w/2,h/2)==0 && b.getPixel(w/2,panes.barY()+30)==0
                    && b.getPixel(w/4,h/2)!=0 && b.getPixel(w*3/4,h/2)!=0,"transparent split gutter");
        } finally { b.recycle(); }
    }

    private void custom(Context c) throws Exception {
        Skin.Profile preset=Skin.get(c,Skin.presetId(Skin.FROSTED,2));
        Skin.Profile copy=Skin.create(c,"Test",preset);
        try {
            copy.keyAlpha=60;
            Skin.save(c,copy);
            Skin.activate(c,copy.id);
            Bitmap photo=Bitmap.createBitmap(64,64,Bitmap.Config.ARGB_8888);
            photo.eraseColor(0xFFEE7733);
            for (int x=32;x<64;x++) for (int y=0;y<64;y++) photo.setPixel(x,y,0xFF000000);
            try (FileOutputStream out=new FileOutputStream(Skin.file(c,copy.id,"bg"))) {
                check(photo.compress(Bitmap.CompressFormat.PNG,100,out),"test background");
            } finally { photo.recycle(); }
            Skin saved=Skin.load(c);
            check(saved.style==preset.style && saved.palette==2 && saved.keyAlpha==60
                    && saved.img[0]!=null,"custom style and background");
            int edge=android.graphics.Color.red(saved.img[0].getPixel(32,32));
            check(edge>0 && edge<238,"blur blends the two halves of a custom background");
            copy.style=0;
            check(Skin.load(c,copy).img[0].getPixel(32,32)==0xFF000000,"original photo intact");
            copy.style=preset.style;
            Bitmap with=LookPicker.thumbnail(c,copy,720);
            SharedPreferences prefs=c.getSharedPreferences("settings",0);
            prefs.edit().putBoolean(Skin.REDUCE_TRANSPARENCY,true).apply();
            Bitmap kept=LookPicker.thumbnail(c,copy,720);
            try { check(kept.sameAs(with),"photo and custom key opacity preserved"); }
            finally { kept.recycle(); prefs.edit().remove(Skin.REDUCE_TRANSPARENCY).apply(); }
            Skin.remove(c,copy.id,"bg");
            Bitmap without=LookPicker.thumbnail(c,copy,720);
            try { check(!with.sameAs(without),"background visible in preview"); }
            finally { with.recycle(); without.recycle(); }
        } finally { Skin.delete(c,copy.id); }
        check(Skin.DEFAULT.equals(Skin.activeId(c)),"delete active copy");
    }

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        capture=args!=null && "yes".equals(args.getString("capture"));
        capturePresets=args!=null && "yes".equals(args.getString("capturePresets"));
        start();
    }

    @Override public void onStart() {
        Context target=getTargetContext();
        String name="look-test-"+System.nanoTime();
        File dir=new File(target.getCacheDir(),name);
        Bundle result=new Bundle();
        int status=Activity.RESULT_CANCELED;
        try {
            check("com.shurufa.ime.prediction".equals(target.getPackageName()) && dir.mkdir(),"preview sandbox");
            Configuration config=new Configuration(target.getResources().getConfiguration());
            config.densityDpi=320;
            Context c=new ContextWrapper(target.createConfigurationContext(config)) {
                @Override public File getFilesDir() { return dir; }
                @Override public SharedPreferences getSharedPreferences(String key,int mode) {
                    return target.getSharedPreferences(name,MODE_PRIVATE);
                }
            };
            I18n.load(c);
            presets(c);
            runOnMainSync(new Runnable() {
                @Override public void run() {
                    try { previews(c); picker(c); presetInk(c); perStyle(c); transparency(c); custom(c); edition(c); }
                    catch (Throwable t) { failure=t; }
                }
            });
            if (failure!=null) throw failure;
            result.putString("result","ok");
            status=Activity.RESULT_OK;
        } catch (Throwable t) {
            result.putString("failure",android.util.Log.getStackTraceString(t));
        } finally {
            target.getSharedPreferences(name,0).edit().clear().commit();
            target.deleteSharedPreferences(name);
            new File(dir,"skins").delete();
            dir.delete();
            result.putInt("checks",checks);
            finish(status,result);
        }
    }
}
