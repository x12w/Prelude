package com.shurufa.ime;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Collections;

/** The update card and manual entry open the same offline, skippable tour.
 * No system text field, recorded history or automatic resource download. */
public final class FeatureTourActivity extends Activity implements KeyboardGuide.Host {
    private static final int HOME=0, LAYOUT=1, BAR=2, INITIALS=3, PRACTICE=4, ENGLISH=5, EDIT=6, EXIT=7;
    private static final int[] LESSONS={INITIALS,LAYOUT,BAR,EXIT,ENGLISH,EDIT,PRACTICE};
    private static final String[] TITLES={"互动教程","移除与填满","工具栏","长简拼","打字练习","英文资源","符号与光标","未完成的输入"};
    private static final String[] HELP={"","移除按键后，让同一行的其他键分配空位。",
            "添加工具、拖动排序，试试不同的按钮宽度。","每个字输入一个首字母，再点选整句。",
            "用已启用的键盘练习文字、数字和符号。","在英文资源卡中检查更新，或恢复内置版本。",
            "试试自动补齐括号，再在空格键上滑动光标。","试试切换或收起键盘时，怎样处理剩余输入。"};
    private static final String PHRASE="我们一起去吃饭吧";
    private static final String[] PINYIN={"wo","men","yi","qi","qu","chi","fan","ba"};
    private SharedPreferences prefs;
    private PreludeUi ui;
    private KeyboardGuide guide;
    private KeyboardGuideState practice;
    private LinearLayout root;
    private ScrollView scroll;
    private TextView heading;
    private int page,completed,typed,menuY;
    private int editStep,caret;
    private int exitChoice=-1;
    private String[] candidates;
    private boolean pending;
    private Thread loader;

    @Override protected void onCreate(Bundle state) {
        ui=new PreludeUi(this);
        setTheme(ui.dark?android.R.style.Theme_Material_NoActionBar:android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
        prefs=getSharedPreferences("settings",MODE_PRIVATE);
        LanguagePacks.attach(this);
        if (InputChoices.modes(prefs).length==0) { finish(); return; }
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        getWindow().getDecorView().setSystemUiVisibility(ui.dark?0:View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|0x10);
        practice=new KeyboardGuideState(prefs);
        if (state!=null) {
            completed=state.getInt("progress");
            typed=state.getInt("count");
            editStep=state.getInt("editStep");
            caret=state.getInt("caret");
            exitChoice=state.getInt("exitChoice",-1);
            menuY=state.getInt("menu");
            practice.practice(state.getInt("task"),state.getLong("passed"));
            page=state.getInt("lesson");
        }
        draw(page);
    }

    private LinearLayout column() {
        LinearLayout box=new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        return box;
    }

    private LinearLayout line() {
        LinearLayout row=new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        return row;
    }

    private void draw(int next) {
        if (guide!=null) { guide.close(); guide=null; }
        page=next;
        root=column();
        root.setBackgroundColor(ui.bg);
        LinearLayout top=line();
        ImageView back=ui.icon(R.drawable.ic_back,ui.dim,22);
        back.setContentDescription(I18n.t("返回"));
        back.setTag("tour.back");
        back.setPadding(ui.px(13),ui.px(13),ui.px(13),ui.px(13));
        back.setBackground(ui.ripple(null));
        back.setOnClickListener(new View.OnClickListener() { public void onClick(View v) { onBackPressed(); } });
        top.addView(back,new LinearLayout.LayoutParams(ui.px(48),ui.px(48)));
        heading=ui.label(I18n.t(TITLES[page]),20,ui.text,true);
        ui.fitLines(heading,12,20,2);
        top.addView(heading,new LinearLayout.LayoutParams(0,-2,1));
        root.addView(top);
        LinearLayout area=line();
        root.addView(area,new LinearLayout.LayoutParams(-1,0,1));
        scroll=new ScrollView(this);
        LinearLayout body=column();
        scroll.addView(body);
        area.addView(scroll,new LinearLayout.LayoutParams(0,-1,5));
        if (page==PRACTICE) {
            android.content.res.Configuration c=getResources().getConfiguration();
            boolean split=KeyboardGuideState.split(c.screenWidthDp,c.screenHeightDp);
            LinearLayout dock=column();
            dock.setGravity(Gravity.BOTTOM);
            if (split) area.addView(dock,new LinearLayout.LayoutParams(0,-1,6));
            else root.addView(dock,new LinearLayout.LayoutParams(-1,-2));
            guide=new KeyboardGuide(ui,this,practice,true,body,scroll,dock,split);
            practiceProgress();
        } else {
            int inset=Math.max(ui.px(16),(getResources().getDisplayMetrics().widthPixels-ui.px(604))/2);
            body.setPadding(inset,ui.px(6),inset,ui.px(22));
            if (page==HOME) home(body);
            else if (page==EDIT) editing(body);
            else if (page==EXIT) unfinished(body);
            else initials(body);
        }
        setContentView(root);
        final ScrollView active=scroll;
        if (page==HOME || page==INITIALS) active.post(new Runnable() { public void run() {
            if (active!=scroll) return;
            if (page==HOME) active.scrollTo(0,menuY);
            else if (typed>=PINYIN.length) active.fullScroll(View.FOCUS_DOWN);
        }});
    }

    private LinearLayout card(LinearLayout parent,boolean accent) {
        LinearLayout box=column();
        box.setBackground(ui.round(accent?ui.tonal:ui.card,22));
        box.setPadding(ui.px(17),ui.px(14),ui.px(17),ui.px(14));
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.bottomMargin=ui.px(12);
        parent.addView(box,lp);
        return box;
    }

    private void note(LinearLayout box,String text,boolean accent) {
        TextView copy=ui.label(text,14,accent?ui.onTonal:ui.dim,false);
        copy.setLineSpacing(0,1.13f);
        copy.setPadding(0,ui.px(5),0,ui.px(5));
        box.addView(copy);
    }

    private void home(LinearLayout body) {
        LinearLayout news=card(body,true);
        String version="";
        try { version="  "+getPackageManager().getPackageInfo(getPackageName(),0).versionName; }
        catch (android.content.pm.PackageManager.NameNotFoundException ignored) { }
        news.addView(ui.label(I18n.t("本版更新")+version,17,ui.onTonal,true));
        note(news,UpdateBulletin.summary(),true);
        heading.setText(I18n.t(TITLES[HOME])+"  "+Integer.bitCount(completed)+"/"+LESSONS.length);
        for (final int item:LESSONS) {
            LinearLayout box=card(body,false);
            if (item==ENGLISH) note(box,"English  ·  v"+Math.max(1,LanguagePacks.version(this,"en")),false);
            LinearLayout row=line();
            boolean done=(completed&(1<<item))!=0;
            row.addView(ui.label(I18n.t(TITLES[item]),17,ui.text,true),new LinearLayout.LayoutParams(0,-2,1));
            row.addView(ui.icon(done?R.drawable.ic_ok:R.drawable.ic_next,ui.accent,21));
            box.addView(row);
            note(box,I18n.t(HELP[item]),false);
            box.setTag("tour."+item);
            box.setBackground(ui.ripple(ui.round(ui.card,22)));
            box.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                menuY=scroll.getScrollY();
                if (item==LAYOUT || item==BAR) {
                    startActivityForResult(new Intent(FeatureTourActivity.this,KeyboardSizeActivity.class)
                            .putExtra(KeyboardSizeActivity.EDIT_MODE,InputChoices.primary(prefs))
                            .putExtra(KeyboardSizeActivity.EXERCISE,item),item);
                } else if (item==ENGLISH) {
                    // Open the actual settings page. Checking or installing
                    // anything there still requires a user action.
                    startActivityForResult(new Intent(FeatureTourActivity.this,SettingsActivity.class)
                            .putExtra(SettingsTab.EXTRA,SettingsTab.INPUT.id).putExtra("language","en"),ENGLISH);
                } else {
                    typed=0;
                    editStep=caret=0;
                    exitChoice=-1;
                    draw(item);
                }
            }});
        }
        note(body,I18n.t("练习不保存输入记录，也不会替换正在使用的键盘。"),false);
    }

    @Override protected void onActivityResult(int request,int result,Intent data) {
        super.onActivityResult(request,result,data);
        // For English the exercise is finding the resource card. Checking
        // or downloading a pack is never required to finish the tour.
        if (request==ENGLISH || (request==BAR || request==LAYOUT) && result==RESULT_OK) {
            completed|=1<<request;
            draw(HOME);
        }
    }

    private void unfinished(LinearLayout body) {
        LinearLayout prompt=card(body,true);
        note(prompt,I18n.t("你已选好「我」，还剩下 men。点选一种方式，看看结果。"),true);
        LinearLayout demo=card(body,false);
        final TextView output=ui.label("我  men",25,ui.text,true);
        output.setTag("tour.exit.output");
        output.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        output.setBackground(ui.round(ui.field,16));
        output.setGravity(Gravity.CENTER);
        boolean compact=getResources().getConfiguration().screenHeightDp<640;
        output.setMinimumHeight(ui.px(compact?50:68));
        demo.addView(output,new LinearLayout.LayoutParams(-1,-2));
        final TextView[] options=new TextView[CompositionExit.LABELS.length];
        final TextView done=ui.pillButton(I18n.t("完成"),1,new View.OnClickListener() {
            public void onClick(View v) { draw(HOME); }
        });
        done.setTag("tour.exit.done");
        done.setEnabled(false);
        done.setAlpha(.38f);
        for (int i=0;i<options.length;i++) {
            final int action=i;
            TextView v=ui.pillButton(I18n.t(CompositionExit.LABELS[i]),2,new View.OnClickListener() {
                public void onClick(View v) {
                    exitChoice=action;
                    output.setText(CompositionExit.resolve(action,"我","men","们"));
                    for (int j=0;j<options.length;j++) {
                        TextView item=options[j];
                        boolean active=j==action;
                        item.setSelected(active);
                        item.setTextColor(active?ui.onAccent:ui.onTonal);
                        item.setBackground(ui.ripple(ui.round(active?ui.accent:ui.tonal,100)));
                    }
                    completed|=1<<EXIT;
                    done.setAlpha(1f);
                    done.setEnabled(true);
                }
            });
            options[i]=v;
            v.setTag("tour.exit."+action);
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
            lp.topMargin=ui.px(compact?5:9);
            demo.addView(v,lp);
        }
        if (exitChoice>=0 && exitChoice<options.length) options[exitChoice].performClick();
        note(demo,I18n.t("在设置的「未完成的输入」里，可以分开设置这两种情况。"),false);
        demo.addView(done);
    }

    private void editing(LinearLayout body) {
        final String open="(", pair=open+TextEditing.closing(open,"",""), pig="🐖";
        final String text=editStep==0 ? "" : editStep==1 ? pair : open+pig+pair.substring(1);
        final LinearLayout prompt=card(body,true);
        final String[] hints={"点左括号，看看光标停在哪里。","点表情，把它放进括号里。",
                "在空格键上向右滑动，把光标移到右括号后面。","输入正确，可以试试下一项。"};
        final TextView hint=ui.label(I18n.t(hints[editStep]),16,ui.onTonal,true);
        hint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        prompt.addView(hint);
        final LinearLayout box=card(body,false);
        final TrialText field=new TrialText(ui);
        field.setTextSize(29);
        field.setGravity(Gravity.CENTER_VERTICAL);
        field.setPadding(ui.px(16),0,ui.px(16),0);
        field.setBackground(ui.round(ui.field,16));
        field.setHint(I18n.t("试着输入"));
        field.present(text,caret);
        box.addView(field,new LinearLayout.LayoutParams(-1,ui.px(72)));
        LinearLayout keys=line();
        keys.setPadding(0,ui.px(14),0,ui.px(10));
        box.addView(keys);
        for (int i=0;i<2;i++) {
            final int key=i;
            TextView letter=ui.pillButton(i==0 ? open : pig,i==editStep ? 1 : 2,new View.OnClickListener() {
                public void onClick(View v) {
                    if (key!=editStep) return;
                    caret=key==0 ? open.length() : open.length()+pig.length();
                    editStep++;
                    draw(EDIT);
                }
            });
            letter.setEnabled(key==editStep);
            letter.setTextSize(20);
            letter.setTag(key==0?"tour.pair":"tour.emoji");
            LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,ui.px(56),1);
            lp.setMargins(ui.px(3),0,ui.px(3),0);
            keys.addView(letter,lp);
        }
        final TextView done=ui.pillButton(I18n.t("完成"),1,new View.OnClickListener() {
            public void onClick(View v) { draw(HOME); }
        });
        done.setTag("tour.edit.done");
        done.setEnabled(editStep==3);
        done.setAlpha(editStep==3 ? 1f:.38f);
        final TrialText.Pick move=new TrialText.Pick() { public void at(int steps) {
            if (editStep<2) return;
            caret=TextEditing.move(text,caret,steps);
            field.present(text,caret);
            if (caret==text.length() && editStep==2) {
                editStep=3;
                completed|=1<<EDIT;
                hint.setText(I18n.t(hints[editStep]));
                done.setEnabled(true);
                done.setAlpha(1f);
            }
        }};
        LinearLayout row=line();
        for (final int direction:new int[]{-1,0,1}) {
            TextView control=ui.pillButton(direction==0 ? I18n.t("空格键") : direction<0 ? "←" : "→",
                    direction==0 ? 2 : 0,new View.OnClickListener() {
                public void onClick(View v) { move.at(direction==0?1:direction); }
            });
            control.setPadding(ui.px(3),0,ui.px(3),0);
            control.setEnabled(editStep>=2);
            control.setTag(direction==0 ? "tour.space" : direction<0 ? "tour.left":"tour.right");
            if (direction!=0) control.setContentDescription(I18n.t(direction<0?"光标左移":"光标右移"));
            else control.setOnTouchListener(new View.OnTouchListener() {
                final CursorSwipe gesture=new CursorSwipe();
                public boolean onTouch(View v,MotionEvent e) {
                    int action=e.getActionMasked();
                    if (editStep<2) return false;
                    if (action==MotionEvent.ACTION_DOWN) {
                        gesture.start(e.getX(),e.getY(),getResources().getDisplayMetrics().density,-1);
                        v.setPressed(true);
                    } else if (action==MotionEvent.ACTION_CANCEL || e.getPointerCount()>1) {
                        gesture.cancel();
                        v.setPressed(false);
                    } else if (action==MotionEvent.ACTION_MOVE || action==MotionEvent.ACTION_UP) {
                        int delta=gesture.travel(e.getX(),e.getY());
                        if (delta!=0) move.at(delta);
                        if (action==MotionEvent.ACTION_UP) { gesture.cancel(); v.setPressed(false); }
                    }
                    return true;
                }
            });
            LinearLayout.LayoutParams lp=direction==0 ? new LinearLayout.LayoutParams(0,ui.px(54),1)
                    : new LinearLayout.LayoutParams(ui.px(48),ui.px(54));
            row.addView(control,lp);
        }
        box.addView(row);
        LinearLayout actions=line();
        actions.setPadding(0,ui.px(16),0,0);
        actions.addView(ui.pillButton(I18n.t("重置"),0,new View.OnClickListener() {
            public void onClick(View v) { editStep=caret=0; draw(EDIT); }
        }),new LinearLayout.LayoutParams(0,-2,1));
        actions.addView(done,new LinearLayout.LayoutParams(0,-2,1));
        box.addView(actions);
        note(body,I18n.t("练习中临时开启这两项功能。可在设置的键盘区域分别打开或关闭。"),false);
    }

    private void initials(LinearLayout body) {
        LinearLayout prompt=card(body,true);
        prompt.addView(ui.label(PHRASE,22,ui.onTonal,true));
        if (typed<PINYIN.length)
            note(prompt,I18n.t("按顺序点按拼音首字母，看看能否选出上面的句子。"),true);
        LinearLayout box=card(body,false);
        final TextView[] letters=new TextView[PINYIN.length];
        final TextView value=ui.label("",17,ui.text,true);
        for (int r=0;typed<PINYIN.length && r<2;r++) {
            LinearLayout row=line();
            for (int j=0;j<4;j++) {
                final int key=4*r+j;
                TextView letter=ui.pillButton(PINYIN[key].substring(0,1),key==typed?1:2,new View.OnClickListener() {
                    public void onClick(View v) {
                        if (typed!=key) return;
                        if (++typed==PINYIN.length) { draw(INITIALS); return; }
                        mark(letters[key],false);
                        mark(letters[typed],true);
                        letters[typed].requestRectangleOnScreen(new android.graphics.Rect(
                                0,0,letters[typed].getWidth(),letters[typed].getHeight()));
                        value.setText("wmyqqcfb".substring(0,typed)+"│");
                    }
                });
                letters[key]=letter;
                letter.setTag("initial."+key);
                letter.setContentDescription(PHRASE.substring(key,key+1)+" · "+PINYIN[key]);
                letter.setEnabled(key==typed);
                letter.setAlpha(key<=typed ? 1f:.45f);
                letter.setPadding(0,0,0,0);
                LinearLayout group=column();
                group.setGravity(Gravity.CENTER_HORIZONTAL);
                group.addView(ui.label(PINYIN[key],13,ui.dim,false));
                group.addView(letter,new LinearLayout.LayoutParams(-1,ui.px(46)));
                LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(0,-2,1);
                lp.setMargins(ui.px(2),ui.px(4),ui.px(2),ui.px(4));
                row.addView(group,lp);
            }
            box.addView(row);
        }
        boolean complete=typed>PINYIN.length;
        LinearLayout result=line();
        value.setText(complete?PHRASE:"wmyqqcfb".substring(0,typed)+"│");
        result.addView(value,new LinearLayout.LayoutParams(0,-2,1));
        result.addView(ui.pillButton(I18n.t("重置"),0,new View.OnClickListener() {
            public void onClick(View v) { typed=0; draw(INITIALS); }
        }));
        box.addView(result);
        if (complete) {
            note(box,I18n.t("输入正确，可以试试下一项。"),false);
            box.addView(ui.pillButton(I18n.t("完成"),1,new View.OnClickListener() {
                public void onClick(View v) { draw(HOME); }
            }));
        } else if (typed==PINYIN.length) {
            if (candidates==null) {
                note(box,I18n.t("正在预测"),false);
                loadExample();
            } else if (candidates.length==0) {
                note(box,I18n.t("暂时无法加载试打候选"),false);
            } else {
                for (int i=0;i<Math.min(3,candidates.length);i++) {
                    final String word=candidates[i];
                    TextView choice=ui.pillButton(word,2,new View.OnClickListener() {
                        public void onClick(View v) {
                            if (!PHRASE.equals(word)) {
                                android.widget.Toast.makeText(FeatureTourActivity.this,I18n.t("再选一次"),android.widget.Toast.LENGTH_SHORT).show();
                                return;
                            }
                            typed++;
                            completed|=1<<INITIALS;
                            draw(INITIALS);
                        }
                    });
                    choice.setTag("initial.pick."+i);
                    LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
                    lp.topMargin=ui.px(5);
                    box.addView(choice,lp);
                }
            }
        }
    }

    private void mark(TextView letter,boolean active) {
        letter.setEnabled(active);
        letter.setAlpha(1f);
        letter.setTextColor(active ? ui.onAccent : ui.accent);
        letter.setBackground(ui.ripple(ui.round(active ? ui.accent : ui.tonal,100)));
    }

    // Only the fixed example reaches the local model. Read single-character
    // pronunciations without allocating the full IME or opening user records.
    private String[] example() throws IOException {
        ArrayList<String> words=new ArrayList<>(), syllables=new ArrayList<>();
        ArrayList<short[]> ids=new ArrayList<>();
        try (BufferedReader in=new BufferedReader(new InputStreamReader(ModelAssets.open(this,"lexicon.tsv"),"UTF-8"),65536)) {
            for (String row;(row=in.readLine())!=null;) {
                if (Thread.currentThread().isInterrupted()) return new String[0];
                if (row.indexOf('\t')!=1) continue;
                int end=row.indexOf('\t',2);
                if (end<3 || end>10 || syllables.size()>=Short.MAX_VALUE) continue;
                words.add(row.substring(0,1));
                ids.add(new short[]{(short)syllables.size()});
                syllables.add(row.substring(2,end));
            }
        }
        try (InputStream src=getAssets().open("aligned-zh.bin");
             AlignedInitials model=new AlignedInitials(src,words,ids,syllables,words.size())) {
            AlignedInitials.Result result=model.predict("","wmyqqcfb",Collections.<String>emptyList());
            return result==null ? new String[0] : result.text;
        }
    }

    private void loadExample() {
        if (pending) return;
        pending=true;
        loader=new Thread(new Runnable() { public void run() {
            String[] result;
            try { result=example(); }
            catch (IOException | RuntimeException | LinkageError ex) { result=new String[0]; }
            final String[] choices=result;
            runOnUiThread(new Runnable() { public void run() {
                if (isFinishing() || isDestroyed()) return;
                pending=false;
                candidates=choices;
                if (page==INITIALS && typed==PINYIN.length) draw(INITIALS);
            }});
        }},"prelude-example");
        loader.start();
    }

    public void editKeyboard() { }
    public void practiceProgress() {
        if (practice.allDone()) completed|=1<<PRACTICE;
        heading.setText(I18n.t("打字练习")+"  "+Long.bitCount(practice.passed())+"/"+practice.order().size());
    }

    @Override public void onBackPressed() { if (page!=HOME) draw(HOME); else finish(); }

    @Override protected void onSaveInstanceState(Bundle b) {
        super.onSaveInstanceState(b);
        b.putInt("progress",completed);
        b.putInt("lesson",page);
        b.putInt("menu",menuY);
        b.putInt("count",typed);
        b.putInt("editStep",editStep);
        b.putInt("exitChoice",exitChoice);
        b.putInt("caret",caret);
        b.putInt("task",practice.task());
        b.putLong("passed",practice.passed());
    }
    @Override protected void onDestroy() {
        if (loader!=null) loader.interrupt();
        if (guide!=null) guide.close();
        super.onDestroy();
    }
}
