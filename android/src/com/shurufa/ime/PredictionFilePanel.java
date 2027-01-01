package com.shurufa.ime;

import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/** Presents local files only. Activity result IDs and labels are UI concerns,
 * independent of the on-disk formats and the decoder's component bindings. */
final class PredictionFilePanel {
    interface Host {
        void choose(int request);
        void apply(LocalPrediction<?> slot, LocalPrediction<?>.Preview replacement);
    }

    private static final class Item {
        final int request;
        final LocalPrediction<?> slot;
        final String title, pick, description, remove;
        Item(int request, LocalPrediction<?> slot, String pick, String description, String remove) {
            this.request = request;
            this.slot = slot;
            this.title = slot.spec.title;
            this.pick = pick;
            this.description = description;
            this.remove = remove;
        }
    }

    private static final Item[] ITEMS = {
            new Item(SettingsRequest.SENTENCE, PredictionFiles.SENTENCE,
                    "选择模型文件",
                    "用本机文件调整长句候选。仅支持 WX01 格式的 sentence.bin，最大 6 MB。",
                    "仅移除本机的长句模型副本，原文件和词库保持不变。"),
            new Item(SettingsRequest.EXACT, PredictionFiles.EXACT,
                    "选择整词索引",
                    "用于匹配完整词条和简拼。支持 PXT1、PXT2 格式的 exact-zh.bin，最大 12 MB。",
                    "仅移除本机的整词索引副本，保留原文件、个人词库和选词记录。")
    };

    private final SettingsActivity activity;
    private final Host host;
    private final Map<LocalPrediction<?>, String> shown = new IdentityHashMap<>();

    PredictionFilePanel(SettingsActivity activity, Host host) {
        this.activity = activity;
        this.host = host;
    }

    static LocalPrediction<?> file(int request) {
        for (Item item : ITEMS) if (item.request == request) return item.slot;
        return null;
    }

    boolean changed() {
        for (Item item : ITEMS) if (!Objects.equals(shown.get(item.slot), item.slot.status())) return true;
        return false;
    }

    void build(LinearLayout page, final PreludeUi ui) {
        page.addView(activity.header(I18n.t("本地预测资源")));
        LinearLayout group = activity.card();
        for (final Item item : ITEMS) {
            String status = item.slot.status();
            shown.put(item.slot, status);
            String detail = status == null ? "…" : status.isEmpty() ? I18n.t("内置")
                    : LocalPrediction.DAMAGED.equals(status) ? I18n.t("本地文件损坏") + " · " + I18n.t("内置")
                    : "SHA-256  " + status.substring(0, 12) + "…";
            TextView pick = activity.info(I18n.t(item.description))
                    .row(group, R.drawable.ic_spark, I18n.t(item.pick), I18n.t(item.title) + " · " + detail,
                            new View.OnClickListener() {
                                public void onClick(View view) { host.choose(item.request); }
                            });
            ((View)pick.getParent()).setTag(item.slot.key + ".choose");
            pick.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
            if (status != null && !status.isEmpty()) {
                final String restore = I18n.t("恢复内置版本");
                TextView reset = activity.row(group, R.drawable.ic_history, restore, I18n.t(item.title),
                        new View.OnClickListener() {
                            public void onClick(View view) {
                                ui.dialog(restore, I18n.t(item.remove), null,
                                        new PreludeUi.Btn(I18n.t("取消"), 0, null),
                                        new PreludeUi.Btn(I18n.t("确定"), 1, new Runnable() {
                                            public void run() { host.apply(item.slot, null); }
                                        })).show();
                            }
                        });
                ((View)reset.getParent()).setTag(item.slot.key + ".restore");
            }
        }
        page.addView(group);
    }

    void confirm(PreludeUi ui, final LocalPrediction<?> slot, final LocalPrediction<?>.Preview preview) {
        for (Item item : ITEMS) if (item.slot == slot) {
            String detail = preview.format + "   ·   SHA-256  " + preview.digest.substring(0, 16) + "…\n\n"
                    + I18n.t("仅保存所选文件的本机副本。请只使用可信来源的文件。") + "\n"
                    + I18n.t("点「应用」保存，正在输入时会等本次输入结束再生效。");
            ui.dialog(I18n.t(item.title), detail, null,
                    new PreludeUi.Btn(I18n.t("取消"), 0, null),
                    new PreludeUi.Btn(I18n.t("应用"), 1, new Runnable() {
                        public void run() { host.apply(slot, preview); }
                    })).show();
            return;
        }
    }
}
