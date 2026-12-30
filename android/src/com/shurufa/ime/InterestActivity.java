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
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;

/** A single draft spans category browsing, overlapping combinations, word previews and search. */
public final class InterestActivity extends Activity {
    static final int REQUEST=146;
    static final int CATEGORIES=0,BUNDLES=1,CHOSEN=2,DOWNLOADED=3;
    private static final int ROOT=0,GROUP=1,PACK=2;
    private static final String ALL="*";

    static boolean available(SharedPreferences p,String code) {
        return InputChoices.uses(p,code,InputChoices.DICTIONARY)
                && (!"zh".equals(code) || InputChoices.phonetic(InputChoices.saved(p,code)))
                || InterestStore.installedCount(p,code)>0
                || !InterestStore.idsFor(java.util.Arrays.asList(p.getString(InterestStore.CHOSEN,"").split(" ")),code).isEmpty();
    }

    static String summary(Context context,String code) {
        int pending=InterestStore.pending(context,code),updates=InterestStore.attention(context,code);
        if (pending>0) return I18n.format("待下载 %d 个词库",pending);
        if (updates>0) return I18n.format("有 %d 项资源待处理",updates);
        int count=InterestStore.idsFor(PredictionUpdates.chosenInterests(context),code).size();
        int downloaded=InterestStore.installedCount(context,code);
        return downloaded==0 ? ("zh".equals(code) ? I18n.t("按兴趣选择拼音词库，可多选") : I18n.t("按地区和兴趣选择词库，可多选"))
                : I18n.t("已下载")+" "+downloaded+" · "+I18n.format("已启用 %d 个词库",count);
    }

    static void open(Activity host,String code) {
        host.startActivityForResult(new Intent(host,InterestActivity.class).putExtra("language",code),REQUEST);
    }

    static String region(String tag) {
        if (tag.isEmpty()) return I18n.t("全部地区");
        if (tag.length()==2) return I18n.t("通用");
        java.util.Locale region=java.util.Locale.forLanguageTag(tag);
        String name=region.getDisplayCountry(java.util.Locale.forLanguageTag(I18n.current()));
        return name.isEmpty() ? tag : name;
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

    static String bytes(int size) {
        return size<1024 ? size+" B" : ((size+1023)/1024)+" KB";
    }

    // Retain only application state during rotation, including a running batch and the draft.
    private static final class Session implements InterestStore.Progress {
        final Handler main=new Handler(Looper.getMainLooper());
        final Context app;
        final String code;
        final Set<String> original,chosen;
        InterestActivity screen;
        InterestStore.Library library;
        InterestCatalog catalog;
        boolean failed,saving,saved,checking,closing,edited;
        volatile boolean cancelled,committing;
        int done,total;
        long lastNotice,lastProgress;
        String message;

        Session(Context app,Bundle state,String code) {
            this.app=app;
            this.code=code;
            original=InterestStore.idsFor(PredictionUpdates.chosenInterests(app),code);
            chosen=new LinkedHashSet<>(original);
            if (state!=null && state.containsKey("draft")) {
                Set<String> draft=new LinkedHashSet<>(state.getStringArrayList("draft"));
                if (state.getBoolean("saving") && original.equals(draft) && InterestStore.pending(app,code)==0) saved=true;
                else if (original.equals(new LinkedHashSet<>(state.getStringArrayList("initial")))) {
                    chosen.clear();
                    chosen.addAll(draft);
                }
            }
        }

        void load() {
            failed=false;
            InterestStore.IO.execute(new Runnable() {
                public void run() {
                    try {
                        final InterestStore.Library data=InterestStore.browse(app);
                        main.post(new Runnable() { public void run() {
                            bind(data);
                            if (screen!=null) screen.ready();
                        }});
                        if (InterestStore.autoDue(app)) {
                            final InterestStore.Library updated=InterestStore.check(app);
                            main.post(new Runnable() { public void run() {
                                if (library!=data || saving) return;
                                bind(updated);
                                if (screen!=null) screen.redraw();
                            }});
                        }
                    } catch (IOException | RuntimeException bad) {
                        main.post(new Runnable() { public void run() {
                            if (library!=null) return;
                            failed=true;
                            if (screen!=null) screen.ready();
                        }});
                    }
                }
            });
        }

        private void bind(InterestStore.Library data) {
            // Keep unrelated draft edits while reflecting a per-pack switch,
            // deletion or recall immediately in every category and combination.
            Set<String> active=InterestStore.idsFor(data.chosen,code);
            for (String id:original) if (!active.contains(id)) chosen.remove(id);
            for (String id:active) if (!original.contains(id)) chosen.add(id);
            library=data;
            catalog=data.forLanguage(code);
            original.clear();
            original.addAll(active);
            chosen.retainAll(catalog.packs.keySet());
            for (String id:catalog.directory.previews)
                if (catalog.packs.get(id).previewOnly()) chosen.remove(id);
        }

        boolean changed() { return !chosen.equals(original) || catalog.missing(chosen)>0; }

        synchronized void cancel() {
            if (!committing) cancelled=true;
        }

        public boolean step(final int count,int size) {
            synchronized (this) {
                if (cancelled) return false;
                if (count==size) committing=true;
            }
            long now=android.os.SystemClock.elapsedRealtime();
            if (now-lastNotice>=600) {
                lastNotice=now;
                LanguageDownloads.interestNotice(app,count*100/Math.max(1,size),code);
            }
            if (count!=size && now-lastProgress<80) return true;
            lastProgress=now;
            main.post(new Runnable() { public void run() {
                done=count;
                if (saving && screen!=null) screen.indicators();
            }});
            return true;
        }

        void run(final Set<String> wanted,final Set<String> downloads,final String delete,
                 final boolean close,final boolean check) {
            if (saving || library==null) return;
            saving=true;
            closing=close;
            checking=check;
            cancelled=false;
            committing=false;
            total=downloads.size();
            done=0;
            lastNotice=lastProgress=0;
            final InterestStore.Library current=library;
            if (screen!=null) screen.indicators();
            InterestStore.IO.execute(new Runnable() {
                public void run() {
                    InterestStore.Library data=null;
                    String error=null;
                    try {
                        data=check ? InterestStore.check(app) :
                                InterestStore.change(app,current,current.replacing(code,wanted),downloads,delete,Session.this);
                    } catch (InterestStore.Unlisted unavailable) {
                        error=I18n.t("该词库尚未上架，请稍后检查更新。");
                    } catch (InterestStore.Cancelled stopped) {
                        error=I18n.t("已取消下载");
                    } catch (InterestStore.Changed changed) {
                        error=I18n.t("词库目录已变化，请确认选择后重试");
                    } catch (InterestStore.Incompatible incompatible) {
                        error=I18n.t("请先更新应用");
                    } catch (IOException | RuntimeException e) {
                        error=check ? I18n.t("检查失败") : !downloads.isEmpty()
                                ? I18n.t("下载或验证失败，已保留原词库") : I18n.t("保存失败，请检查存储空间");
                    }
                    if (!downloads.isEmpty()) LanguageDownloads.interestNotice(app,-1,code);
                    if (data==null) try { data=InterestStore.browse(app); }
                    catch (IOException | RuntimeException ignored) { }
                    complete(data,error,delete);
                }
            });
        }

        private void complete(final InterestStore.Library data,final String error,final String delete) {
            main.post(new Runnable() { public void run() {
                saving=false;
                saved=closing && error==null;
                if (data!=null) bind(data);
                message=error;
                if (error==null) {
                    edited=true;
                    if (delete!=null) chosen.remove(delete);
                    if (checking) message=catalog.attention.isEmpty() ? I18n.t("已是最新版本")
                            : I18n.format("有 %d 项资源待处理",catalog.attention.size());
                }
                if (screen!=null) screen.redraw();
            }});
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
    private android.widget.HorizontalScrollView regions;
    private String filterRegion="";
    private ImageView check;
    private ProgressBar progress;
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
        return (tab==BUNDLES ? session.catalog.bundles : adapter.sections).get(key());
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
            filterRegion=state.getString("region","");
        }
        if (stack.isEmpty()) stack.add(new Bundle());
        session=(Session)getLastNonConfigurationInstance();
        if (session==null) {
            String code=getIntent().getStringExtra("language");
            if (code==null || I18n.index(code)<0) code="zh";
            session=new Session(getApplicationContext(),state,code);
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
        state.putString("region",filterRegion);
        state.putStringArrayList("draft",new ArrayList<>(session.chosen));
        state.putStringArrayList("initial",new ArrayList<>(session.original));
        state.putBoolean("saving",session.saving && session.closing || session.saved);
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

    boolean enabled(String id) { return session.original.contains(id); }

    private void redraw() {
        if (isFinishing() || isDestroyed()) return;
        if (session.saved || list==null) { ready(); return; }
        remember();
        adapter=new InterestList(this,ui,session.catalog,session.chosen);
        buildRegions();
        list.setAdapter(adapter);
        renderPage();
        report();
    }

    private void report() {
        if (session.edited) setResult(RESULT_OK);
        if (session.message!=null) {
            Toast.makeText(this,session.message,Toast.LENGTH_LONG).show();
            session.message=null;
        }
    }

    private void ready() {
        if (isFinishing() || isDestroyed()) return;
        if (session.saved) {
            setResult(RESULT_OK);
            Toast.makeText(this,session.chosen.isEmpty() ? I18n.t("已停用兴趣词库") : summary(this,session.code),Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        if (search!=null) search.removeCallbacks(filter);
        int width=getResources().getDisplayMetrics().widthPixels;
        int height=getResources().getDisplayMetrics().heightPixels;
        split=session.catalog!=null && (width>=px(830) || width>=px(520) && width>height);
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
        check=icon(R.drawable.ic_catalog_sync,I18n.t("检查更新"),"interests.check",new View.OnClickListener() {
            public void onClick(View v) { checkUpdates(); }
        });
        check.setEnabled(session.catalog!=null);
        top.addView(check);
        top.addView(icon(R.drawable.ic_about,I18n.t("词库说明"),"interests.help",new View.OnClickListener() {
            public void onClick(View v) { help(); }
        }));
        controls.addView(top);
        progress=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);
        progress.setVisibility(View.INVISIBLE);
        controls.addView(progress,new LinearLayout.LayoutParams(-1,px(6)));
        setContentView(root);
        if (session.catalog==null) {
            list=null; search=null; adapter=null;
            LinearLayout center=row(true);
            center.setGravity(Gravity.CENTER);
            if (!session.failed) center.addView(new ProgressBar(this),px(32),px(32));
            TextView label=ui.label(session.failed ? I18n.t("词库读取失败，已保留原选择") :
                    I18n.t("正在读取词库…"),15,ui.dim,false);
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
        buildRegions();
        list.setAdapter(adapter);
        root.addView(list,split ? new LinearLayout.LayoutParams(0,-1,1) : new LinearLayout.LayoutParams(-1,0,1));
        if (split) controls.addView(new View(this),new LinearLayout.LayoutParams(-1,0,1));
        buildFooter();
        renderPage();
        report();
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
        if (regions!=null) regions.setVisibility(level()==ROOT && tab==CATEGORIES && !compact ? View.VISIBLE : View.GONE);
        boolean hasAction=level()==PACK || tab==DOWNLOADED || !adapter.visible.members.isEmpty();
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
        for (int i=0;i<4;i++) {
            final int next=i;
            TextView t=ui.label("",15,ui.dim,true);
            t.setTag("interests.tab."+i);
            t.setGravity(Gravity.CENTER);
            ui.fitLines(t,10,15,2);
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

    private void buildRegions() {
        if (regions!=null && regions.getParent()!=null) ((LinearLayout)regions.getParent()).removeView(regions);
        regions=null;
        Set<String> labels=new LinkedHashSet<>();
        for (InterestCatalog.Pack p:session.catalog.packs.values()) labels.add(p.locale);
        if (labels.size()<2) { filterRegion=""; return; }
        if (!labels.contains(filterRegion)) filterRegion="";
        regions=new android.widget.HorizontalScrollView(this);
        regions.setTag("interests.regions");
        regions.setHorizontalScrollBarEnabled(false);
        LinearLayout choices=row(false);
        choices.setPadding(px(12),0,px(12),px(4));
        regions.addView(choices);
        controls.addView(regions,controls.indexOfChild(tabs)+1,new LinearLayout.LayoutParams(-1,-2));
        ArrayList<String> ordered=new ArrayList<>(labels);
        ordered.remove(session.code);
        if (labels.contains(session.code)) ordered.add(0,session.code);
        ordered.add(0,"");
        for (final String tag:ordered) {
            TextView button=ui.label(region(tag),14,ui.dim,true);
            button.setTag("interests.region."+tag);
            button.setGravity(Gravity.CENTER);
            button.setPadding(px(14),0,px(14),0);
            button.setMinHeight(px(44));
            LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(-2,-2);
            params.rightMargin=px(5);
            choices.addView(button,params);
            button.setOnClickListener(new View.OnClickListener() { public void onClick(View v) {
                if (session.saving || filterRegion.equals(tag)) return;
                filterRegion=tag;
                selectRegion(choices);
                refresh(true);
            }});
        }
        selectRegion(choices);
    }

    private void selectRegion(LinearLayout options) {
        adapter.region(filterRegion);
        for (int i=0;i<options.getChildCount();i++) {
            TextView button=(TextView)options.getChildAt(i);
            boolean chosen=button.getTag().equals("interests.region."+filterRegion);
            button.setSelected(chosen);
            button.setTextColor(chosen ? ui.onTonal : ui.dim);
            button.setBackground(ui.ripple(ui.round(chosen ? ui.tonal : ui.card,16)));
            if (chosen) button.post(new Runnable() { public void run() {
                if (regions!=null && button.isAttachedToWindow())
                    regions.smoothScrollTo(button.getLeft()-(regions.getWidth()-button.getWidth())/2,0);
            }});
        }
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
                if (session.saving) { session.cancel(); indicators(); return; }
                requestSave();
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

    boolean expandedShortcuts() { return page().getBoolean("shortcuts",false); }

    void toggleShortcuts() {
        page().putBoolean("shortcuts",!expandedShortcuts());
        refresh(false);
    }

    void saveShortcut(final String text) {
        if (session.saving) return;
        hideInput();
        if (QuickText.list(this).contains(text)) {
            Toast.makeText(this,I18n.t("已加入快速输入"),Toast.LENGTH_SHORT).show();
            return;
        }
        ui.dialog(I18n.t("添加快速输入"),text+"\n\n"+I18n.t("保存后可在各语言键盘的快速输入中使用。删除词库后仍会保留。"),null,
                new PreludeUi.Btn(I18n.t("取消"),0,null),new PreludeUi.Btn(I18n.t("保存"),1,new Runnable() {
            public void run() {
                java.util.List<String> items=QuickText.list(InterestActivity.this);
                if (!items.contains(text)) {
                    items.add(text);
                    QuickText.save(InterestActivity.this,items);
                }
                setResult(RESULT_OK);
                adapter.notifyDataSetChanged();
                Toast.makeText(InterestActivity.this,I18n.t("已加入快速输入"),Toast.LENGTH_SHORT).show();
            }
        })).show();
    }

    private void renderPage() {
        // A process may have been recreated after an app update removed an old topic.
        while (stack.size()>1 && ((level()==PACK && pack()==null) ||
                (level()==GROUP && !ALL.equals(key()) && group()==null)))
            stack.remove(stack.size()-1);
        String label=level()==ROOT ? I18n.t("兴趣词库")+" · "+I18n.name(session.code) :
                level()==PACK ? InterestList.name(pack()) :
                group()==null ? I18n.t("全部词库") : tab==BUNDLES ? InterestList.name(group()) : I18n.t(group().title);
        title.setText(label);
        if (android.os.Build.VERSION.SDK_INT>=28) title.setAccessibilityPaneTitle(label);
        search.removeCallbacks(filter);
        rendering=true;
        search.setHint("zh".equals(session.code)
                ? level()==PACK ? I18n.t("搜索词条或拼音") : I18n.t("搜索词库、词条或拼音")
                : level()==PACK ? I18n.t("搜索词条或读音") : I18n.t("搜索词库、词条或地区"));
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
            String[] names={I18n.t("分类"),I18n.t("组合"),I18n.format("已选 %d",selected.size()),
                    I18n.t("已下载")+(session.catalog.attention.isEmpty() ? "" : " •")};
            for (int i=0;i<names.length;i++) {
                TextView t=(TextView)tabs.getChildAt(i);
                t.setText(names[i]);
                t.setSelected(i==tab);
                t.setTextColor(i==tab ? ui.onTonal : ui.dim);
                t.setBackground(ui.ripple(ui.round(i==tab ? ui.tonal : 0,24)));
            }
        }
        boolean clearAll=level()==ROOT && tab==CHOSEN && !adapter.searching();
        int shown=adapter.visible.selectable,picked=adapter.visible.selected(selected);
        adjustForKeyboard(root.getHeight());
        if (level()==PACK) {
            action.setVisibility(View.VISIBLE);
            scope.setText(pack().local==null ? wordsLabel(pack().count)+" · "+bytes(pack().size)
                    : adapter.searching() ? I18n.format("%d 个结果",adapter.termCount) : wordsLabel(pack().count));
            boolean active=selected.contains(key());
            action.setText(pack().previewOnly() ? I18n.t("检查更新") :
                    active ? I18n.t("取消选择") : I18n.t("选用词库"));
            action.setSelected(active);
        } else if (tab==DOWNLOADED) {
            int updates=session.catalog.attention.size();
            action.setVisibility(View.VISIBLE);
            action.setText(updates>0 ? I18n.t("全部更新") : I18n.t("检查更新"));
            action.setSelected(false);
            scope.setText(updates>0 ? I18n.format("有 %d 项资源待处理",updates) :
                    InterestStore.checked(this)==0 ? packsLabel(shown) : I18n.t("上次检查 ")+PredictionSettings.date(InterestStore.checked(this)));
        } else if (shown==0 && !adapter.visible.members.isEmpty()) {
            action.setVisibility(View.VISIBLE);
            action.setSelected(false);
            scope.setText(I18n.t("预览")+" · "+packsLabel(adapter.visible.members.size()));
            action.setText(I18n.t("检查更新"));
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
        int missing=session.catalog.missing(selected);
        if (session.saving) {
            total.setText(session.checking ? I18n.t("正在检查") : session.total==0 ? I18n.t("正在保存…") :
                    I18n.t("正在下载更新")+" "+session.done+" / "+session.total);
            apply.setText(I18n.t("取消"));
            apply.setEnabled(session.done<session.total && !session.cancelled && !session.committing);
        } else {
            total.setText(missing>0 ? I18n.format("待下载 %d 个词库",missing)+" · "+bytes(session.catalog.bytes(selected,false)) :
                    packsLabel(selected.size())+(twoLines ? "\n" : " · ")+wordsLabel(words));
            apply.setText(missing>0 ? I18n.t("下载并启用") : I18n.t("应用"));
            apply.setEnabled(session.changed());
        }
        progress.setVisibility(session.saving && (session.checking || session.total>0) ? View.VISIBLE : View.INVISIBLE);
        progress.setIndeterminate(session.total==0);
        progress.setMax(Math.max(1,session.total));
        progress.setProgress(session.done);
        check.setEnabled(!session.saving);
        action.setEnabled(!session.saving);
        apply.setAlpha(apply.isEnabled() ? 1f : .48f);
    }

    void toggle(InterestCatalog.Pack p) {
        if (session.saving) return;
        if (p.previewOnly()) { checkUpdates(); return; }
        if (!session.chosen.add(p.id)) session.chosen.remove(p.id);
        changed();
    }

    void toggle(InterestCatalog.Group g) {
        if (session.saving) return;
        if (g.selectable==0) { checkUpdates(); return; }
        g.select(session.chosen,g.selected(session.chosen)!=g.selectable);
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
        if (tab==DOWNLOADED) {
            if (session.catalog.attention.isEmpty()) checkUpdates();
            else update(new LinkedHashSet<>(session.catalog.attention));
            return;
        }
        search.removeCallbacks(filter);
        refresh(false);
        if (tab==CHOSEN) {
            if (adapter.searching()) return;
            ui.dialog(I18n.t("清空选择"),I18n.t("仅停用当前语言的兴趣词库。下载的文件和输入记录会保留。"),null,
                    new PreludeUi.Btn(I18n.t("取消"),0,null),
                    new PreludeUi.Btn(I18n.t("清空选择"),1,new Runnable() {
                        public void run() { session.chosen.clear(); changed(); }
                    })).show();
        } else if (!adapter.visible.members.isEmpty()) toggle(adapter.visible);
    }

    void resetFilter() { search.setText(""); }

    private void requestSave() {
        final Set<String> desired=new LinkedHashSet<>(session.chosen);
        final Set<String> downloads=new LinkedHashSet<>(desired);
        downloads.removeAll(session.catalog.installed.keySet());
        request(desired,downloads,true,false);
    }

    private void checkUpdates() {
        request(new LinkedHashSet<>(session.original),Collections.<String>emptySet(),false,true);
    }

    void update(Set<String> ids) {
        request(new LinkedHashSet<>(session.original),ids,false,false);
    }

    private void request(final Set<String> desired,final Set<String> downloads,final boolean close,final boolean refresh) {
        if (session.saving) return;
        hideInput();
        final InterestStore.Library current=session.library;
        final Runnable run=new Runnable() { public void run() {
            if (session.library!=current) {
                Toast.makeText(InterestActivity.this,I18n.t("词库目录已变化，请确认选择后重试"),Toast.LENGTH_LONG).show();
                return;
            }
            session.run(desired,downloads,null,close,refresh);
        }};
        if (!refresh && downloads.isEmpty()) { run.run(); return; }
        if (!InterestSource.available()) {
            Toast.makeText(this,I18n.t("离线版无法下载兴趣词库"),Toast.LENGTH_LONG).show();
            return;
        }
        boolean metered=UpdateChecks.metered(this);
        if (!metered && (close || refresh)) { run.run(); return; }
        String label=refresh ? I18n.t("检查更新") : close ? I18n.t("下载并启用") : I18n.t("更新");
        String info=refresh ? I18n.t("仅检查版本，不自动下载。") :
                packsLabel(downloads.size())+" · "+bytes(session.catalog.bytes(downloads,!close));
        if (metered) info+="\n"+I18n.t("当前为计费网络，可能产生流量费用。");
        ui.dialog(label,info,null,new PreludeUi.Btn(I18n.t("取消"),0,null),
                new PreludeUi.Btn(I18n.t("继续"),1,run)).show();
    }

    boolean enable(InterestCatalog.Pack p,boolean on) {
        if (session.saving || p.local==null || session.catalog.packs.get(p.id)!=p || on==enabled(p.id)) return false;
        Set<String> desired=new LinkedHashSet<>(session.original);
        if (on) desired.add(p.id); else desired.remove(p.id);
        session.run(desired,Collections.<String>emptySet(),null,false,false);
        return true;
    }

    void delete(final InterestCatalog.Pack p) {
        if (session.saving) return;
        hideInput();
        final InterestStore.Library current=session.library;
        ui.dialog(I18n.t("删除词库？"),InterestList.name(p)+"\n"+I18n.t("同时停用并删除本机文件。我的词库和输入记录会保留。"),null,
                new PreludeUi.Btn(I18n.t("取消"),0,null),new PreludeUi.Btn(I18n.t("删除"),1,new Runnable() {
                    public void run() {
                        if (session.library!=current) return;
                        Set<String> desired=new LinkedHashSet<>(session.original);
                        desired.remove(p.id);
                        session.run(desired,Collections.<String>emptySet(),p.id,false,false);
                    }
                })).show();
    }

    private void help() {
        hideInput();
        ui.dialog(I18n.t("词库说明"),("zh".equals(session.code)
                ? I18n.t("兴趣词库用于全键和九键拼音。先浏览目录和示例，确认后只下载所选词库。下载后可离线搜索全部词条。")
                : I18n.t("只下载选中的词库，仅在对应语言的键盘中使用。地区筛选不会改变已选项。"))+"\n\n"+
                I18n.t("在「已下载」中可单独启用、停用、更新或删除。检查更新只获取目录，更新后保留启用状态。")+"\n\n"+
                ("zh".equals(session.code) ? I18n.t("可搜名称、词条、拼音、首字母或九键数字。")+"\n\n" : "")+
                I18n.t("点词库右侧的箭头可预览词条。组合会勾选其中的词库，同一个词库在所有组合中同步。")+"\n\n"+
                ("zh".equals(session.code) ? I18n.t("重复词条只计一次，优先使用我的词库中的读音。点「应用」保存，正在输入时会等本次输入结束再生效。") : I18n.t("点「应用」保存，正在输入时会等本次输入结束再生效。")),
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
