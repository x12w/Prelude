package com.shurufa.ime;

import android.content.Intent;
import android.net.Uri;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

import static com.shurufa.ime.KeyboardExtension.Kind;

/** Keyboard extension settings own the picker and previews, never the IME.
 * The confirmation uses the exact snapshot read from the selected document. */
final class KeyboardExtensionPage implements KeyboardExtensions.Listener {
    private static final Executor READS = Executors.newSingleThreadExecutor();
    private final SettingsActivity a;
    private final KeyboardExtensions library;
    private KeyboardShelf layouts, styles;
    private PreludeUi ui;
    private boolean busy;
    private Uri picked;
    private Kind requested;

    KeyboardExtensionPage(SettingsActivity activity) {
        a = activity;
        library = KeyboardExtensions.get(activity);
        library.observe(this);
    }

    void close() { library.detach(this); }

    @Override public void changed(KeyboardShelf keys, KeyboardShelf colors) {
        layouts = keys;
        styles = colors;
        a.sectionSummary(SettingsSection.EXTENSIONS, summary());
        if (ui != null) a.refreshSection(SettingsSection.EXTENSIONS);
        if (a.showingKeyboardExtensions()) resume();
    }

    String summary() {
        String keys = layouts != null && layouts.active != null ? layouts.active.name : I18n.t("键位");
        String look = styles != null && styles.active != null ? styles.active.name : I18n.t("按键样式");
        return keys + " · " + look;
    }

    void build(LinearLayout page, PreludeUi current) {
        ui = current;
        if (layouts == null) { page.addView(a.header(I18n.t("正在检查"))); return; }
        LinearLayout actions = a.card();
        importer(actions, layouts);
        importer(actions, styles);
        if (actions.getChildCount() != 0) {
            TextView samples = a.row(actions, R.drawable.ic_spark, I18n.t("试用示例"), null,
                    new Action() { public void run() { read(null, null); } });
            ((View)samples.getParent()).setTag("extension.examples");
            samples.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
            page.addView(actions);
        }
        if (layouts.active != null || styles.active != null)
            page.addView(new ExtensionPreview(ui, layouts.active, styles.active));
        group(page, layouts);
        group(page, styles);
        TextView note = ui.label(I18n.t("键位和样式可单独切换。暂停后使用原来的设置。"), 14, ui.dim, false);
        note.setPadding(ui.px(10), ui.px(16), ui.px(10), ui.px(8));
        page.addView(note);
    }

    private abstract static class Action implements Runnable, View.OnClickListener {
        public final void onClick(View ignored) { run(); }
    }

    private void group(LinearLayout page, final KeyboardShelf shelf) {
        if (!shelf.damaged && shelf.installed.isEmpty()) return;
        final boolean keys = shelf.kind == Kind.LAYOUT;
        page.addView(a.header(keys ? I18n.t("键位") : I18n.t("按键样式")));
        LinearLayout list = a.card();
        page.addView(list);
        if (shelf.damaged) {
            a.row(list, R.drawable.ic_delete, I18n.t("重置"), I18n.t("本地文件损坏"), new Action() {
                public void run() { confirmRemoval(shelf, null); }
            });
            return;
        }
        for (final KeyboardExtension entry : shelf.installed.values()) {
            TextView state = a.row(list, keys ? R.drawable.ic_keyboard : R.drawable.ic_palette, entry.name,
                    entry.id + " · v" + entry.version, new Action() {
                public void run() { preview(shelf, entry, false); }
            });
            if (entry == shelf.active) {
                state.setText(I18n.t("正在使用"));
                state.setTextColor(ui.accent);
            } else state.setCompoundDrawables(null, null, ui.glyph(R.drawable.ic_next, ui.dim, 19), null);
            ((View)state.getParent()).setTag("extension." + shelf.kind.key + "." + entry.id);
        }
    }

    private void importer(LinearLayout list, final KeyboardShelf shelf) {
        final boolean keys = shelf.kind == Kind.LAYOUT;
        if (shelf.damaged) return;
        TextView choice = a.row(list, R.drawable.ic_download,
                keys ? I18n.t("导入键位") : I18n.t("导入样式"), shelf.kind.tag + " · TSV", new Action() {
            public void run() {
                if (busy) { a.toast(I18n.t("正在处理上一次操作")); return; }
                Intent open = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                        .setType("*/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                try { a.startActivityForResult(open, keys ? SettingsRequest.LAYOUT : SettingsRequest.STYLE); }
                catch (android.content.ActivityNotFoundException unavailable) {
                    a.toast(I18n.t("手机未提供文件选择器"));
                }
            }
        });
        ((View)choice.getParent()).setTag("extension.import." + shelf.kind.key);
    }

    void picked(Uri uri, int code) {
        picked = uri;
        requested = code == SettingsRequest.LAYOUT ? Kind.LAYOUT : Kind.STYLE;
        if (a.showingKeyboardExtensions()) resume();
    }

    void resume() {
        if (picked == null || layouts == null) return;
        Uri uri = picked;
        picked = null;
        read(requested, uri);
    }

    private void read(final Kind kind, final Uri uri) {
        if (busy) { a.toast(I18n.t("正在处理上一次操作")); return; }
        busy = true;
        READS.execute(new Runnable() {
            public void run() {
                List<KeyboardExtension> items;
                try {
                    items = kind == null ? KeyboardDocuments.examples(a.getAssets())
                            : Collections.singletonList(KeyboardDocuments.selected(a, uri, kind));
                } catch (IOException | SecurityException invalid) {
                    items = Collections.emptyList();
                }
                final List<KeyboardExtension> result = items;
                a.runOnUiThread(new Runnable() { public void run() {
                    busy = false;
                    if (!a.showingKeyboardExtensions()) return;
                    if (result.isEmpty()) a.toast(I18n.t("键盘扩展格式或内容无效"));
                    else if (kind == null) examples(result);
                    else offer(result.get(0));
                } });
            }
        });
    }

    private void examples(final List<KeyboardExtension> items) {
        String[] names = new String[items.size()], types = new String[items.size()];
        for (int i = 0; i < items.size(); i++) {
            KeyboardExtension item = items.get(i);
            names[i] = item.name;
            types[i] = (item.kind == Kind.LAYOUT ? I18n.t("键位") : I18n.t("按键样式")) + " · " + item.id;
        }
        ui.choice(I18n.t("试用示例"), names, types, -1, new PreludeUi.OnPick() {
            public void pick(int index) { offer(items.get(index)); }
        }).show();
    }

    private void offer(KeyboardExtension entry) {
        KeyboardShelf shelf = entry.kind == Kind.LAYOUT ? layouts : styles;
        if (shelf.damaged) { a.toast(I18n.t("本地文件损坏")); return; }
        KeyboardExtension existing = shelf.installed.get(entry.id);
        if (existing != null && existing.digest.equals(entry.digest)) preview(shelf, existing, false);
        else preview(shelf, entry, true);
    }

    private void preview(final KeyboardShelf shelf, final KeyboardExtension entry, boolean install) {
        if (busy || !a.showingKeyboardExtensions()) return;
        final boolean active = shelf.active == entry;
        final KeyboardShelf next;
        try {
            next = install ? shelf.install(entry) : shelf.select(active ? null : entry.id);
        } catch (IOException error) { a.toast(I18n.t(error.getMessage())); return; }
        String description = entry.id + " · v" + entry.version + "\nSHA-256  " + entry.digest.substring(0, 16) + "…";
        KeyboardExtension layout = entry.kind == Kind.LAYOUT ? entry : layouts.active;
        KeyboardExtension style = entry.kind == Kind.STYLE ? entry : styles.active;
        if (entry.kind == Kind.LAYOUT)
            description += "\n" + I18n.t("缺少所需按键时，该键盘沿用原布局。");
        View picture = new ExtensionPreview(ui, layout, style);
        PreludeUi.Btn cancel = new PreludeUi.Btn(I18n.t("取消"), 0, null);
        PreludeUi.Btn apply = new PreludeUi.Btn(active ? I18n.t("暂停使用") : I18n.t("使用"), 1, new Action() {
            public void run() { save(shelf, next); }
        });
        if (install) ui.dialog(entry.name, description, picture, cancel, apply).show();
        else ui.dialog(entry.name, description, picture, cancel, new PreludeUi.Btn(I18n.t("移除"), 0, new Action() {
            public void run() { confirmRemoval(shelf, entry); }
        }), apply).show();
    }

    private void confirmRemoval(final KeyboardShelf shelf, final KeyboardExtension entry) {
        String action = entry == null ? I18n.t("重置") : I18n.t("移除");
        ui.dialog(action + I18n.t("？"), entry == null ? I18n.t("本地文件损坏") : entry.name, null,
                new PreludeUi.Btn(I18n.t("取消"), 0, null), new PreludeUi.Btn(action, 1, new Action() {
            public void run() {
                try { save(shelf, entry == null ? KeyboardShelf.empty(shelf.kind) : shelf.remove(entry.id)); }
                catch (IOException error) { a.toast(I18n.t("操作失败，请检查文件和存储空间")); }
            }
        })).show();
    }

    private void save(KeyboardShelf previous, KeyboardShelf next) {
        if (busy || !a.showingKeyboardExtensions()) return;
        busy = true;
        library.replace(previous, next, new KeyboardExtensions.Completion() {
            public void finished(boolean success) {
                busy = false;
                if (!success && a.showingKeyboardExtensions())
                    a.toast(I18n.t("操作失败，请检查文件和存储空间"));
            }
        });
    }
}
