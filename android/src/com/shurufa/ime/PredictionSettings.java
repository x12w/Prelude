package com.shurufa.ime;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/** Settings that never expose a history row. ReviewPage is behind the records lock. */
final class PredictionSettings {
    private static final String[] CYCLES = {"仅手动", "每天", "每 7 天", "每 30 天"};
    private static final int[] DAYS = {0, 1, 7, 30};
    private final SettingsActivity a;
    private PreludeUi ui;
    private boolean busy;
    private Uri picked;
    private int request;
    private PredictionUpdates.Pack shown;
    private String shownWords, shownModel;
    private final PredictionFilePanel local;
    private boolean refreshQueued;

    PredictionSettings(SettingsActivity activity, PreludeUi style) {
        a = activity;
        ui = style;
        local = new PredictionFilePanel(a, new PredictionFilePanel.Host() {
            public void choose(int request) { chooseFile(request); }
            public void apply(final LocalPrediction<?> slot, final LocalPrediction<?>.Preview replacement) {
                perform(new Work() { public String run() throws IOException {
                    if (replacement == null) {
                        slot.restore(a);
                        return I18n.t("已恢复内置版本");
                    }
                    replacement.install(a);
                    return I18n.t("已导入本机副本");
                } });
            }
        });
    }

    void setStyle(PreludeUi style) { ui = style; }

    void build(LinearLayout page,String language) {
        if (language==null) {
            if (InputChoices.uses(prefs(),"zh")) chineseLinks(page);
            page.addView(new LanguagePanel(a,ui,true,null));
            return;
        }
        if (!LanguageProfile.validCode(language) || !LanguageProfile.forCode(language).isEmpty())
            page.addView(InputSetup.manage(a,ui,language));
        if (!InputChoices.uses(prefs(),language)) {
            page.addView(new LanguagePanel(a,ui,true,language));
        } else if ("zh".equals(language)) {
            java.util.Set<String> layouts=InputChoices.saved(prefs(),"zh");
            boolean phonetic=InputChoices.phonetic(layouts);
            chineseLinks(page);
            if (phonetic) chineseCandidates(page);
            else {
                page.addView(a.header(I18n.t("中文候选")));
                LinearLayout options=a.card();
                glyphOptions(options,"zh");
                page.addView(options);
            }
            if (InputChoices.supportsKeys("zh",layouts)) keySettings(page,language);
            page.addView(new LanguagePanel(a,ui,true,language));
        } else if ("en".equals(language)) {
            if (InputChoices.option(prefs(),language,InputChoices.DICTIONARY)) english(page);
            keySettings(page,language);
            page.addView(new LanguagePanel(a,ui,true,language));
        } else {
            java.util.List<LanguageProfile> profiles=LanguageProfile.forCode(language);
            if (!profiles.isEmpty()) {
                if (InputChoices.option(prefs(),language,InputChoices.DICTIONARY)) pack(page,profiles.get(0));
                keySettings(page,language);
            }
            page.addView(new LanguagePanel(a,ui,true,language));
        }
    }

    private SharedPreferences prefs() { return a.getSharedPreferences("settings",android.content.Context.MODE_PRIVATE); }

    private void option(LinearLayout group,String code,int icon,String title,String detail,String name) {
        a.switchRow(group,icon,title,detail,PredictionPrefs.key(code,name),PredictionPrefs.enabled(prefs(),code,name));
    }

    private void keySettings(LinearLayout page,final String code) {
        page.addView(a.header(I18n.t("按键预测")));
        LinearLayout keys=a.card();
        String status=LanguageProfile.validCode(code) ? I18n.t("语言包")+" · v"+LanguagePacks.version(a,code)
                : I18n.status(KeyModels.status("en".equals(code)));
        if ("zh".equals(code) && !InputChoices.phonetic(InputChoices.saved(prefs(),code)))
            status=I18n.t("五笔")+" · "+I18n.t("基础词库");
        if (!InputChoices.uses(prefs(),code,InputChoices.KEYS)) status=I18n.t("已关闭");
        a.info(I18n.t("根据当前输入预测下一个按键，微调相邻键的触发范围。按键外观保持不变。"));
        option(keys,code,R.drawable.ic_keyboard,I18n.t("智能按键识别"),status,"touch_prior");
        if ("en".equals(code)) {
            a.info(I18n.t("开启智能按键后，参考已确认的英文按键组合，只在本机统计次数。"));
            option(keys,code,R.drawable.ic_tune,I18n.t("按键习惯"),null,PredictionPrefs.KEY_LEARNING);
            clearHabits(keys,code);
        }
        page.addView(keys);
    }

    private void clearHabits(LinearLayout box,final String code) {
        a.row(box,R.drawable.ic_delete,I18n.t("清除习惯统计"),null,new View.OnClickListener() {
            public void onClick(View v) {
                ui.dialog(I18n.t("清除习惯统计？"),I18n.name(code)+" · "+I18n.t("预测会回到默认排序，之后重新统计。"),null,
                        new PreludeUi.Btn(I18n.t("取消"),0,null),
                        new PreludeUi.Btn(I18n.t("清除"),1,new Runnable() { public void run() {
                            boolean ok=HabitStore.clearLanguage(a,"en".equals(code));
                            a.toast(ok ? I18n.t("已清除") : I18n.t("保存失败，请检查存储空间"));
                            a.refreshPrediction();
                        } })).show();
            }
        });
    }

    private void english(LinearLayout page) {
        page.addView(a.header(I18n.t("英文单词候选")));
        LinearLayout box=a.card();
        option(box,"en",R.drawable.ic_correct,I18n.t("拼写纠错"),null,"correction");
        if (PredictionPrefs.enabled(prefs(),"en","correction"))
            a.switchRow(box,R.drawable.ic_correct,I18n.t("纠错建议优先"),I18n.t("将可能的正确拼写排在前面。点选候选词才会替换原文。"),"en_autocorrect",true);
        a.switchRow(box,R.drawable.ic_spark,I18n.t("下一词联想"),null,"en_predict",true);
        if (InputChoices.option(prefs(),"en",InputChoices.CANDIDATES))
            a.switchRow(box,R.drawable.ic_text,I18n.t("聊天用语优先"),null,PredictionPrefs.key("en","prefer_chat"),true);
        glyphOptions(box,"en");
        page.addView(box);
    }

    private void glyphOptions(LinearLayout box,String code) {
        option(box,code,R.drawable.ic_layout_add,I18n.t("符号候选"),null,"symbol_cand");
        option(box,code,R.drawable.ic_spark,I18n.t("表情候选"),null,"emoji_cand");
    }

    private void pack(LinearLayout page,LanguageProfile profile) {
        final String code=profile.code;
        page.addView(a.header(I18n.t("候选词")));
        LinearLayout box=a.card();
        a.info(I18n.t("使用下载的键盘时，输入词首即可点选完整单词。"));
        option(box,code,R.drawable.ic_text,I18n.t("单词补全"),null,LanguageSession.COMPLETE);
        if (!profile.japanese() && !profile.korean())
            option(box,code,R.drawable.ic_correct,I18n.t("拼写纠错"),null,"correction");
        option(box,code,R.drawable.ic_keyboard,I18n.t("空白输入框预测"),null,"predict_empty");
        option(box,code,R.drawable.ic_spark,I18n.t("下一词联想"),null,"predict_next");
        glyphOptions(box,code);
        page.addView(box);
        page.addView(a.header(I18n.t("个人学习")));
        LinearLayout memory=a.card();
        a.info(I18n.t("只在本机统计你主动选择的词和表情，最多保留 96 项。隐私模式下暂停。"));
        option(memory,code,R.drawable.ic_tune,I18n.t("学习选词偏好"),null,LanguageSession.LEARN);
        a.row(memory,R.drawable.ic_delete,I18n.t("清除选词偏好"),null,new View.OnClickListener() {
            public void onClick(View v) {
                ui.dialog(I18n.t("清除选词偏好"),I18n.format("仅删除%s的选词和表情次数。",I18n.name(code)),null,
                        new PreludeUi.Btn(I18n.t("取消"),0,null),
                        new PreludeUi.Btn(I18n.t("清除"),1,new Runnable() { public void run() {
                            PredictionPrefs.clearPack(prefs(),code);
                            a.toast(I18n.t("已清除"));
                        } })).show();
            }
        });
        page.addView(memory);
    }

    private void chineseLinks(LinearLayout page) {
        LinearLayout group=a.card();
        a.sectionLink(group,SettingsSection.RESOURCES,I18n.t("我的词库")+" · "+I18n.t("长句模型"));
        a.sectionLink(group,SettingsSection.LEARNING,I18n.t("个人模型训练")+" · "+I18n.t("输入习惯"));
        if (group.getChildCount()>0) page.addView(group);
    }

    void learning(LinearLayout page) {

        LinearLayout learning = a.card();
        a.info(I18n.t("保留最近 2 万条中文输入，作为可审阅的训练数据。密码框和隐私模式不记录。关闭后停止新增，已有记录保留。")).switchRow(learning, R.drawable.ic_history, I18n.t("保存中文历史"), null, "record_chinese", true);
        a.info(I18n.t("改选候选后，相同输入方式下的排名会更快提高。简拼、混拼、全拼、九键和联想分别调整。输入框确认删词后，只撤回这次选词产生的学习。")).switchRow(learning, R.drawable.ic_tune, I18n.t("即时调频"), null, "instant_learning", true);
        a.info(I18n.t("开启保存中文历史和即时调频后，同一输入框内最近选过的词及搭配会优先推荐，越近影响越大。最多保留 48 个词，切换输入框或进入隐私模式即清空，不另存记录。"))
                .valueRow(learning, R.drawable.ic_delay, I18n.t("近期对话联想"), null,
                        new String[]{I18n.t("关闭"),I18n.t("1 分钟"),I18n.t("5 分钟"),I18n.t("15 分钟"),I18n.t("30 分钟"),I18n.t("1 小时")},
                        new int[]{0,1,5,15,30,60}, ConversationWindow.PREF, 0);
        page.addView(learning);

        page.addView(a.header(I18n.t("输入习惯")));
        LinearLayout habit = a.card();
        a.info(I18n.t("根据成功上屏的选词调整排序。常打 nh、nih、nhao 时，优先显示声母匹配的候选。全拼和九键保留原有排序。累计 30 次且全键样本充足后开始调整简拼。开启智能按键和即时调频时，也会保存相邻按键的次数。清除统计会一起清除这些次数。")).switchRow(habit, R.drawable.ic_spark, I18n.t("按输入习惯调整"), null, "habit_adapt", true);
        boolean adapt = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getBoolean("habit_adapt", true);
        a.info(I18n.t("根据最近的输入统计出来的习惯，以及正在做的调整。")).row(habit, R.drawable.ic_history, I18n.t("当前习惯"),
                adapt ? describe(HabitStore.current(a)) : I18n.t("已暂停统计和调整，保留此前的计数"), null);
        clearHabits(habit,"zh");
        page.addView(habit);
        training(page);
    }

    private void training(LinearLayout page) {
        page.addView(a.header(I18n.t("个人模型训练")));
        LinearLayout train = a.card();
        final UserModel user = LocalRecords.userStore(a);
        ReviewHistory.Snapshot snap = user.reviewed();
        int days = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getInt(PredictionUpdates.MODEL_DAYS, 7);
        String model;
        if (snap.selected.isEmpty()) model = I18n.t("尚未确认训练数据");
        else {
            model = I18n.t("使用 ") + snap.selected.size() + I18n.t(" 条已确认记录");
            if (snap.trainedAt > 0) {
                model += I18n.t("\n上次训练 ") + date(snap.trainedAt);
                model += days > 0 ? I18n.t("\n下次自动训练约 ") + date(snap.trainedAt + days * ReviewHistory.DAY) : I18n.t("\n自动训练已关闭");
            }
        }
        if (PredictionUpdates.status(a).getBoolean("history_error", false)) model += I18n.t("\n上次训练结果未能保存，请检查存储空间");
        a.info(I18n.t("用你确认过的输入记录重建个人预测：常用词、搭配和句首更靠前。只在本机计算，不上传。")).row(train, R.drawable.ic_spark, I18n.t("个人预测模型"), model, null);
        TextView link = a.info(I18n.t("逐条勾选哪些输入记录可以用于训练，默认都不勾选。打开前需要验证记录锁密码或指纹。")).row(train, R.drawable.ic_shield, I18n.t("审阅训练数据"), null, new View.OnClickListener() {
            public void onClick(View v) { a.openReview(); }
        });
        ((View)link.getParent()).setTag("learning.review");
        link.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 20), null);
        a.info(I18n.t("马上用当前已确认的记录重建个人预测，不用等自动周期。")).row(train, R.drawable.ic_tune, I18n.t("立即训练"), null, new View.OnClickListener() {
            public void onClick(View v) { perform(new Work() {
                public String run() throws IOException {
                    int n = user.reviewed().selected.size();
                    if (n == 0) return I18n.t("还没有确认的训练数据，请先审阅");
                    user.updateReviewed(LocalRecords.userFile(a), null, false, 0, System.currentTimeMillis());
                    PredictionUpdates.status(a).edit().remove("history_error").apply();
                    PredictionUpdates.schedule(a);
                    return I18n.t("训练完成，使用 ") + n + I18n.t(" 条记录");
                }
            }); }
        });
        a.info(I18n.t("按周期自动重建个人预测，近期的记录权重更高（约 30 天减半）。系统可能把后台任务延后。")).valueRow(train, R.drawable.ic_delay, I18n.t("自动训练"), null,
                CYCLES, DAYS, PredictionUpdates.MODEL_DAYS, 2);
        page.addView(train);
    }

    void resources(LinearLayout page) {
        if (InterestActivity.available(prefs(),"zh")) {
            LinearLayout box=a.card();
            a.interestLink(box,"zh");
            page.addView(box);
        }
        local.build(page, ui);
        dictionaries(page);
        buildUpdates(page,false);
        shownModel=null;
        if (InputChoices.uses(prefs(),"zh",InputChoices.CANDIDATES)) buildUpdates(page,true);
    }

    private void chineseCandidates(LinearLayout page) {
        page.addView(a.header(I18n.t("中文候选")));
        LinearLayout options = a.card();
        a.info(I18n.t("用手机上的候选模型结合拼音与上文，对当前输入和空码联想进行排序。关闭后只用词频和搭配统计，候选和联想仍然保留。")).switchRow(options, R.drawable.ic_spark, I18n.t("智能排序"), null, "neural", true);
        String nnStatus = ChineseResources.neuralStatus();
        if (nnStatus != null) a.info(I18n.t("智能排序模型是否加载成功；加载失败时只用统计排序。")).row(options, R.drawable.ic_about, I18n.t("排序模型状态"), I18n.diagnostic(nnStatus), null);
        SharedPreferences preferences = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE);
        boolean smart = preferences.getBoolean("neural", true);
        a.info(I18n.t("兼容常用拼写，纠正错按和漏按")).switchRow(options,R.drawable.ic_correct,I18n.t("自动纠错"),null,"correction",true);
        a.info(I18n.t("全键和九键按各自的读音与省略习惯排序。例如在“我想”后打 hj，会优先显示“回家”。九键输入 644266 时也能匹配“你好吗”。需开启智能排序。"))
                .switchRow(options, R.drawable.ic_tune, I18n.t("简拼与混拼增强"), smart ? null : I18n.t("已暂停，需开启智能排序"), "incomplete_rank", true);
        String paused = !smart ? I18n.t("已暂停，需开启智能排序") : !preferences.getBoolean("incomplete_rank", true) ?
                I18n.t("已暂停，需开启简拼与混拼增强") : null;
        a.info(I18n.t("用全键或九键打字时，优先推荐日常对话中常见的说法。写正式文本时可以关闭，保留纠错和尾音匹配。只用内置统计，不读取你的聊天记录。"))
                .switchRow(options, R.drawable.ic_text, I18n.t("聊天用语优先"), paused, "prefer_chat", true);
        a.info(I18n.t("尾音没打完时，niha 可以匹配“你好”。另有标“补”的后续词，如 xiaoh 补全为“小红书”，只能手动点选。")).switchRow(options, R.drawable.ic_keyboard, I18n.t("拼音补全"), null, "predict_complete", true);
        a.info(I18n.t("支持全拼、简拼和九键。输入 hstz 找到“画蛇添足”，输入“床前明月光”后可接“疑是地上霜”。半句补全和下句联想也受对应开关控制。"))
                .switchRow(options, R.drawable.ic_text, I18n.t("成语与古诗文"), null, "predict_classics", true);
        if (InputChoices.enabled(preferences,"qwerty")) a.info(I18n.t("全键中文下，输入 u 后按部件拼音或 h、s、p、n、z 查字，例如 umumu 得到林。输入 v 可计算、转大写金额，或输入 2026-12-15、12:30 转换日期和时间。输入 rq、sj、xq 也能查看当前日期、时间和星期。"))
                .switchRow(options, R.drawable.ic_keyboard, I18n.t("拆字、日期与计算"), I18n.t("u 拆字  ·  v 数字工具"), "typing_tools", true);
        a.info(I18n.t("输入加号、等于等读音时，候选栏显示 +、= 等符号")).switchRow(options,R.drawable.ic_layout_add,I18n.t("符号候选"),null,"symbol_cand",true);
        a.info(I18n.t("按输入内容推荐表情")).switchRow(options,R.drawable.ic_spark,I18n.t("表情候选"),null,"emoji_cand",true);
        page.addView(options);
        page.addView(a.header(I18n.t("下一词联想")));
        options=a.card();
        a.info(I18n.t("只控制空白时的联想。关闭后，输入拼音、选词或句末的联想仍按各自设置生效。")).switchRow(options, R.drawable.ic_keyboard, I18n.t("空白输入框预测"), null, "predict_empty", true);
        a.info(I18n.t("在句号、问号或换行之后提供开头常用语。")).switchRow(options, R.drawable.ic_text, I18n.t("句首建议"), null, "predict_start", true);
        a.info(I18n.t("上屏、移动光标或删字之后，根据光标前的文字联想下一个词。")).switchRow(options, R.drawable.ic_spark, I18n.t("下一个词"), null, "predict_next", true);
        page.addView(options);
    }

    private void chooseFile(int request) {
        if (busy) { a.toast(I18n.t("正在处理上一次操作")); return; }
        Intent open=new Intent(Intent.ACTION_OPEN_DOCUMENT);
        open.addCategory(Intent.CATEGORY_OPENABLE);
        open.setType("*/*");
        open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        if (request==SettingsRequest.WORDS) open.addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try { a.startActivityForResult(open,request); }
        catch (android.content.ActivityNotFoundException e) { a.toast(I18n.t("手机未提供文件选择器")); }
    }

    private void dictionaries(LinearLayout page) {
        page.addView(a.header(I18n.t("我的词库")));
        LinearLayout packs = a.card();
        final PredictionUpdates.Pack pack = PredictionUpdates.current();
        shown = pack;
        SharedPreferences state = PredictionUpdates.status(a);
        boolean loaded = pack.words.version > 0;
        String label = loaded ? I18n.t("扩展版 ") + pack.words.version + " · " + pack.words.terms.size() + I18n.t(" 词") : I18n.t("内置词库");
        String detail = loaded ? (pack.followed() ? I18n.t("跟踪所选文件") : I18n.t("已导入本机副本")) :
                I18n.t("可导入 Prelude 词库文件，保留内置词条");
        long checked = state.getLong("checked", 0L);
        if (pack.directory) detail = I18n.t("跟踪所选文件夹中的 Prelude.tsv");
        if (loaded && checked > 0) detail += I18n.t("\n最近检查 ") + date(checked);
        if (pack.followed() && state.contains("issue")) detail += "\n" + I18n.updateMessage(state.getString("issue", ""));
        if (PredictionUpdates.damaged()) detail = I18n.t("扩展词库读取失败，请移除后重新导入");
        a.info(I18n.t("导入自己的 Prelude 词库文件（PreludeWords1 格式，最多 5000 词），补充专业术语和读音。和官方新词分开管理，同一个词以我的词库为准。")).row(packs, R.drawable.ic_book, label, detail, null);
        TextView pick = a.info(I18n.t("选一个词库文件。可以只导入一次，也可以授权定期读取同一个文件，文件更新后自动换成新版本。")).row(packs, R.drawable.ic_edit, loaded ? I18n.t("更换词库文件") : I18n.t("选择词库文件"),
                null, new View.OnClickListener() {
            public void onClick(View v) {
                chooseFile(SettingsRequest.WORDS);
            }
        });
        pick.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 20), null);
        TextView folder = a.info(I18n.t("适合用同步工具（网盘等）替换文件的情况。只读取所选文件夹顶层名为 Prelude.tsv 的文件，不打开其他文件。")).row(packs, R.drawable.ic_book, I18n.t("选择更新文件夹"),
                null, new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) return;
                ui.dialog(I18n.t("选择专用文件夹？"),
                        I18n.t("系统授权范围包括整个文件夹。请单独建一个文件夹，放入 Prelude.tsv。输入法只保留读取授权，按名称查找这个文件，不打开其他文件。"),
                        null, new PreludeUi.Btn(I18n.t("取消"), 0, null),
                        new PreludeUi.Btn(I18n.t("选择文件夹"), 1, new Runnable() {
                            public void run() {
                                Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                                open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                                try { a.startActivityForResult(open, SettingsRequest.DIRECTORY); }
                                catch (android.content.ActivityNotFoundException e) { a.toast(I18n.t("系统未提供文件夹选择器")); }
                            }
                        })).show();
            }
        });
        folder.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 20), null);
        if (pack.followed()) {
            a.info(I18n.t("按这个间隔重新读取跟踪的文件，版本号更高且校验通过时自动替换。")).valueRow(packs, R.drawable.ic_delay, I18n.t("检查间隔"), null,
                    CYCLES, DAYS, PredictionUpdates.WORD_DAYS, 2);
            a.info(I18n.t("马上重新读取跟踪的文件。")).row(packs, R.drawable.ic_spark, I18n.t("立即检查更新"), null, new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() { return PredictionUpdates.check(a, true, new PredictionUpdates.Stop()); }
                }); }
            });
            a.info(I18n.t("保留当前词条，不再读取这个文件，并释放文件读取授权。")).row(packs, R.drawable.ic_shield, I18n.t("停止跟踪"), null, new View.OnClickListener() {
                public void onClick(View v) { remove(true); }
            });
        }
        if (loaded || PredictionUpdates.damaged()) {
            a.info(I18n.t("删除本机的词库副本，回到内置词库。原文件、官方新词和个人预测不受影响。")).row(packs, R.drawable.ic_delete, I18n.t("移除我的词库"), null, new View.OnClickListener() {
                public void onClick(View v) { remove(false); }
            });
        }
        page.addView(packs);
        refreshAfterMaintenance();
        if (!state.getBoolean("job_unavailable", false)) return;
        String note = I18n.t("系统暂未允许后台任务，将在键盘服务或设置启动时检查。");
        TextView footer = ui.label(note, 13, ui.dim, false);
        footer.setPadding(ui.px(12), ui.px(12), ui.px(12), 0);
        page.addView(footer);
    }

    private void buildUpdates(LinearLayout page, final boolean model) {
        final String label = model ? I18n.t("通用重排模型") : I18n.t("官方新词");
        final boolean on = model ? ModelUpdates.enabled(a) : OfficialWords.enabled(a);
        final boolean pending = model ? ModelUpdates.hasPending(a) : OfficialWords.hasPending(a);
        final boolean installed = model ? ModelUpdates.canRollback(a) : OfficialWords.canRollback(a);
        page.addView(a.header(model ? I18n.t("模型更新") : I18n.t("词库更新")));
        LinearLayout box = a.card();
        String about = model
                ? I18n.t("通用重排模型用来调整候选顺序，与本机的个人训练分开管理。模型和字表会先校验再试算。若需要更高版本的官方新词，会等待词包就绪。关闭更新不会关闭智能排序。")
                : I18n.t("随应用提供的词包离线可用。开启后只下载更新版本，包含新词和常用拼写。同名词优先使用我的词库，拼写适配受“自动纠错”控制。");
        String summary = model ? ModelUpdates.status(a) : OfficialWords.status(a);
        if (model) shownModel = summary; else shownWords = summary;
        boolean offline = Endpoints.HOST.isEmpty();
        if (offline) about = I18n.t("本地预览版不联网检查更新。") + (model ? I18n.t("内置模型可用于智能排序。") :
                I18n.t("已内置官方词表和拼音适配规则，仍可导入个人词库。"));
        SharedPreferences metadata=model ? ModelUpdates.state(a) : OfficialWords.state(a);
        String translated=I18n.updateSummary(summary,metadata.getString("notes",""),metadata.getString("issue",""));
        TextView head = a.info(about).updateRow(box, model ? R.drawable.ic_spark : R.drawable.ic_book,
                label, translated, offline ? null : new View.OnClickListener() {
            public void onClick(View v) {
                if (on) offDialog(model);
                else enableDialog(model);
            }
        });
        head.setText(offline ? I18n.t("离线") : on ? I18n.t("已开启") : I18n.t("开启"));
        head.setTextColor(offline ? ui.dim : ui.onTonal);
        head.setBackground(ui.round(offline ? ui.field : ui.tonal, 18));
        head.setPadding(ui.px(9), ui.px(6), ui.px(9), ui.px(6));
        if (on) {
            a.info(I18n.t("手动检查会立即联网。如果需要使用计费网络，将再次征求确认。")).row(box, R.drawable.ic_spark,
                    model ? I18n.t("立即检查模型更新") : I18n.t("立即检查新词"), null, new View.OnClickListener() {
                public void onClick(View v) { checkNow(model); }
            });
        }
        if (pending) {
            SharedPreferences state = model ? ModelUpdates.state(a) : OfficialWords.state(a);
            String notes = state.getString("pending_notes", "");
            a.info(I18n.t("只应用已下载并通过验证的版本。正在输入时，等这一段上屏或清空后再切换。")).row(box,
                    R.drawable.ic_active, model ? I18n.t("应用新模型") : I18n.t("应用新词包"), notes.isEmpty() ? null : notes,
                    new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() throws IOException {
                        return model ? ModelUpdates.applyPendingNow(a) : OfficialWords.applyPending(a);
                    }
                }); }
            });
        }
        if (on) {
            a.info(I18n.t("关闭后仅下载并校验，由你确认何时应用。")).switchRow(box, R.drawable.ic_tune, I18n.t("自动应用"), null,
                    model ? ModelUpdates.AUTO : OfficialWords.AUTO, true);
            a.info(I18n.t("系统可能延后后台检查。打开键盘或设置时也会补查，选择“仅手动”可停止自动检查。"))
                    .valueRow(box, R.drawable.ic_delay, I18n.t("检查间隔"), null, CYCLES, DAYS,
                            model ? ModelUpdates.DAYS : OfficialWords.DAYS, 2);
            a.info(I18n.t("关闭时只在 Wi‑Fi 等不计费网络自动检查。") + (model ? I18n.t("模型约 12 MB。") : I18n.t("每包最多 512 KB。")))
                    .switchRow(box, R.drawable.ic_shield, I18n.t("允许计费网络"), null,
                            model ? ModelUpdates.METERED : OfficialWords.METERED, false);
            a.info(I18n.t("接收测试频道的") + (model ? I18n.t("模型") : I18n.t("词包")) + I18n.t("，可能不稳定。此选项仅影响本组更新。"))
                    .switchRow(box, R.drawable.ic_about, I18n.t("测试频道"), null,
                            model ? ModelUpdates.CHANNEL : OfficialWords.CHANNEL, false);
        }
        if (installed) {
            a.info(I18n.t("恢复兼容的上一版。没有可用副本时恢复内置版本。回退后暂停自动应用这一版。"))
                    .row(box, R.drawable.ic_history, model ? I18n.t("回退模型") : I18n.t("回退词包"), null, new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() throws IOException { return model ? ModelUpdates.rollback(a) : OfficialWords.rollback(a); }
                }); }
            });
        }
        if (!on && (installed || pending)) {
            a.row(box, R.drawable.ic_delete, model ? I18n.t("移除已下载模型") : I18n.t("移除已下载词包"), null,
                    new View.OnClickListener() { public void onClick(View v) { offDialog(model); } });
        }
        page.addView(box);
    }

    private void enableDialog(final boolean model) {
        if (Endpoints.HOST.isEmpty()) { a.toast(I18n.t("离线预览版未配置更新服务")); return; }
        String what = model ? I18n.t("通用重排模型和字表（约 12 MB）") : I18n.t("官方词包（每包最多 512 KB）和拼音适配规则");
        ui.dialog(model ? I18n.t("开启模型更新？") : I18n.t("开启官方新词？"),
                I18n.format("从 %1$s 下载签名的%2$s。默认每 7 天在不计费网络下检查，校验通过后自动应用。",Endpoints.HOST,what)
                        + I18n.t("请求不含输入记录、个人词库或设备标识。服务器会看到网络地址。")
                        + (model ? I18n.t("开启后不会自动订阅官方新词。") : I18n.t("模型更新需要另行开启。")),
                null, new PreludeUi.Btn(I18n.t("取消"), 0, null), new PreludeUi.Btn(I18n.t("开启"), 1, new Runnable() {
                    public void run() {
                        if (busy) { a.toast(I18n.t("正在处理上一次操作")); return; }
                        final android.content.Context app = a.getApplicationContext();
                        if (model) ModelUpdates.enable(app); else OfficialWords.enable(app);
                        a.refreshPrediction();
                        PredictionUpdates.IO.execute(new Runnable() {
                            public void run() {
                                PredictionUpdates.schedule(app);
                                if (model) ModelUpdates.check(app, false); else OfficialWords.check(app, false);
                                a.runOnUiThread(new Runnable() { public void run() { a.refreshPrediction(); } });
                            }
                        });
                    }
                })).show();
    }

    private void checkNow(final boolean model) {
        final Runnable check = new Runnable() { public void run() {
            if (busy) { a.toast(I18n.t("正在处理上一次操作")); return; }
            a.toast(model ? I18n.t("正在检查模型更新…") : I18n.t("正在检查官方新词…"));
            perform(new Work() { public String run() {
                return model ? ModelUpdates.check(a, true) : OfficialWords.check(a, true);
            } });
        } };
        SharedPreferences settings = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE);
        if (!settings.getBoolean(model ? ModelUpdates.METERED : OfficialWords.METERED, false) && UpdateChecks.metered(a)) {
            ui.dialog(I18n.t("使用计费网络检查？"), (model ? I18n.t("模型约 12 MB。") : I18n.t("每个词包最多 512 KB。"))
                            + I18n.t("仅允许本次检查和下载，不会修改自动更新设置。"), null,
                    new PreludeUi.Btn(I18n.t("取消"), 0, null), new PreludeUi.Btn(I18n.t("继续"), 1, check)).show();
        } else check.run();
    }

    private void offDialog(final boolean model) {
        final boolean on = model ? ModelUpdates.enabled(a) : OfficialWords.enabled(a);
        String detail = model ? I18n.t("移除后使用内置模型，个人训练记录不受影响。") : I18n.t("移除下载的副本后使用内置词包和拼音规则，依赖更高词包版本的模型会回退到兼容版本。");
        PreludeUi.Btn remove = new PreludeUi.Btn(I18n.t("移除"), 0, new Runnable() {
            public void run() { disable(model, false); }
        });
        PreludeUi.Btn cancel = new PreludeUi.Btn(I18n.t("取消"), 0, null);
        if (on) ui.dialog(model ? I18n.t("关闭模型更新？") : I18n.t("关闭官方新词？"), I18n.t("停止联网检查。保留的副本可以离线使用。") + detail,
                null, cancel, remove, new PreludeUi.Btn(I18n.t("保留"), 1, new Runnable() {
                    public void run() { disable(model, true); }
                })).show();
        else ui.dialog((model ? I18n.t("移除已下载模型") : I18n.t("移除已下载词包")) + I18n.t("？"), detail, null, cancel, remove).show();
    }

    private void disable(final boolean model, final boolean keep) {
        if (busy) { a.toast(I18n.t("正在处理上一次操作")); return; }
        a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(model ? ModelUpdates.ON : OfficialWords.ON, false).apply();
        perform(new Work() {
            public String run() {
                if (model) ModelUpdates.disable(a, keep); else OfficialWords.disable(a, keep);
                PredictionUpdates.schedule(a);
                return (keep ? I18n.t("已停止更新，保留已下载的") : I18n.t("已移除下载的")) + (model ? I18n.t("模型") : I18n.t("词包"));
            }
        });
    }

    private static String describe(InputHabits h) {
        if (h.events == 0) return I18n.t("还没有统计数据，打字一段时间后显示");
        StringBuilder b = new StringBuilder();
        double q = h.pure + h.mixed + h.full;
        if (q >= 1) {
            b.append(I18n.format("全拼 %d%% · 混拼 %d%% · 纯声母 %d%%",
                    Math.round(100 * h.full / q), Math.round(100 * h.mixed / q), Math.round(100 * h.pure / q)));
        }
        if (h.t9 >= 1 && h.total > 0) b.append(b.length() > 0 ? "\n" : "").append(I18n.format("九键 %d%%", Math.round(100 * h.t9 / h.total)));
        if (h.total > 0) b.append(b.length() > 0 ? "\n" : "").append(I18n.format("首选命中 %d%% · 平均每次 %.1f 个音节",
                Math.round(100 * h.firstPick / h.total), h.avgSyllables()));
        if (!h.confident()) {
            if (b.length() > 0) b.append("\n");
            b.append(I18n.t("正在积累拼音样本，暂用默认拼音排序"));
        } else {
            if (h.initialPreference() > 0) b.append(I18n.t("\n常用简拼，优先显示声母匹配的候选"));
            else if (q < InputHabits.MIN_EVENTS * 0.8) b.append(I18n.t("\n全键拼音样本还不够，保持默认排序"));
            else b.append(I18n.t("\n保持默认拼音排序"));
            if (h.ninePreference()>0) b.append(I18n.t("\n九键常用简拼，提高省略韵母的候选权重"));
            if (h.fuzzyDelta() < -0.1) b.append(I18n.t(" · 纠错更积极"));
            int en = h.englishShift();
            if (en < 0) b.append(I18n.t(" · 英文候选前移"));
            else if (en > 0) b.append(I18n.t(" · 英文候选后移"));
            if (h.emojiShown >= 20) {
                double p = h.emojiPenalty(1.6);
                if (p < 1.4) b.append(I18n.t(" · 表情更靠前"));
                else if (p > 1.8) b.append(I18n.t(" · 表情更靠后"));
            }
        }
        return b.toString();
    }

    static String date(long time) {
        Calendar when = Calendar.getInstance();
        int thisYear = when.get(Calendar.YEAR);
        when.setTimeInMillis(time);
        String pattern = when.get(Calendar.YEAR) == thisYear ? "MM-dd HH:mm" : "yyyy-MM-dd HH:mm";
        return new SimpleDateFormat(pattern, Locale.ROOT).format(new Date(time));
    }

    private void remove(final boolean keep) {
        String label = keep ? I18n.t("停止跟踪") : I18n.t("移除扩展词库");
        a.getWindow().getDecorView().requestFocus();
        ui.dialog(label + I18n.t("？"), keep
                ? I18n.t("保留当前词条，以后不会再读取这个文件。")
                : I18n.t("停止更新并删除本机副本。原文件和选词记录会保留，学过的词仍可能出现在候选中。"), null,
                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                new PreludeUi.Btn(I18n.t("确定"), 1, new Runnable() {
                    public void run() { perform(new Work() {
                        public String run() throws IOException {
                            PredictionUpdates.remove(a, keep);
                            return keep ? I18n.t("已停止跟踪") : I18n.t("已移除扩展词库");
                        }
                    }); }
                })).show();
    }

    private interface Work { String run() throws IOException; }

    private void perform(final Work action) {
        if (busy || !a.showingPrediction()) return;
        busy = true;
        PredictionUpdates.IO.execute(new Runnable() {
            public void run() {
                String outcome;
                try { outcome = action.run(); }
                catch (IOException e) { outcome = I18n.t(e.getMessage()); }
                catch (RuntimeException failed) { outcome = I18n.t("操作失败，请检查文件和存储空间"); }
                final String msg = I18n.updateMessage(outcome);
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        busy = false;
                        if (!a.showingPrediction()) return;
                        if (msg != null) a.toast(msg);
                        a.refreshPrediction();
                    }
                });
            }
        });
    }

    void picked(Uri uri,int request) { picked=uri; this.request=request; }

    // 进入页面时，启动检查可能还在下载。等串行队列前面的工作结束后再比对，避免状态一直停在旧版本。
    private void refreshAfterMaintenance() {
        if (refreshQueued || !a.showingResources()) return;
        refreshQueued = true;
        PredictionUpdates.IO.execute(new Runnable() {
            public void run() {
                for (LocalPrediction<?> slot : PredictionFiles.ALL) slot.inspect(a);
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        refreshQueued = false;
                        if (!a.showingResources() || busy) return;
                        if (shown != PredictionUpdates.current() || !OfficialWords.status(a).equals(shownWords)
                                || shownModel!=null && !ModelUpdates.status(a).equals(shownModel)
                                || local.changed()) a.refreshPrediction();
                    }
                });
            }
        });
    }

    void resume() {
        final Uri uri = picked;
        final int choice=request;
        picked=null; request=0;
        if (uri == null) {
            refreshAfterMaintenance();
            return;
        }
        perform(new Work() {
            public String run() throws IOException {
                final LocalPrediction<?> slot = PredictionFilePanel.file(choice);
                if (slot != null) {
                    final LocalPrediction<?>.Preview model = slot.parse(DocumentIO.read(a, uri, slot.limit));
                    a.runOnUiThread(new Runnable() {
                        public void run() { if (a.showingResources()) local.confirm(ui, slot, model); }
                    });
                    return null;
                }
                final PredictionUpdates.Pack preview=PredictionUpdates.read(a,uri,choice==SettingsRequest.DIRECTORY);
                preview.words.replaces(PredictionUpdates.current().words);
                a.runOnUiThread(new Runnable() {
                    public void run() { if (a.showingResources()) confirm(preview); }
                });
                return null;
            }
        });
    }

    private void confirm(final PredictionUpdates.Pack pack) {
        StringBuilder sample = new StringBuilder();
        for (int i = 0; i < Math.min(6, pack.words.terms.size()); i++) {
            if (i != 0) sample.append("zh".equals(I18n.current()) || "ja".equals(I18n.current()) ? "、" : ", ");
            sample.append(pack.words.terms.get(i).word);
        }
        String summary = pack.words.terms.size() + I18n.t(" 个词条，包含") + sample
                + "\n\nSHA-256  " + pack.words.digest.substring(0, 16) + "…"
                + I18n.t("\n请仅导入可信文件。跟踪后会按检查间隔读取该文件并自动应用新版本。")
                + (pack.directory ? I18n.t("将持续读取所选文件夹顶层的 Prelude.tsv。") : I18n.t("删除或移动原文件后可能需要重新授权。"))
                + I18n.t("导入将替换现有扩展词库及其更新来源。");
        ui.dialog(I18n.t("导入版本 ") + pack.words.version + I18n.t("？"), summary, null,
                new PreludeUi.Btn(I18n.t("取消"), 0, null),
                new PreludeUi.Btn(I18n.t("仅导入"), 0, new Runnable() { public void run() { apply(pack, false); } }),
                new PreludeUi.Btn(I18n.t("导入并跟踪"), 1, new Runnable() { public void run() { apply(pack, true); } })).show();
    }

    private void apply(final PredictionUpdates.Pack pack, final boolean follow) {
        perform(new Work() {
            public String run() throws IOException {
                PredictionUpdates.install(a, pack, follow);
                return follow ? I18n.t("已导入并跟踪文件") : I18n.t("已导入词库");
            }
        });
    }
}
