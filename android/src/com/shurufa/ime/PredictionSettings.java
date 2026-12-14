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
    static final int PICK = 144, PICK_DIRECTORY = 145;
    private static final String[] CYCLES = {"仅手动", "每天", "每 7 天", "每 30 天"};
    private static final int[] DAYS = {0, 1, 7, 30};
    private final SettingsActivity a;
    private PreludeUi ui;
    private boolean busy;
    private Uri picked;
    private boolean directory;
    private PredictionUpdates.Pack shown;
    private String shownWords, shownModel;
    private boolean refreshQueued;

    PredictionSettings(SettingsActivity activity, PreludeUi style) {
        a = activity;
        ui = style;
    }

    void setStyle(PreludeUi style) { ui = style; }

    void build(LinearLayout page) {
        buildUpdates(page, false);
        buildUpdates(page, true);

        page.addView(a.header("个人模型训练"));
        LinearLayout train = a.card();
        final UserModel user = ShurufaIME.userStore(a);
        ReviewHistory.Snapshot snap = user.reviewed();
        int days = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getInt(PredictionUpdates.MODEL_DAYS, 7);
        String model;
        if (snap.selected.isEmpty()) model = "尚未确认训练数据";
        else {
            model = "使用 " + snap.selected.size() + " 条已确认记录";
            if (snap.trainedAt > 0) {
                model += "\n上次训练 " + date(snap.trainedAt);
                model += days > 0 ? "\n下次自动训练约 " + date(snap.trainedAt + days * ReviewHistory.DAY) : "\n自动训练已关闭";
            }
        }
        if (PredictionUpdates.status(a).getBoolean("history_error", false)) model += "\n上次训练结果未能保存，请检查存储空间";
        a.info("用你确认过的输入记录重建个人预测：常用词、搭配和句首更靠前。只在本机计算，不上传。").row(train, R.drawable.ic_spark, "个人预测模型", model, null);
        TextView link = a.info("逐条勾选哪些输入记录可以用于训练，默认都不勾选。打开前需要验证记录锁密码或指纹。").row(train, R.drawable.ic_shield, "审阅训练数据", null, new View.OnClickListener() {
            public void onClick(View v) { a.openReview(); }
        });
        link.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 20), null);
        a.info("马上用当前已确认的记录重建个人预测，不用等自动周期。").row(train, R.drawable.ic_tune, "立即训练", null, new View.OnClickListener() {
            public void onClick(View v) { perform(new Work() {
                public String run() throws IOException {
                    int n = user.reviewed().selected.size();
                    if (n == 0) return "还没有确认的训练数据，请先审阅";
                    user.updateReviewed(ShurufaIME.userFile(a), null, false, 0, System.currentTimeMillis());
                    PredictionUpdates.status(a).edit().remove("history_error").apply();
                    PredictionUpdates.schedule(a);
                    return "训练完成，使用 " + n + " 条记录";
                }
            }); }
        });
        a.info("按周期自动重建个人预测，近期的记录权重更高（约 30 天减半）。系统可能把后台任务延后。").valueRow(train, R.drawable.ic_delay, "自动训练", null,
                CYCLES, DAYS, PredictionUpdates.MODEL_DAYS, 2);
        page.addView(train);

        page.addView(a.header("个人学习"));
        LinearLayout learning = a.card();
        a.info("保留最近 2 万条中文输入，作为可审阅的训练数据。密码框和隐私模式不记录。关闭后停止新增，已有记录保留。").switchRow(learning, R.drawable.ic_history, "保存中文历史", null, "record_chinese", true);
        a.info("主动改选其他候选时，近期在同类输入中的排序会更快提高。简拼、混拼、全拼、九键和联想分别调整。上屏 5 秒内马上删掉可撤回这次学习。").switchRow(learning, R.drawable.ic_tune, "即时调频", null, "instant_learning", true);
        a.info("开启保存中文历史和即时调频后，同一输入框内最近选过的词及搭配会优先推荐，越近影响越大。最多保留 48 个词，切换输入框或进入隐私模式即清空，不另存记录。")
                .valueRow(learning, R.drawable.ic_delay, "近期对话联想", null,
                        new String[]{"关闭","1 分钟","5 分钟","15 分钟","30 分钟","1 小时"},
                        new int[]{0,1,5,15,30,60}, ConversationWindow.PREF, 0);
        page.addView(learning);

        page.addView(a.header("输入习惯"));
        LinearLayout habit = a.card();
        a.info("根据成功上屏的选词调整排序。常打 nh、nih、nhao 时，优先显示声母匹配的候选。全拼和九键保留原有排序。累计 30 次且全键样本充足后开始调整简拼。开启智能按键和即时调频时，也会保存相邻按键的次数。清除统计会一起清除这些次数。").switchRow(habit, R.drawable.ic_spark, "按输入习惯调整", null, "habit_adapt", true);
        boolean adapt = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE).getBoolean("habit_adapt", true);
        a.info("根据最近的输入统计出来的习惯，以及正在做的调整。").row(habit, R.drawable.ic_history, "当前习惯",
                adapt ? InputHabits.load(ShurufaIME.habitsFile(a)).describe() : "已暂停统计和调整，保留此前的计数", null);
        a.info("清掉习惯统计，排序回到默认，之后重新统计。").row(habit, R.drawable.ic_delete, "清除习惯统计", null, new View.OnClickListener() {
            public void onClick(View v) {
                ui.dialog("清除习惯统计？", "预测会回到默认排序，之后重新统计。", null, new PreludeUi.Btn("取消", 0, null),
                        new PreludeUi.Btn("清除", 1, new Runnable() { public void run() {
                            SharedPreferences s = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE);
                            s.edit().putLong("habit_clear_epoch", System.currentTimeMillis()).apply();
                            ShurufaIME.habitsFile(a).delete();
                            a.toast("已清除");
                            a.refreshPrediction();
                        } })).show();
            }
        });
        page.addView(habit);

        page.addView(a.header("中文候选"));
        LinearLayout options = a.card();
        a.info("用手机上的候选模型结合拼音与上文，对当前输入和空码联想进行排序。关闭后只用词频和搭配统计，候选和联想仍然保留。").switchRow(options, R.drawable.ic_spark, "智能排序", null, "neural", true);
        String nnStatus = ShurufaIME.neuralStatus();
        if (nnStatus != null) a.info("智能排序模型是否加载成功；加载失败时只用统计排序。").row(options, R.drawable.ic_about, "排序模型状态", nnStatus, null);
        SharedPreferences preferences = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE);
        boolean smart = preferences.getBoolean("neural", true);
        a.info("按键预测独立于候选排序。可在输入方式的“智能按键识别”里单独关闭。")
                .row(options,R.drawable.ic_keyboard,"按键预测",preferences.getBoolean("touch_prior",true)
                        ? ShurufaIME.keyModelStatus() : "已关闭",null);
        a.info("全键和九键按各自的读音与省略习惯排序。例如在“我想”后打 hj，会优先显示“回家”。九键输入 644266 时也能匹配“你好吗”。需开启智能排序。")
                .switchRow(options, R.drawable.ic_tune, "简拼与混拼增强", smart ? null : "已暂停，需开启智能排序", "incomplete_rank", true);
        String paused = !smart ? "已暂停，需开启智能排序" : !preferences.getBoolean("incomplete_rank", true) ?
                "已暂停，需开启简拼与混拼增强" : null;
        a.info("用全键或九键打字时，优先推荐日常对话中常见的说法。写正式文本时可以关闭，保留纠错和尾音匹配。只用内置统计，不读取你的聊天记录。")
                .switchRow(options, R.drawable.ic_text, "聊天用语优先", paused, "prefer_chat", true);
        a.info("尾音没打完时，niha 可以匹配“你好”。另有标“补”的后续词，如 xiaoh 补全为“小红书”，只能手动点选。").switchRow(options, R.drawable.ic_keyboard, "拼音补全", null, "predict_complete", true);
        a.info("支持全拼、简拼和九键。输入 hstz 找到“画蛇添足”，输入“床前明月光”后可接“疑是地上霜”。半句补全和下句联想也受对应开关控制。")
                .switchRow(options, R.drawable.ic_text, "成语与古诗文", null, "predict_classics", true);
        a.info("全键中文下，输入 u 后按部件拼音或 h、s、p、n、z 查字，例如 umumu 得到林。输入 v 可计算、转大写金额，或输入 2026-12-15、12:30 转换日期和时间。输入 rq、sj、xq 也能查看当前日期、时间和星期。")
                .switchRow(options, R.drawable.ic_keyboard, "拆字、日期与计算", "u 拆字  ·  v 数字工具", "typing_tools", true);
        a.info("只控制空白时的联想。关闭后，输入拼音、选词或句末的联想仍按各自设置生效。").switchRow(options, R.drawable.ic_keyboard, "空白输入框预测", null, "predict_empty", true);
        a.info("在句号、问号或换行之后提供开头常用语。").switchRow(options, R.drawable.ic_text, "句首建议", null, "predict_start", true);
        a.info("上屏、移动光标或删字之后，根据光标前的文字联想下一个词。").switchRow(options, R.drawable.ic_spark, "下一个词", null, "predict_next", true);
        page.addView(options);

        page.addView(a.header("我的词库"));
        LinearLayout packs = a.card();
        final PredictionUpdates.Pack pack = PredictionUpdates.current();
        shown = pack;
        SharedPreferences state = PredictionUpdates.status(a);
        boolean loaded = pack.words.version > 0;
        String label = loaded ? "扩展版 " + pack.words.version + " · " + pack.words.terms.size() + " 词" : "内置词库";
        String detail = loaded ? (pack.followed() ? "跟踪所选文件" : "已导入本机副本") :
                "可导入 Prelude 词库文件，保留内置词条";
        long checked = state.getLong("checked", 0L);
        if (pack.directory) detail = "跟踪所选文件夹中的 Prelude.tsv";
        if (loaded && checked > 0) detail += "\n最近检查 " + date(checked);
        if (pack.followed() && state.contains("issue")) detail += "\n" + state.getString("issue", "");
        if (PredictionUpdates.damaged()) detail = "扩展词库读取失败，请移除后重新导入";
        a.info("导入自己的 Prelude 词库文件（PreludeWords1 格式，最多 5000 词），补充专业术语和读音。和官方新词分开管理，同一个词以我的词库为准。").row(packs, R.drawable.ic_book, label, detail, null);
        TextView pick = a.info("选一个词库文件。可以只导入一次，也可以授权定期读取同一个文件，文件更新后自动换成新版本。").row(packs, R.drawable.ic_edit, loaded ? "更换词库文件" : "选择词库文件",
                null, new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) return;
                Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                open.addCategory(Intent.CATEGORY_OPENABLE);
                open.setType("*/*");
                open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                try { a.startActivityForResult(open, PICK); }
                catch (android.content.ActivityNotFoundException e) { a.toast("手机未提供文件选择器"); }
            }
        });
        pick.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 20), null);
        TextView folder = a.info("适合用同步工具（网盘等）替换文件的情况。只读取所选文件夹顶层名为 Prelude.tsv 的文件，不打开其他文件。").row(packs, R.drawable.ic_book, "选择更新文件夹",
                null, new View.OnClickListener() {
            public void onClick(View v) {
                if (busy) return;
                ui.dialog("选择专用文件夹？",
                        "系统授权范围包括整个文件夹。请单独建一个文件夹，放入 Prelude.tsv。输入法只保留读取授权，按名称查找这个文件，不打开其他文件。",
                        null, new PreludeUi.Btn("取消", 0, null),
                        new PreludeUi.Btn("选择文件夹", 1, new Runnable() {
                            public void run() {
                                Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
                                open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                                try { a.startActivityForResult(open, PICK_DIRECTORY); }
                                catch (android.content.ActivityNotFoundException e) { a.toast("系统未提供文件夹选择器"); }
                            }
                        })).show();
            }
        });
        folder.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 20), null);
        if (pack.followed()) {
            a.info("按这个间隔重新读取跟踪的文件，版本号更高且校验通过时自动替换。").valueRow(packs, R.drawable.ic_delay, "检查间隔", null,
                    CYCLES, DAYS, PredictionUpdates.WORD_DAYS, 2);
            a.info("马上重新读取跟踪的文件。").row(packs, R.drawable.ic_spark, "立即检查更新", null, new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() { return PredictionUpdates.check(a, true, new PredictionUpdates.Stop()); }
                }); }
            });
            a.info("保留当前词条，不再读取这个文件，并释放文件读取授权。").row(packs, R.drawable.ic_shield, "停止跟踪", null, new View.OnClickListener() {
                public void onClick(View v) { remove(true); }
            });
        }
        if (loaded || PredictionUpdates.damaged()) {
            a.info("删除本机的词库副本，回到内置词库。原文件、官方新词和个人预测不受影响。").row(packs, R.drawable.ic_delete, "移除我的词库", null, new View.OnClickListener() {
                public void onClick(View v) { remove(false); }
            });
        }
        page.addView(packs);
        refreshAfterMaintenance();
        if (!state.getBoolean("job_unavailable", false)) return;
        String note = "系统暂未允许后台任务，将在键盘服务或设置启动时检查。";
        TextView footer = ui.label(note, 13, ui.dim, false);
        footer.setPadding(ui.px(12), ui.px(12), ui.px(12), 0);
        page.addView(footer);
    }

    private void buildUpdates(LinearLayout page, final boolean model) {
        final String label = model ? "通用重排模型" : "官方新词";
        final boolean on = model ? ModelUpdates.enabled(a) : OfficialWords.enabled(a);
        final boolean pending = model ? ModelUpdates.hasPending(a) : OfficialWords.hasPending(a);
        final boolean installed = model ? ModelUpdates.canRollback(a) : OfficialWords.canRollback(a);
        page.addView(a.header(model ? "模型更新" : "词库更新"));
        LinearLayout box = a.card();
        String about = model
                ? "通用重排模型用来调整候选顺序，与本机的个人训练分开管理。模型和字表会先校验再试算。若需要更高版本的官方新词，会等待词包就绪。关闭更新不会关闭智能排序。"
                : "随应用提供的词包离线可用。开启后只下载更新版本，包含新词和常用拼写。同名词优先使用我的词库，拼写适配受“自动纠错”控制。";
        String summary = model ? ModelUpdates.status(a) : OfficialWords.status(a);
        if (model) shownModel = summary; else shownWords = summary;
        boolean offline = Endpoints.HOST.isEmpty();
        if (offline) about = "本地预览版不联网检查更新。" + (model ? "内置模型可用于智能排序。" :
                "已内置官方词表和拼音适配规则，仍可导入个人词库。");
        TextView head = a.info(about).updateRow(box, model ? R.drawable.ic_spark : R.drawable.ic_book,
                label, summary, offline ? null : new View.OnClickListener() {
            public void onClick(View v) {
                if (on) offDialog(model);
                else enableDialog(model);
            }
        });
        head.setText(offline ? "离线" : on ? "已开启" : "开启");
        head.setTextColor(offline ? ui.dim : ui.onTonal);
        head.setBackground(ui.round(offline ? ui.field : ui.tonal, 18));
        head.setPadding(ui.px(9), ui.px(6), ui.px(9), ui.px(6));
        if (on) {
            a.info("手动检查会立即联网。如果需要使用计费网络，将再次征求确认。").row(box, R.drawable.ic_spark,
                    model ? "立即检查模型更新" : "立即检查新词", null, new View.OnClickListener() {
                public void onClick(View v) { checkNow(model); }
            });
        }
        if (pending) {
            SharedPreferences state = model ? ModelUpdates.state(a) : OfficialWords.state(a);
            String notes = state.getString("pending_notes", "");
            a.info("只应用已下载并通过验证的版本。正在输入时，等这一段上屏或清空后再切换。").row(box,
                    R.drawable.ic_active, model ? "应用新模型" : "应用新词包", notes.isEmpty() ? null : notes,
                    new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() throws IOException {
                        return model ? ModelUpdates.applyPendingNow(a) : OfficialWords.applyPending(a);
                    }
                }); }
            });
        }
        if (on) {
            a.info("关闭后仅下载并校验，由你确认何时应用。").switchRow(box, R.drawable.ic_tune, "自动应用", null,
                    model ? ModelUpdates.AUTO : OfficialWords.AUTO, true);
            a.info("系统可能延后后台检查。打开键盘或设置时也会补查，选择“仅手动”可停止自动检查。")
                    .valueRow(box, R.drawable.ic_delay, "检查间隔", null, CYCLES, DAYS,
                            model ? ModelUpdates.DAYS : OfficialWords.DAYS, 2);
            a.info("关闭时只在 Wi‑Fi 等不计费网络自动检查。" + (model ? "模型约 12 MB。" : "每包最多 512 KB。"))
                    .switchRow(box, R.drawable.ic_shield, "允许计费网络", null,
                            model ? ModelUpdates.METERED : OfficialWords.METERED, false);
            a.info("接收测试频道的" + (model ? "模型" : "词包") + "，可能不稳定。此选项仅影响本组更新。")
                    .switchRow(box, R.drawable.ic_about, "测试频道", null,
                            model ? ModelUpdates.CHANNEL : OfficialWords.CHANNEL, false);
        }
        if (installed) {
            a.info("恢复兼容的上一版。没有可用副本时恢复内置版本。回退后暂停自动应用这一版。")
                    .row(box, R.drawable.ic_history, model ? "回退模型" : "回退词包", null, new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() throws IOException { return model ? ModelUpdates.rollback(a) : OfficialWords.rollback(a); }
                }); }
            });
        }
        if (!on && (installed || pending)) {
            a.row(box, R.drawable.ic_delete, model ? "移除已下载模型" : "移除已下载词包", null,
                    new View.OnClickListener() { public void onClick(View v) { offDialog(model); } });
        }
        page.addView(box);
    }

    private void enableDialog(final boolean model) {
        if (Endpoints.HOST.isEmpty()) { a.toast("离线预览版未配置更新服务"); return; }
        String what = model ? "通用重排模型和字表（约 12 MB）" : "官方词包（每包最多 512 KB）和拼音适配规则";
        ui.dialog(model ? "开启模型更新？" : "开启官方新词？",
                "从 " + Endpoints.HOST + " 下载签名的" + what + "。默认每 7 天在不计费网络下检查，校验通过后自动应用。"
                        + "请求不含输入记录、个人词库或设备标识。服务器会看到网络地址。"
                        + (model ? "开启后不会自动订阅官方新词。" : "模型更新需要另行开启。"),
                null, new PreludeUi.Btn("取消", 0, null), new PreludeUi.Btn("开启", 1, new Runnable() {
                    public void run() {
                        if (busy) { a.toast("正在处理上一次操作"); return; }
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
            if (busy) { a.toast("正在处理上一次操作"); return; }
            a.toast(model ? "正在检查模型更新…" : "正在检查官方新词…");
            perform(new Work() { public String run() {
                return model ? ModelUpdates.check(a, true) : OfficialWords.check(a, true);
            } });
        } };
        SharedPreferences settings = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE);
        if (!settings.getBoolean(model ? ModelUpdates.METERED : OfficialWords.METERED, false) && UpdateChecks.metered(a)) {
            ui.dialog("使用计费网络检查？", (model ? "模型约 12 MB。" : "每个词包最多 512 KB。")
                            + "仅允许本次检查和下载，不会修改自动更新设置。", null,
                    new PreludeUi.Btn("取消", 0, null), new PreludeUi.Btn("继续", 1, check)).show();
        } else check.run();
    }

    private void offDialog(final boolean model) {
        final String noun = model ? "模型" : "词包";
        final boolean on = model ? ModelUpdates.enabled(a) : OfficialWords.enabled(a);
        String detail = model ? "移除后使用内置模型，个人训练记录不受影响。" : "移除下载的副本后使用内置词包和拼音规则，依赖更高词包版本的模型会回退到兼容版本。";
        PreludeUi.Btn remove = new PreludeUi.Btn("移除" + noun, 0, new Runnable() {
            public void run() { disable(model, false); }
        });
        PreludeUi.Btn cancel = new PreludeUi.Btn("取消", 0, null);
        if (on) ui.dialog(model ? "关闭模型更新？" : "关闭官方新词？", "停止联网检查。保留的副本可以离线使用。" + detail,
                null, cancel, remove, new PreludeUi.Btn("保留" + noun, 1, new Runnable() {
                    public void run() { disable(model, true); }
                })).show();
        else ui.dialog("移除已下载" + noun + "？", detail, null, cancel, remove).show();
    }

    private void disable(final boolean model, final boolean keep) {
        if (busy) { a.toast("正在处理上一次操作"); return; }
        a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
                .edit().putBoolean(model ? ModelUpdates.ON : OfficialWords.ON, false).apply();
        perform(new Work() {
            public String run() {
                if (model) ModelUpdates.disable(a, keep); else OfficialWords.disable(a, keep);
                PredictionUpdates.schedule(a);
                return (keep ? "已停止更新，保留已下载的" : "已移除下载的") + (model ? "模型" : "词包");
            }
        });
    }

    static String date(long time) {
        Calendar when = Calendar.getInstance();
        int thisYear = when.get(Calendar.YEAR);
        when.setTimeInMillis(time);
        String pattern = when.get(Calendar.YEAR) == thisYear ? "MM-dd HH:mm" : "yyyy-MM-dd HH:mm";
        return new SimpleDateFormat(pattern, Locale.ROOT).format(new Date(time));
    }

    private void remove(final boolean keep) {
        String label = keep ? "停止跟踪" : "移除扩展词库";
        a.getWindow().getDecorView().requestFocus();
        ui.dialog(label + "？", keep ? "保留当前词条，以后不会再读取这个文件。" : "停止文件更新并删除本机副本。原文件保持不变。", null,
                new PreludeUi.Btn("取消", 0, null),
                new PreludeUi.Btn("确定", 1, new Runnable() {
                    public void run() { perform(new Work() {
                        public String run() throws IOException {
                            PredictionUpdates.remove(a, keep);
                            return keep ? "已停止跟踪" : "已移除扩展词库";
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
                catch (IOException e) { outcome = e.getMessage(); }
                catch (RuntimeException failed) { outcome = "操作失败，请检查文件和存储空间"; }
                final String msg = outcome;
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

    void picked(Uri uri, boolean tree) { picked = uri; directory = tree; }

    // 进入页面时，启动检查可能还在下载。等串行队列前面的工作结束后再比对，避免状态一直停在旧版本。
    private void refreshAfterMaintenance() {
        if (refreshQueued) return;
        refreshQueued = true;
        PredictionUpdates.IO.execute(new Runnable() {
            public void run() {
                a.runOnUiThread(new Runnable() {
                    public void run() {
                        refreshQueued = false;
                        if (!a.showingPrediction() || busy) return;
                        if (shown != PredictionUpdates.current() || !OfficialWords.status(a).equals(shownWords)
                                || !ModelUpdates.status(a).equals(shownModel)) a.refreshPrediction();
                    }
                });
            }
        });
    }

    void resume() {
        final Uri uri = picked;
        final boolean tree = directory;
        picked = null; directory = false;
        if (uri == null) {
            refreshAfterMaintenance();
            return;
        }
        perform(new Work() {
            public String run() throws IOException {
                final PredictionUpdates.Pack preview = PredictionUpdates.read(a, uri, tree);
                preview.words.replaces(PredictionUpdates.current().words);
                a.runOnUiThread(new Runnable() {
                    public void run() { if (a.showingPrediction()) confirm(preview); }
                });
                return null;
            }
        });
    }

    private void confirm(final PredictionUpdates.Pack pack) {
        StringBuilder sample = new StringBuilder();
        for (int i = 0; i < Math.min(6, pack.words.terms.size()); i++) {
            if (i != 0) sample.append("、");
            sample.append(pack.words.terms.get(i).word);
        }
        String summary = pack.words.terms.size() + " 个词条，包含" + sample
                + "\n\nSHA-256  " + pack.words.digest.substring(0, 16) + "…"
                + "\n请仅导入可信文件。跟踪后会按检查间隔读取该文件并自动应用新版本。"
                + (pack.directory ? "将持续读取所选文件夹顶层的 Prelude.tsv。" : "删除或移动原文件后可能需要重新授权。")
                + "导入将替换现有扩展词库及其更新来源。";
        ui.dialog("导入版本 " + pack.words.version + "？", summary, null,
                new PreludeUi.Btn("取消", 0, null),
                new PreludeUi.Btn("仅导入", 0, new Runnable() { public void run() { apply(pack, false); } }),
                new PreludeUi.Btn("导入并跟踪", 1, new Runnable() { public void run() { apply(pack, true); } })).show();
    }

    private void apply(final PredictionUpdates.Pack pack, final boolean follow) {
        perform(new Work() {
            public String run() throws IOException {
                PredictionUpdates.install(a, pack, follow);
                return follow ? "已导入并跟踪文件" : "已导入词库";
            }
        });
    }
}
