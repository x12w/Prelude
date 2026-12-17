package com.shurufa.ime;

import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Virtualized rows. A group's checkbox changes its member IDs, never a second copy of its words. */
final class InterestList extends BaseAdapter {
    private static final int CATEGORY=0,BUNDLE=1,PACK=2,WORD=3,INTRO=4,EMPTY=5;
    private final InterestActivity host;
    private final PreludeUi ui;
    private final InterestCatalog catalog;
    private final Set<String> chosen;
    private final Map<String,String> categories=new LinkedHashMap<>();
    private final InterestSearch search;
    private final List<Object> rows=new ArrayList<>();
    private final InterestCatalog.Group all;
    private InterestCatalog.Pack detail;
    InterestCatalog.Group visible;
    int termCount;
    private int mode;

    InterestList(InterestActivity activity,PreludeUi ui,InterestCatalog catalog,Set<String> draft) {
        this.host=activity; this.ui=ui; this.catalog=catalog; this.chosen=draft;
        // Keep a mix of topics above the fold. A new category in the source table appears automatically.
        String[] order={"玩家口语","动漫作品","生活兴趣","创作技术","同好文化","同好口语","组队竞技","策略卡牌",
                "派对社交","二游养成","女性向","武侠网游","网游冒险","沙盒经营","单机联机","音乐游戏"};
        for (String key:order) if (catalog.categories.containsKey(key)) categories.put(key,I18n.t(key));
        for (String key:catalog.categories.keySet()) if (!categories.containsKey(key)) categories.put(key,I18n.t(key));
        search=new InterestSearch(categories);
        all=new InterestCatalog.Group("*",I18n.t("全部词库"));
        for (InterestCatalog.Pack p:catalog.packs.values()) all.add(p);
    }

    boolean searching() { return search.active(); }
    boolean hasMatchedWord(InterestCatalog.Pack p) { return search.example(p)!=null; }

    void filter(int tab,boolean root,InterestCatalog.Group group,InterestCatalog.Pack preview,String query) {
        search.query(query);
        rows.clear();
        visible=new InterestCatalog.Group("results","");
        detail=preview;
        termCount=0;
        if (detail!=null) {
            mode=WORD;
            if (!searching()) rows.add(detail.intro);
            for (WordPack.Term t:detail.words) if (search.matches(t)) { rows.add(t); termCount++; }
        } else if (root && tab==InterestActivity.CATEGORIES && !searching()) {
            mode=CATEGORY;
            rows.add(all);
            for (String key:categories.keySet()) rows.add(catalog.categories.get(key));
        } else if (root && tab==InterestActivity.BUNDLES) {
            mode=BUNDLE;
            rows.addAll(search.groups(catalog.bundles.values()));
        } else {
            mode=PACK;
            if (tab==InterestActivity.CHOSEN && !searching()) {
                for (Map.Entry<WordPack.Term,InterestCatalog.Pack> entry:catalog.conflicts(chosen).entrySet()) {
                    WordPack.Term term=entry.getKey();
                    rows.add(I18n.format("「%s」读音有差异，兴趣词库优先用 %s（%s）。",
                            term.word,term.reading,entry.getValue().title));
                }
            }
            for (InterestCatalog.Pack p:search.packs(group==null ? catalog.packs.values() : group.members,
                    tab==InterestActivity.CHOSEN ? chosen : null)) {
                visible.add(p);
                rows.add(p);
            }
        }
        if (rows.isEmpty()) rows.add(null);
        notifyDataSetChanged();
    }

    @Override public int getCount() { return rows.size(); }
    @Override public Object getItem(int i) { return rows.get(i); }
    @Override public long getItemId(int i) { return i; }
    @Override public int getViewTypeCount() { return 6; }
    @Override public int getItemViewType(int i) {
        Object item=getItem(i);
        return item==null ? EMPTY : item instanceof String ? INTRO : mode;
    }

    private int px(int dp) { return ui.px(dp); }

    private static int icon(String key) {
        switch (key) {
            case "玩家口语": return R.drawable.ic_topic_game;
            case "动漫作品": return R.drawable.ic_topic_film;
            case "生活兴趣": return R.drawable.ic_topic_mug;
            case "创作技术": return R.drawable.ic_edit;
            case "同好文化": return R.drawable.ic_topic_ticket;
            case "同好口语": return R.drawable.ic_topic_chat;
            case "组队竞技": return R.drawable.ic_topic_team;
            case "策略卡牌": return R.drawable.ic_topic_cards;
            case "派对社交": return R.drawable.ic_topic_balloon;
            case "二游养成": return R.drawable.ic_spark;
            case "女性向": return R.drawable.ic_topic_heart;
            case "武侠网游": return R.drawable.ic_topic_mountains;
            case "网游冒险": return R.drawable.ic_topic_compass;
            case "沙盒经营": return R.drawable.ic_topic_cube;
            case "单机联机": return R.drawable.ic_topic_screen;
            case "音乐游戏": return R.drawable.ic_topic_music;
            default: return R.drawable.ic_interests;
        }
    }

    private String samples(InterestCatalog.Group group) {
        if (group==all) return I18n.format("%d 个分类",categories.size())+" · "+InterestActivity.wordsLabel(all.coverage.cardinality());
        StringBuilder out=new StringBuilder();
        int n=0;
        for (InterestCatalog.Pack p:group.members) {
            String name=p.topic;
            if (out.indexOf(name)>=0) continue;
            if (n++>0) out.append("、");
            out.append(name);
            if (n>=3) break;
        }
        return out.toString();
    }

    private String words(InterestCatalog.Pack p) {
        WordPack.Term match=search.example(p);
        if (match!=null) return match.word+"  ·  "+match.reading;
        StringBuilder examples=new StringBuilder();
        for (int i=0;i<Math.min(3,p.words.size());i++) {
            if (i!=0) examples.append("、");
            examples.append(p.words.get(i).word);
        }
        return examples.toString();
    }

    /** A separate, full-height preview target next to the checkable part of a row. */
    private final class Body extends LinearLayout {
        boolean checkable;
        Body() { super(host); }
        @Override public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            if (checkable) {
                info.setClassName("android.widget.CheckBox");
                info.setCheckable(true);
                info.setChecked(isSelected());
            }
        }
    }

    private final class Line extends LinearLayout implements View.OnClickListener {
        private InterestCatalog.Group group;
        private InterestCatalog.Pack pack;
        final Body body=new Body();
        final ImageView lead=ui.icon(R.drawable.ic_ok,ui.onAccent,18);
        final TextView name=ui.label("",16,ui.text,true);
        final TextView sub=ui.label("",13,ui.dim,false);
        final TextView meta=ui.label("",13,ui.dim,true);
        final ImageView next=ui.icon(R.drawable.ic_next,ui.dim,20);
        final LinearLayout panel;

        Line(int type) {
            super(host);
            setPadding(px(2),px(2),px(2),px(2));
            panel=new LinearLayout(host);
            panel.setGravity(Gravity.CENTER_VERTICAL);
            addView(panel,new LayoutParams(-1,-2));
            body.setGravity(Gravity.CENTER_VERTICAL);
            body.checkable=type==PACK || type==BUNDLE;
            body.setPadding(px(14),px(11),0,px(11));
            body.setMinimumHeight(px(72));
            body.setFocusable(true);
            body.setOnClickListener(this);
            panel.addView(body,new LayoutParams(0,-2,1));
            int side=type==CATEGORY ? 40 : 22;
            int inset=type==CATEGORY ? 9 : 3;
            lead.setPadding(px(inset),px(inset),px(inset),px(inset));
            body.addView(lead,px(side),px(side));
            LinearLayout copy=new LinearLayout(host);
            copy.setOrientation(VERTICAL);
            copy.setPadding(px(12),0,0,0);
            ui.fitLines(name,13,16,2);
            name.setBreakStrategy(android.text.Layout.BREAK_STRATEGY_BALANCED);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setPadding(0,px(4),0,0);
            copy.addView(name,new LayoutParams(-1,-2));
            copy.addView(sub,new LayoutParams(-1,-2));
            body.addView(copy,new LayoutParams(0,-2,1));
            meta.setGravity(Gravity.CENTER);
            meta.setPadding(px(7),px(4),px(7),px(4));
            if (type!=BUNDLE) body.addView(meta);
            if (type==CATEGORY) {
                next.setPadding(0,0,px(9),0);
                body.addView(next,px(30),px(24));
            } else {
                next.setFocusable(true);
                next.setOnClickListener(this);
                next.setPadding(px(13),px(12),px(13),px(12));
                next.setBackground(ui.ripple(null));
                panel.addView(next,new LayoutParams(px(48),-1));
                body.setBackground(ui.ripple(null));
            }
        }

        @Override public void onClick(View v) {
            if (pack!=null) {
                if (v==next) host.preview(pack);
                else host.toggle(pack);
            } else if (v==next || !body.checkable) host.openGroup(group);
            else host.toggle(group);
        }

        void category(InterestCatalog.Group group,int i) {
            int count=group.selected(chosen),n=group.members.size();
            int[] colors={0,2,3,1,7,5,0,1,6,2,3,5,1,7,6,0,2};
            int shade=group==all ? ui.accent : ui.swatch(colors[i%colors.length]);
            name.setText(group==all ? group.title : categories.get(group.id));
            sub.setText(samples(group));
            lead.setBackground(ui.round(PreludeUi.blend(ui.card,shade,ui.dark ? .16f : .11f),13));
            lead.setImageDrawable(ui.glyph(icon(group.id),shade,22));
            meta.setText(count==0 ? Integer.toString(n) : count+" / "+n);
            meta.setTextColor(count==0 ? ui.dim : ui.accent);
            meta.setBackground(count==0 ? null : ui.round(ui.tonal,10));
            body.setContentDescription(name.getText()+", "+I18n.format("已选 %d / %d",count,n)+", "+sub.getText());
            body.setTag("interests.category."+group.id);
            this.group=group;
            panel.setBackground(ui.ripple(ui.round(ui.card,16)));
        }

        void checked(int count,int n) {
            boolean full=count==n;
            body.setSelected(full);
            GradientDrawable box=ui.round(full ? ui.accent : 0,7);
            if (!full) box.setStroke(Math.max(1,ui.px(1.6f)),count>0 ? ui.accent : ui.dim);
            if (full) lead.setImageDrawable(ui.glyph(R.drawable.ic_ok,ui.onAccent,16));
            else if (count>0) {
                GradientDrawable mark=ui.round(ui.accent,1);
                mark.setSize(px(14),px(2));
                lead.setImageDrawable(mark);
            } else lead.setImageDrawable(null);
            lead.setBackground(box);
            panel.setBackground(ui.round(full ? PreludeUi.blend(ui.card,ui.tonal,.65f) : ui.card,16));
            name.setTextColor(full ? ui.onTonal : ui.text);
            sub.setTextColor(count>0 && !full ? ui.accent : ui.dim);
        }

        void bundle(InterestCatalog.Group group) {
            int count=group.selected(chosen),n=group.members.size();
            checked(count,n);
            name.setText(group.title);
            String number=InterestActivity.packsLabel(n)+" · "+InterestActivity.wordsLabel(group.coverage.cardinality());
            sub.setText(count==0 || count==n ? number : I18n.format("已选 %d / %d",count,n));
            body.setContentDescription(group.title+", "+I18n.format("已选 %d / %d",count,n));
            body.setTag("interests.bundle."+group.id);
            this.group=group;
            next.setContentDescription(I18n.format("查看%s",group.title));
            next.setTag("interests.members."+group.id);
        }

        void pack(InterestCatalog.Pack p) {
            checked(chosen.contains(p.id) ? 1 : 0,1);
            name.setText(p.title);
            meta.setText(Integer.toString(p.words.size()));
            sub.setText(words(p));
            body.setContentDescription(p.title+", "+InterestActivity.wordsLabel(p.words.size())+", "+sub.getText());
            body.setTag("interests.pack."+p.id);
            this.pack=p;
            next.setContentDescription(I18n.format("查看%s",p.title));
            next.setTag("interests.preview."+p.id);
        }
    }

    private final class Definition extends LinearLayout {
        final TextView name=ui.label("",16,ui.text,true);
        final TextView pinyin=ui.label("",14,ui.accent,false);
        final TextView note=ui.label("",14,ui.dim,false);

        Definition() {
            super(host);
            setOrientation(VERTICAL);
            setPadding(px(16),px(12),px(16),px(12));
            note.setPadding(0,px(6),0,0);
            note.setLineSpacing(0,1.14f);
            LinearLayout line=new LinearLayout(host);
            line.setGravity(Gravity.CENTER_VERTICAL);
            line.addView(name);
            pinyin.setPadding(px(12),0,0,0);
            pinyin.setGravity(Gravity.END);
            line.addView(pinyin,new LayoutParams(0,-2,1));
            addView(line,new LayoutParams(-1,-2));
            addView(note);
        }

        void bind(WordPack.Term t,int i) {
            name.setText(t.word);
            pinyin.setText(t.reading);
            String text=detail.definitions.get(t.word);
            note.setVisibility(text==null ? GONE : VISIBLE);
            note.setText(text);
            boolean first=i==0 || (i==1 && !searching());
            setBackground(ui.corners(ui.card,first ? 16 : 0,i==getCount()-1 ? 16 : 0));
        }
    }

    @Override public View getView(int i,View recycled,ViewGroup parent) {
        Object item=getItem(i);
        int type=getItemViewType(i);
        if (type==WORD) {
            Definition d=recycled==null ? new Definition() : (Definition)recycled;
            d.bind((WordPack.Term)item,i);
            return d;
        }
        if (type==INTRO) {
            TextView t=recycled==null ? ui.label("",15,ui.dim,false) : (TextView)recycled;
            t.setText((String)item);
            t.setPadding(px(7),px(4),px(7),px(16));
            t.setLineSpacing(0,1.2f);
            return t;
        }
        if (type==EMPTY) {
            LinearLayout message=new LinearLayout(host);
            message.setOrientation(LinearLayout.VERTICAL);
            message.setGravity(Gravity.CENTER);
            message.setPadding(px(24),px(32),px(24),px(16));
            message.addView(ui.icon(searching() ? R.drawable.ic_search : R.drawable.ic_interests,ui.accent,34));
            TextView text=ui.label(searching() ? I18n.t("没有匹配结果") : I18n.t("还未选择词库，可从分类或组合中添加。"),16,ui.dim,false);
            text.setPadding(0,px(14),0,px(14));
            text.setGravity(Gravity.CENTER);
            message.addView(text);
            if (searching()) message.addView(ui.pillButton(I18n.t("清除搜索"),2,new View.OnClickListener() {
                public void onClick(View v) { host.resetFilter(); }
            }));
            return message;
        }
        Line row=recycled==null ? new Line(type) : (Line)recycled;
        if (type==CATEGORY) row.category((InterestCatalog.Group)item,i);
        else if (type==BUNDLE) row.bundle((InterestCatalog.Group)item);
        else row.pack((InterestCatalog.Pack)item);
        return row;
    }
}
