package com.shurufa.ime;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.Set;

/** A single draft spans category browsing, overlapping combinations, word previews and search. */
public final class InterestActivity extends Activity {
    static final int REQUEST=146;
    static final int CATEGORIES=0,BUNDLES=1,CHOSEN=2;
    private static final int ROOT=0,GROUP=1,PACK=2;
    private static final String ALL="*";

    static boolean available(SharedPreferences p) {
        return InputChoices.uses(p,"zh",InputChoices.DICTIONARY) && InputChoices.phonetic(InputChoices.saved(p,"zh"));
    }

    static String summary(Context context) {
        if (PredictionUpdates.interestError()) return I18n.t("部分词库无法读取，请重新选择");
        int count=PredictionUpdates.chosenInterests(context).size();
        return count==0 ? I18n.t("按兴趣选择拼音词库，可多选") : I18n.format("已启用 %d 个词库",count);
    }

    static void open(Activity host) {
        host.startActivityForResult(new Intent(host,InterestActivity.class),REQUEST);
    }

    static String packsLabel(int count) {
        return count==1 ? I18n.t("1 个词库") : I18n.format("%d 个词库",count);
    }

    static String wordsLabel(int count) {
        if (count==1) return I18n.t("1 个词条");
        String n=count<1000 ? Integer.toString(count) : java.text.NumberFormat.getIntegerInstance(
                java.util.Locale.forLanguageTag(I18n.current())).format(count);
        return I18n.format("%s 个词条",n);
    }

    // Keep the catalog and a pending write across rotations, without retaining the previous window.
    private static final class Session {
        final Handler main=new Handler(Looper.getMainLooper());
        final Context app;
        final Set<String> original,chosen;
        InterestActivity screen;
        InterestCatalog catalog;
        boolean failed,saving,saved,writeFailed;

        Session(Context app,Bundle state) {
            this.app=app;
            original=PredictionUpdates.chosenInterests(app);
            chosen=new LinkedHashSet<>(original);
            if (state!=null && state.containsKey("draft")) {
                Set<String> draft=new LinkedHashSet<>(state.getStringArrayList("draft"));
                if (state.getBoolean("saving") && original.equals(draft)) saved=true;
                else if (original.equals(new LinkedHashSet<>(state.getStringArrayList("initial")))) {
                    chosen.clear();
                    chosen.addAll(draft);
                }
            }
        }

        void load() {
            failed=false;
            new Thread(new Runnable() {
                public void run() {
                    try {
                        loaded(InterestCatalog.browse(PredictionUpdates.interestAssets(app)));
                    } catch (IOException | RuntimeException e) { loaded(null); }
                }
            },"Prelude-dictionaries").start();
        }

        private void loaded(final InterestCatalog data) {
            main.post(new Runnable() {
                public void run() {
                    catalog=data;
                    failed=data==null;
                    if (!failed) chosen.retainAll(data.packs.keySet());
                    if (screen!=null) screen.ready();
                }
            });
        }

        boolean changed() { return !chosen.equals(original) || PredictionUpdates.interestError(); }

        void save() {
            if (saving || !changed()) return;
            saving=true;
            Set<String> snapshot=new LinkedHashSet<>(chosen);
            PredictionUpdates.IO.execute(new Runnable() {
                public void run() {
                    try {
                        PredictionUpdates.saveInterests(app,catalog,original,snapshot);
                        complete(true);
                    } catch (IOException | RuntimeException e) { complete(false); }
                }
            });
        }

        private void complete(final boolean success) {
            main.post(new Runnable() {
                public void run() {
                    saved=success;
                    saving=false;
                    writeFailed=!success;
                    if (screen!=null) screen.ready();
                }
            });
        }
    }

    private PreludeUi ui;
    private Session session;
    private final ArrayList<Bundle> stack=new ArrayList<>();
    private int tab;
    private Bundle homes=new Bundle();
    private LinearLayout root,controls,top,tabs,band,bottom;
    private EditText search;
    private TextView title,scope,action,total,apply;
    private int controlsWidth;
    private boolean split;
    private ImageView clear;
    private ListView list;
    private InterestList adapter;
    private boolean rendering;
    private final Runnable filter=new Runnable() { public void run() { refresh(true); } };
    private int px(int dp) { return ui.px(dp); }
    private Bundle page() { return stack.get(stack.size()-1); }
    private int level() { return page().getInt("level",ROOT); }
    private String key() { return page().getString("id",""); }
    private InterestCatalog.Pack pack() { return level()==PACK ? session.catalog.packs.get(key()) : null; }
    private InterestCatalog.Group group() {
        if (level()!=GROUP || ALL.equals(key())) return null;
        return (tab==BUNDLES ? session.catalog.bundles : session.catalog.categories).get(key());
    }

    @Override protected void onCreate(Bundle state) {
        ui=new PreludeUi(this);
        setTheme(ui.dark ? android.R.style.Theme_Material_NoActionBar : android.R.style.Theme_Material_Light_NoActionBar);
        super.onCreate(state);
        getWindow().setStatusBarColor(ui.bg);
        getWindow().setNavigationBarColor(ui.bg);
        getWindow().getDecorView().setSystemUiVisibility(ui.dark ? 0 : View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR|0x10);
        if (state!=null) {
            if (state.containsKey("pages")) stack.addAll(state.<Bundle>getParcelableArrayList("pages"));
            if (state.containsKey("homes")) homes=state.getBundle("homes");
            tab=state.getInt("tab");
        }
        if (stack.isEmpty()) stack.add(new Bundle());
        session=(Session)getLastNonConfigurationInstance();
        if (session==null) {
            session=new Session(getApplicationContext(),state);
            session.load();
        }
        session.screen=this;
        ready();
    }

    @Override public Object onRetainNonConfigurationInstance() { return session; }

    @Override protected void onSaveInstanceState(Bundle state) {
        remember();
        state.putParcelableArrayList("pages",stack);
        state.putBundle("homes",homes);
        state.putInt("tab",tab);
        state.putStringArrayList("draft",new ArrayList<>(session.chosen));
        state.putStringArrayList("initial",new ArrayList<>(session.original));
        state.putBoolean("saving",session.saving || session.saved);
        super.onSaveInstanceState(state);
    }

    @Override protected void onDestroy() {
        if (session.screen==this) session.screen=null;
        if (search!=null) search.removeCallbacks(filter);
        super.onDestroy();
    }

    private LinearLayout row(boolean vertical) {
        LinearLayout v=new LinearLayout(this);
        if (vertical) v.setOrientation(LinearLayout.VERTICAL);
        else v.setGravity(Gravity.CENTER_VERTICAL);
        return v;
    }

    private ImageView icon(int res,String desc,String tag,View.OnClickListener click) {
        ImageView v=ui.icon(res,ui.dim,22);
        v.setPadding(px(13),px(13),px(13),px(13));
        v.setBackground(ui.ripple(null));
        v.setContentDescription(desc);
        v.setTag(tag);
        v.setOnClickListener(click);
        v.setLayoutParams(new LinearLayout.LayoutParams(px(48),px(48)));
        return v;
    }

    private void ready() {
        if (isFinishing() || isDestroyed()) return;
        if (session.saved) {
            setResult(RESULT_OK);
            Toast.makeText(this,session.chosen.isEmpty() ? I18n.t("已停用兴趣词库") : summary(this),Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        if (session.writeFailed) {
            session.writeFailed=false;
            Toast.makeText(this,I18n.t("保存失败，请检查存储空间"),Toast.LENGTH_LONG).show();
        }
        if (search!=null) search.removeCallbacks(filter);
        int width=getResources().getDisplayMetrics().widthPixels;
        int height=getResources().getDisplayMetrics().heightPixels;
        split=session.catalog!=null && !session.saving && (width>=px(830) || width>=px(520) && width>height);
        int edge=Math.max(px(4),(width-px(split ? 1024 : 640))/2);
        controlsWidth=width-edge*2;
        root=row(!split);
        root.setPadding(edge,px(4),edge,px(6));
        root.setBackgroundColor(ui.bg);
        root.setFocusableInTouchMode(true);
        controls=root;
        if (split) {
            controlsWidth=Math.min(px(352),controlsWidth*45/100);
            ScrollView left=new ScrollView(this);
            left.setFillViewport(true);
            controls=row(true);
            left.addView(controls);
            root.addView(left,new LinearLayout.LayoutParams(controlsWidth,-1));
        }
        top=row(false);
        top.addView(icon(R.drawable.ic_back,I18n.t("返回"),"interests.back",new View.OnClickListener() {
            public void onClick(View v) { onBackPressed(); }
        }));
        title=ui.label(I18n.t("兴趣词库"),20,ui.text,true);
        ui.fitLines(title,13,20,2);
        top.addView(title,new LinearLayout.LayoutParams(0,-2,1));
        top.addView(icon(R.drawable.ic_about,I18n.t("词库说明"),"interests.help",new View.OnClickListener() {
            public void onClick(View v) { help(); }
        }));
        controls.addView(top);
        setContentView(root);
        if (session.catalog==null || session.saving) {
            list=null; search=null; adapter=null;
            LinearLayout center=row(true);
            center.setGravity(Gravity.CENTER);
            if (!session.failed) center.addView(new ProgressBar(this),px(32),px(32));
            TextView label=ui.label(session.failed ? I18n.t("词库读取失败，已保留原选择") :
                    session.saving ? I18n.t("正在保存…") : I18n.t("正在读取词库…"),15,ui.dim,false);
            label.setPadding(px(16),px(14),px(16),px(14));
            center.addView(label);
            if (session.failed) center.addView(ui.pillButton(I18n.t("重试"),2,new View.OnClickListener() {
                public void onClick(View v) { session.load(); ready(); }
            }));
            root.addView(center,new LinearLayout.LayoutParams(-1,0,1));
            return;
        }
        buildSearch();
        buildTabs();
        list=new ListView(this);
        list.setItemsCanFocus(true);
        list.setTag("interests.list");
        list.setDivider(null);
        list.setSelector(android.R.color.transparent);
        list.setClipToPadding(false);
        list.setPadding(px(10),0,px(10),px(8));
        list.setOnScrollListener(new android.widget.AbsListView.OnScrollListener() {
            public void onScrollStateChanged(android.widget.AbsListView v,int state) {
                if (state==SCROLL_STATE_TOUCH_SCROLL && search.hasFocus()) hideInput();
            }
            public void onScroll(android.widget.AbsListView v,int a,int b,int n) {}
        });
        adapter=new InterestList(this,ui,session.catalog,session.chosen);
        list.setAdapter(adapter);
        root.addView(list,split ? new LinearLayout.LayoutParams(0,-1,1) : new LinearLayout.LayoutParams(-1,0,1));
        if (split) controls.addView(new View(this),new LinearLayout.LayoutParams(-1,0,1));
        buildFooter();
        renderPage();
        if (!split) root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            public void onLayoutChange(View v,int l,int t,int r,int b,int ol,int ot,int or,int ob) {
                if (v==root && list!=null && b-t!=ob-ot) adjustForKeyboard(b-t);
            }
        });
    }

    // On a small phone the editor and the keyboard can otherwise leave zero pixels for results.
    private void adjustForKeyboard(int available) {
        boolean typing=!split && available>0 && available+px(70)<px(getResources().getConfiguration().screenHeightDp);
        boolean compact=typing && available<px(390);
        boolean minimal=typing && available<px(310);
        top.setVisibility(compact ? View.GONE : View.VISIBLE);
        bottom.setVisibility(compact ? View.GONE : View.VISIBLE);
        tabs.setVisibility(level()==ROOT && !minimal ? View.VISIBLE : View.GONE);
        boolean hasAction=level()==PACK || !adapter.visible.members.isEmpty();
        band.setVisibility(hasAction && !minimal ? View.VISIBLE : View.GONE);
    }

    private void buildSearch() {
        LinearLayout field=row(false);
        field.setBackground(ui.round(ui.field,18));
        ImageView lens=ui.icon(R.drawable.ic_search,ui.dim,20);
        lens.setPadding(px(14),0,px(6),0);
        field.addView(lens,px(40),px(48));
        search=ui.field("","");
        search.setTag("interests.search");
        search.setBackground(null);
        search.setTextSize(15);
        search.setMinHeight(px(48));
        search.setPadding(px(4),0,0,0);
        search.setSingleLine(true);
        search.setSaveEnabled(false);
        search.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        search.setFilters(new InputFilter[]{new InputFilter.LengthFilter(64)});
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH|EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        search.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            public boolean onEditorAction(TextView v,int id,android.view.KeyEvent e) {
                if (id!=EditorInfo.IME_ACTION_SEARCH) return false;
                hideInput();
                return true;
            }
        });
        field.addView(search,new LinearLayout.LayoutParams(0,-2,1));
        clear=icon(R.drawable.ic_close,I18n.t("清除搜索"),"interests.clear",new View.OnClickListener() {
            public void onClick(View v) { resetFilter(); }
        });
        clear.setVisibility(View.GONE);
        field.addView(clear);
        LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-1,-2);
        lp.setMargins(px(12),px(6),px(12),px(4));
        controls.addView(field,lp);
        search.addTextChangedListener(new TextWatcher() {
            public void afterTextChanged(Editable e) {
                clear.setVisibility(e.length()>0 ? View.VISIBLE : View.GONE);
                if (!rendering) {
                    search.removeCallbacks(filter);
                    search.postDelayed(filter,90);
                }
            }
            public void beforeTextChanged(CharSequence text,int start,int count,int after) {}
            public void onTextChanged(CharSequence text,int start,int before,int count) {}
        });
    }

    private void buildTabs() {
        tabs=row(false);
        tabs.setPadding(px(10),px(4),px(10),px(8));
        for (int i=0;i<3;i++) {
            final int next=i;
            TextView t=ui.label("",15,ui.dim,true);
            t.setTag("interests.tab."+i);
            t.setGravity(Gravity.CENTER);
            ui.fit(t,11,15);
            t.setMinHeight(px(48));
            t.setOnClickListener(new View.OnClickListener() {
                public void onClick(View v) { switchTab(next); }
            });
            tabs.addView(t,new LinearLayout.LayoutParams(0,-2,1));
        }
        controls.addView(tabs);
        action=ui.pillButton("",0,new View.OnClickListener() {
            public void onClick(View v) { selectGroup(); }
        });
        action.setTag("interests.bulk");
        action.setTextColor(ui.accent);
        action.setMaxWidth(Math.max(px(100),Math.min(px(200),controlsWidth/2)));
        ui.fitLines(action,11,15,2);
        action.setPadding(px(10),0,px(10),0);
        band=row(false);
        band.setPadding(px(13),0,px(7),0);
        scope=ui.label("",14,ui.dim,true);
        scope.setTag("interests.scope");
        ui.fitLines(scope,11,14,2);
        band.setMinimumHeight(px(48));
        band.addView(scope,new LinearLayout.LayoutParams(0,-2,1));
        band.addView(action);
        controls.addView(band);
    }

    private void buildFooter() {
        bottom=row(false);
        bottom.setPadding(px(13),px(8),px(12),px(4));
        total=ui.label("",15,ui.text,true);
        total.setTag("interests.total");
        total.setGravity(Gravity.CENTER_VERTICAL);
        total.setMinHeight(px(48));
        ui.fitLines(total,11,15,2);
        total.setPadding(0,0,px(6),0);
        total.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        bottom.addView(total,new LinearLayout.LayoutParams(0,-2,1));
        apply=ui.pillButton(I18n.t("应用"),1,new View.OnClickListener() {
            public void onClick(View v) {
                hideInput();
                remember();
                session.save();
                if (session.saving) ready();
            }
        });
        apply.setTag("interests.apply");
        apply.setMinWidth(px(96));
        apply.setMaxWidth(Math.max(px(96),controlsWidth*2/5));
        ui.fitLines(apply,11,15,2);
        bottom.addView(apply);
        controls.addView(bottom);
    }

    private void hideInput() {
        if (search==null) return;
        InputMethodManager manager=getSystemService(InputMethodManager.class);
        if (manager!=null) manager.hideSoftInputFromWindow(search.getWindowToken(),0);
        root.requestFocus();
    }

    private void remember() {
        if (list==null) return;
        search.removeCallbacks(filter);
        page().putString("query",search.getText().toString());
        page().putInt("position",list.getFirstVisiblePosition());
        View first=list.getChildAt(0);
        page().putInt("offset",first==null ? 0 : first.getTop()-list.getPaddingTop());
    }

    private void switchTab(int next) {
        hideInput();
        if (tab==next) { list.setSelection(0); return; }
        remember();
        homes.putBundle(String.valueOf(tab),page());
        tab=next;
        Bundle saved=homes.getBundle(String.valueOf(next));
        stack.set(0,saved==null ? new Bundle() : saved);
        renderPage();
    }

    private void push(int depth,String id) {
        remember();
        hideInput();
        Bundle next=new Bundle();
        next.putInt("level",depth);
        next.putString("id",id);
        if (depth==PACK && adapter.hasMatchedWord(session.catalog.packs.get(id)))
            next.putString("query",page().getString("query",""));
        stack.add(next);
        renderPage();
    }

    void openGroup(InterestCatalog.Group g) { push(GROUP,g==null ? ALL : g.id); }
    void preview(InterestCatalog.Pack p) { push(PACK,p.id); }

    private void renderPage() {
        // A process may have been recreated after an app update removed an old topic.
        while (stack.size()>1 && ((level()==PACK && pack()==null) ||
                (level()==GROUP && !ALL.equals(key()) && group()==null)))
            stack.remove(stack.size()-1);
        String label=level()==ROOT ? I18n.t("兴趣词库") : level()==PACK ? pack().title :
                group()==null ? I18n.t("全部词库") : tab==BUNDLES ? group().title : I18n.t(group().title);
        title.setText(label);
        if (android.os.Build.VERSION.SDK_INT>=28) title.setAccessibilityPaneTitle(label);
        search.removeCallbacks(filter);
        rendering=true;
        search.setHint(level()==PACK ? I18n.t("搜索词条或拼音") : I18n.t("搜索词库、词条或拼音"));
        search.setText(page().getString("query",""));
        search.setSelection(search.length());
        rendering=false;
        refresh(false);
        list.setSelectionFromTop(page().getInt("position"),page().getInt("offset"));
    }

    private void refresh(boolean reset) {
        if (list==null) return;
        adapter.filter(tab,level()==ROOT,group(),pack(),search.getText().toString());
        indicators();
        if (reset) list.setSelection(0);
    }

    private void indicators() {
        Set<String> selected=session.chosen;
        if (level()==ROOT) {
            String[] names={I18n.t("分类"),I18n.t("组合"),I18n.format("已选 %d",selected.size())};
            for (int i=0;i<names.length;i++) {
                TextView t=(TextView)tabs.getChildAt(i);
                t.setText(names[i]);
                t.setSelected(i==tab);
                t.setTextColor(i==tab ? ui.onTonal : ui.dim);
                t.setBackground(ui.ripple(ui.round(i==tab ? ui.tonal : 0,24)));
            }
        }
        boolean clearAll=level()==ROOT && tab==CHOSEN && !adapter.searching();
        int shown=adapter.visible.members.size(),picked=adapter.visible.selected(selected);
        adjustForKeyboard(root.getHeight());
        if (level()==PACK) {
            action.setVisibility(View.VISIBLE);
            scope.setText(wordsLabel(adapter.termCount));
            boolean active=selected.contains(key());
            action.setText(active ? I18n.t("取消选择") : I18n.t("选用词库"));
            action.setSelected(active);
        } else {
            action.setSelected(false);
            boolean showClear=clearAll || (shown==picked && tab!=CHOSEN);
            action.setVisibility(tab!=CHOSEN || clearAll ? View.VISIBLE : View.GONE);
            scope.setText(clearAll || tab==CHOSEN ? packsLabel(shown) :
                    I18n.format("已选 %d / %d",picked,shown));
            action.setText(clearAll ? I18n.t("清空选择") : showClear ? I18n.t("取消全选") : I18n.t("全选"));
        }
        int words=session.catalog.count(selected);
        boolean twoLines=controlsWidth<px(315) || getResources().getConfiguration().fontScale>1.2f || !"zh".equals(ui.language);
        total.setText(packsLabel(selected.size())+(twoLines ? "\n" : " · ")+wordsLabel(words));
        apply.setEnabled(session.changed());
        apply.setAlpha(apply.isEnabled() ? 1f : .48f);
    }

    void toggle(InterestCatalog.Pack p) {
        if (!session.chosen.add(p.id)) session.chosen.remove(p.id);
        changed();
    }

    void toggle(InterestCatalog.Group g) {
        g.select(session.chosen,g.selected(session.chosen)!=g.members.size());
        changed();
    }

    private void changed() {
        // On the selected tab unchecking a dictionary must also remove its row.
        if (level()==ROOT && tab==CHOSEN) refresh(false);
        else { adapter.notifyDataSetChanged(); indicators(); }
    }

    private void selectGroup() {
        // Never act on a stale set while the search field is still being debounced.
        if (level()==PACK) { toggle(pack()); return; }
        search.removeCallbacks(filter);
        refresh(false);
        if (tab==CHOSEN) {
            if (adapter.searching()) return;
            ui.dialog(I18n.t("清空选择"),I18n.t("应用后停用所有兴趣词库，保留我的词库和输入记录。"),null,
                    new PreludeUi.Btn(I18n.t("取消"),0,null),
                    new PreludeUi.Btn(I18n.t("清空选择"),1,new Runnable() {
                        public void run() { session.chosen.clear(); changed(); }
                    })).show();
        } else if (!adapter.visible.members.isEmpty()) toggle(adapter.visible);
    }

    void resetFilter() { search.setText(""); }

    private void help() {
        hideInput();
        ui.dialog(I18n.t("词库说明"),I18n.t("兴趣词库随应用提供，用于中文全键拼音和九键拼音。搜索和选择都在本机完成。")+"\n\n"+
                I18n.t("可搜名称、词条、拼音、首字母或九键数字。")+"\n\n"+
                I18n.t("点词库右侧的箭头可预览词条。组合会勾选其中的词库，同一个词库在所有组合中同步。")+"\n\n"+
                I18n.t("重复词条只计一次，优先使用我的词库中的读音。点「应用」保存，正在输入时会等本次输入结束再生效。"),
                null,new PreludeUi.Btn(I18n.t("知道了"),1,null)).show();
    }

    @Override public void onBackPressed() {
        if (session.saving) return;
        hideInput();
        if (stack.size()>1 && list!=null) {
            stack.remove(stack.size()-1);
            renderPage();
        } else if (!session.chosen.equals(session.original) && list!=null) {
            ui.dialog(I18n.t("放弃更改？"),I18n.t("这次选择还没有应用。"),null,
                    new PreludeUi.Btn(I18n.t("继续编辑"),0,null),
                    new PreludeUi.Btn(I18n.t("放弃更改"),1,new Runnable() {
                        public void run() { finish(); }
                    })).show();
        } else finish();
    }
}
