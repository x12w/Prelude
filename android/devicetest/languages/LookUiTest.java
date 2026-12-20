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
        for (int style=0;style<=Skin.CONTRAST;style++) {
            List<Skin.Profile> row=Skin.presets(style);
            check(row.size()==8,"palette count "+style);
            for (int i=0;i<row.size();i++) {
                String id="preset_s"+style+"_p"+i;
                check(id.equals(row.get(i).id) && row.get(i).builtin(),id);
                Skin.activate(c,id);
                Skin skin=Skin.load(c);
                check(id.equals(Skin.activeId(c)) && skin.style==style
                        && skin.palette==i && PreludeUi.paletteOf(c)==i,"restore "+id);
            }
        }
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
        for (int i=1;i<gallery.getChildCount();i++) {
            ViewGroup group=(ViewGroup)gallery.getChildAt(i);
            for (int j=0;j<group.getChildCount();j++) {
                View target=group.getChildAt(j);
                check(target.getHeight()>0 && target.performClick(),"clickable style or palette");
                Skin.Profile p=clicked[0];
                if (i==1) check(p.palette==j && p.style==Skin.LIQUID,"palette retains key shape");
                else check(p.palette==2 && found.add(p.style)
                        && target.isSelected()==(p.style==Skin.LIQUID),"style retains palette");
            }
        }
        check(found.size()==Skin.STYLES.length,"complete style gallery");
    }

    private void previews(Context c) {
        HashSet<Integer> images=new HashSet<>();
        int height=0;
        for (int mode=1;mode<=2;mode++) {
            c.getSharedPreferences("settings",0).edit().putInt("theme_mode",mode).apply();
            for (int style=0;style<=Skin.CONTRAST;style++) {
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
                } finally { b.recycle(); }
                if (style>=Skin.FROSTED) split(LookPicker.preview(c,p));
            }
        }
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

    @Override public void onCreate(Bundle args) { super.onCreate(args); start(); }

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
                    try { previews(c); picker(c); transparency(c); custom(c); }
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
