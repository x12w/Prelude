package com.shurufa.ime;

import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.text.DateFormat;
import java.util.Date;

/** Settings that never expose a history row. ReviewPage is behind the records lock. */
final class PredictionSettings {
    static final int PICK = 144, PICK_DIRECTORY = 145;
    private static final String[] CYCLES = {"仅手动", "每天", "每 7 天", "每 30 天"};
    private static final int[] DAYS = {0, 1, 7, 30};
    private final SettingsActivity a;
    private final PreludeUi ui;
    private boolean busy;
    private Uri picked;
    private boolean directory;
    private PredictionUpdates.Pack shown;

    PredictionSettings(SettingsActivity activity, PreludeUi style) {
        a = activity;
        ui = style;
    }

    void build(LinearLayout page) {
        page.addView(a.header("模型训练"));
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
        a.row(train, R.drawable.ic_spark, "个人预测模型", model, null);
        TextView link = a.row(train, R.drawable.ic_shield, "审阅训练数据", "逐条确认哪些输入记录用于训练，需验证身份", new View.OnClickListener() {
            public void onClick(View v) { a.openReview(); }
        });
        link.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 20), null);
        a.row(train, R.drawable.ic_tune, "立即训练", "用当前已确认的记录重新训练", new View.OnClickListener() {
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
        a.valueRow(train, R.drawable.ic_delay, "自动训练", "按周期用已确认的记录重新训练，近期记录权重更高",
                CYCLES, DAYS, PredictionUpdates.MODEL_DAYS, 2);
        page.addView(train);

        page.addView(a.header("个人学习"));
        LinearLayout learning = a.card();
        a.switchRow(learning, R.drawable.ic_history, "保存中文历史", "保留最近 2 万条，作为可审阅的训练数据；关闭后停止新增", "record_chinese", true);
        a.switchRow(learning, R.drawable.ic_tune, "即时调频", "选词后提高该词的排序，重复选择影响更大；上屏 5 秒内删除会撤回", "instant_learning", true);
        page.addView(learning);

        page.addView(a.header("中文候选"));
        LinearLayout options = a.card();
        a.switchRow(options, R.drawable.ic_spark, "智能排序", "关闭后保留基础候选与联想", "neural", true);
        String nnStatus = ShurufaIME.neuralStatus();
        if (nnStatus != null) a.row(options, R.drawable.ic_about, "排序模型状态", nnStatus, null);
        a.switchRow(options, R.drawable.ic_keyboard, "拼音补全", "打出首个音节即可点选完整词", "predict_complete", true);
        a.switchRow(options, R.drawable.ic_text, "句首建议", "空白输入框或新句子显示常用开头", "predict_start", true);
        a.switchRow(options, R.drawable.ic_spark, "下一个词", "根据光标前的文字联想", "predict_next", true);
        page.addView(options);

        buildOfficial(page);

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
        a.row(packs, R.drawable.ic_book, label, detail, null);
        TextView pick = a.row(packs, R.drawable.ic_edit, loaded ? "更换词库文件" : "选择词库文件",
                "可一次导入，也可授权定期读取同一文件", new View.OnClickListener() {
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
        TextView folder = a.row(packs, R.drawable.ic_book, "选择更新文件夹",
                "适合同步工具替换文件的情况，仅读取顶层的 Prelude.tsv", new View.OnClickListener() {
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
            a.valueRow(packs, R.drawable.ic_delay, "检查间隔", "自动替换为校验通过的更高版本",
                    CYCLES, DAYS, PredictionUpdates.WORD_DAYS, 2);
            a.row(packs, R.drawable.ic_spark, "立即检查更新", null, new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() { return PredictionUpdates.check(a, true, new PredictionUpdates.Stop()); }
                }); }
            });
            a.row(packs, R.drawable.ic_shield, "停止跟踪", "保留当前版本，释放文件授权", new View.OnClickListener() {
                public void onClick(View v) { remove(true); }
            });
        }
        if (loaded || PredictionUpdates.damaged()) {
            a.row(packs, R.drawable.ic_delete, "移除我的词库", "回到内置词库，官方新词和个人预测不变", new View.OnClickListener() {
                public void onClick(View v) { remove(false); }
            });
        }
        page.addView(packs);
        String note = "定期任务由系统安排，可能延后。打开键盘服务或设置时也会检查到期任务。英文学习单独管理。";
        if (state.getBoolean("job_unavailable", false)) note = "系统暂未允许后台任务，将在键盘服务或设置启动时检查。";
        TextView footer = ui.label(note, 13, ui.dim, false);
        footer.setPadding(ui.px(12), ui.px(12), ui.px(12), 0);
        page.addView(footer);
    }

    private void buildOfficial(LinearLayout page) {
        page.addView(a.header("官方新词"));
        LinearLayout box = a.card();
        final boolean on = OfficialWords.enabled(a);
        final SharedPreferences settings = a.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE);
        TextView head = a.row(box, R.drawable.ic_book, "官方新词", on ? OfficialWords.status(a)
                : "从 Prelude 服务器下载新词、热词小词包，在 App 内一键更新", new View.OnClickListener() {
            public void onClick(View v) {
                if (on) offDialog();
                else ui.dialog("开启官方新词？",
                        "输入法会定期从 apps.example.com 下载签名词包（每次最多 512 KB），只下载、不上传：请求不含输入内容、历史、设备标识或你的词库。服务器会看到网络地址。默认只在不计费网络（如 Wi‑Fi）下自动检查，可随时关闭。",
                        null, new PreludeUi.Btn("取消", 0, null),
                        new PreludeUi.Btn("开启并检查", 1, new Runnable() {
                            public void run() { perform(new Work() {
                                public String run() {
                                    OfficialWords.enable(a);
                                    PredictionUpdates.schedule(a);
                                    return OfficialWords.check(a, true);
                                }
                            }); }
                        })).show();
            }
        });
        head.setText(on ? "已开启" : "开启");
        if (on) {
            a.row(box, R.drawable.ic_spark, "立即检查更新", null, new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() { return OfficialWords.check(a, true); }
                }); }
            });
            if (OfficialWords.hasPending(a)) a.row(box, R.drawable.ic_active, "应用新版本", null, new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() throws IOException { return OfficialWords.applyPending(a); }
                }); }
            });
            a.switchRow(box, R.drawable.ic_tune, "自动应用", "校验通过后直接生效，关闭则先下载、由你确认", OfficialWords.AUTO, true);
            a.valueRow(box, R.drawable.ic_delay, "检查间隔", null, CYCLES, DAYS, OfficialWords.DAYS, 2);
            a.switchRow(box, R.drawable.ic_shield, "允许使用移动数据", "关闭时只在不计费网络下自动检查", OfficialWords.METERED, false);
            a.switchRow(box, R.drawable.ic_about, "测试频道", "提前收到未正式发布的词包，可能不稳定", OfficialWords.CHANNEL, false);
            if (OfficialWords.canRollback(a)) a.row(box, R.drawable.ic_history, "回退上一版", "回退的版本不再自动应用，直到发布更高版本", new View.OnClickListener() {
                public void onClick(View v) { perform(new Work() {
                    public String run() throws IOException { return OfficialWords.rollback(a); }
                }); }
            });
        }
        page.addView(box);
    }

    private void offDialog() {
        ui.dialog("关闭官方新词？", "关闭后不再联网检查。可以保留已下载的词条，也可以一并删除。", null,
                new PreludeUi.Btn("取消", 0, null),
                new PreludeUi.Btn("删除词条", 0, new Runnable() { public void run() { perform(new Work() {
                    public String run() { OfficialWords.disable(a, false); PredictionUpdates.schedule(a); return "已关闭并删除官方词条"; }
                }); } }),
                new PreludeUi.Btn("保留词条", 1, new Runnable() { public void run() { perform(new Work() {
                    public String run() { OfficialWords.disable(a, true); PredictionUpdates.schedule(a); return "已关闭，保留已下载的词条"; }
                }); } })).show();
    }

    static String date(long time) {
        return DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(time));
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

    void resume() {
        final Uri uri = picked;
        final boolean tree = directory;
        picked = null; directory = false;
        if (uri == null) {
            PredictionUpdates.IO.execute(new Runnable() {
                public void run() {
                    a.runOnUiThread(new Runnable() {
                        public void run() { if (shown != PredictionUpdates.current()) a.refreshPrediction(); }
                    });
                }
            });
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
