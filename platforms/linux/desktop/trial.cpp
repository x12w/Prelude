#include "trial.h"
#include "prelude_settings.hpp"
#include <QTextBoundaryFinder>
#include <vector>

namespace prelude {
namespace {
uint32_t symbol(int key, const QString &text) {
    switch (key) {
    case Qt::Key_Shift: return XKB_KEY_Shift_L;
    case Qt::Key_Return: case Qt::Key_Enter: return XKB_KEY_Return;
    case Qt::Key_Backspace: return XKB_KEY_BackSpace;
    case Qt::Key_Delete: return XKB_KEY_Delete;
    case Qt::Key_Escape: return XKB_KEY_Escape;
    case Qt::Key_Tab: case Qt::Key_Backtab: return XKB_KEY_Tab;
    case Qt::Key_Left: return XKB_KEY_Left;
    case Qt::Key_Right: return XKB_KEY_Right;
    case Qt::Key_Up: return XKB_KEY_Up;
    case Qt::Key_Down: return XKB_KEY_Down;
    case Qt::Key_Home: return XKB_KEY_Home;
    case Qt::Key_End: return XKB_KEY_End;
    case Qt::Key_PageUp: return XKB_KEY_Page_Up;
    case Qt::Key_PageDown: return XKB_KEY_Page_Down;
    case Qt::Key_F9: return XKB_KEY_F9;
    case Qt::Key_F12: return XKB_KEY_F12;
    }
    if (text.size() == 1 && text.front().isPrint()) return text.front().unicode();
    return key >= 32 && key <= 126 ? key : 0;
}
} // namespace

Trial::Trial(QObject *parent) : QObject(parent),
    data_(prelude_load_user(PRELUDE_DATA_DIR, nullptr), prelude_unload),
    session_(prelude_create(data_.get(), PRE_TRIAL), prelude_destroy) {
    prelude_trial_boundary(session_.get(), [](const char *text, size_t end) -> size_t {
        QTextBoundaryFinder finder(QTextBoundaryFinder::Grapheme, QString::fromUtf8(text));
        finder.setPosition(qsizetype(end));
        return size_t(std::max<qsizetype>(0, finder.toPreviousBoundary()));
    });
    pen_.setMaxThreadCount(1);
}

Trial::~Trial() {
    pen_.clear();
    pen_.waitForDone();
}

void Trial::recognize(int generation, const QVariantList &strokes) {
    pen_.clear();
    if (strokes.isEmpty() || strokes.size() > 3 * 8192 || strokes.size() % 3 != 0) return;
    std::vector<float> points;
    points.reserve(strokes.size());
    for (const auto &coord : strokes) points.push_back(coord.toFloat());
    // Only immutable resource data crosses this boundary, never the trial session.
    pen_.start([this, generation, points = std::move(points)] {
        QVariantList candidates;
        for (const auto &item : recognizeInk(data_.get(), points))
            candidates.push_back(QVariantMap{{"text", QString::fromStdString(item.text)},
                                            {"reading", QString::fromStdString(item.reading)}});
        QMetaObject::invokeMethod(this, [this, generation, candidates] {
            emit handwritten(generation, candidates);
        }, Qt::QueuedConnection);
    });
}

bool Trial::apply(const Preferences &prefs, bool resetScheme) {
    if (!session_ || !prelude_set_shortcuts(data_.get(), prefs.rows().c_str())) return false;
    if (resetScheme && prelude_option(nullptr,"managed",-1)==0) {
        prelude_reset(session_.get());
        prelude_key(session_.get(), prefs.wubi ? PRE_SET_WUBI : PRE_SET_PINYIN, 0);
    }
    prelude_privacy(session_.get(), prefs.privateMode ? PRE_PRIVATE : PRE_NORMAL);
    emit changed();
    return true;
}

QVariantMap Trial::view() const {
    PreludeView v{};
    if (!prelude_view(session_.get(), &v)) return {{"ready", false}};
    const auto raw = QString::fromUtf8(v.preedit).toStdU32String();
    const auto cursor = std::min<qsizetype>(raw.size(), v.cursor);
    QStringList words;
    for (int i = 0; i < v.count; ++i) words.append(QString::fromStdString(label(v, i)));
    const bool methods = prelude_choosing_method(session_.get());
    const bool panelOnly = v.composing && prelude_panel_preedit(session_.get());
    const auto title = methods ? QString::fromUtf8(panelLabel(session_.get(), "全部输入法"))
        : raw.empty() ? QString::fromStdString(modeName(v, session_.get())) : QString::fromUtf8(v.preedit);
    return {{"title", title}, {"methods", methods}, {"numbered", numberedCandidates(v, methods)},
            {"ready", true}, {"revision", QVariant::fromValue<qulonglong>(v.revision)},
            {"text", QString::fromUtf8(prelude_trial_text(session_.get()))}, {"panelOnly", panelOnly},
            {"caret", panelOnly && !methods ? int(QString::fromUcs4(raw.data(), cursor).toUtf8().size()) : -1},
            {"left", panelOnly ? QString() : QString::fromUcs4(raw.data(), cursor)},
            {"right", panelOnly ? QString() : QString::fromUcs4(raw.data() + cursor, raw.size() - cursor)},
            {"mode", v.mode}, {"composing", bool(v.composing)}, {"words", words},
            {"selected", v.highlighted},
            {"page", v.page}, {"pages", (v.total + prelude_page_size(session_.get()) - 1) / prelude_page_size(session_.get())}};
}

bool Trial::key(int key, const QString &text, int modifiers, bool release, bool repeat) {
    if (!session_) return false;
    if (repeat && key == Qt::Key_Shift) return true;
    const uint32_t sym = symbol(key, text);
    const uint32_t mask = (modifiers & Qt::ShiftModifier ? 1 : 0) |
                          (modifiers & Qt::ControlModifier ? 4 : 0) |
                          (modifiers & Qt::AltModifier ? 8 : 0) |
                          (modifiers & Qt::MetaModifier ? 64 : 0);
    unsigned literal = 0;
    if (!release) {
        if (text.size() == 1 && text.front().isPrint()) literal = text.front().unicode();
        if (text.size() == 2 && text.front().isHighSurrogate() && text.back().isLowSurrogate())
            literal = QChar::surrogateToUcs4(text.front(), text.back());
    }
    bool sent = false;
    auto send = [&](unsigned code, unsigned mods) {
        sent = true;
        return prelude_trial_key(session_.get(), code, mods, literal) != 0;
    };
    const bool handled = keys_.translate(session_.get(), sym, mask, release, send);
    if (!handled && (release || key == Qt::Key_Shift || key == Qt::Key_Control ||
                     key == Qt::Key_Alt || key == Qt::Key_Meta)) return false;
    // Qt may supply printable text without a corresponding ASCII keysym.
    // An unhandled shortcut can also have dismissed a candidate panel.
    const bool accepted = handled || (!sent && send(0, preModifiers(mask)));
    emit changed();
    return accepted;
}

void Trial::choose(qulonglong revision, int index) {
    if (prelude_trial_choose(session_.get(), revision, index)) emit changed();
}
void Trial::mode(int mode) {
    const auto key = mode == -1 ? unsigned(PRE_NEXT_MODE) : unsigned(PRE_SET_MODE)+unsigned(mode);
    if (prelude_trial_key(session_.get(), key, 0, 0)) emit changed();
}

QStringList Trial::expressions(const QString &query) {
    auto *text=prelude_assist(data_.get(),query.toUtf8().constData());
    const auto list=QString::fromUtf8(text).split('\n',Qt::SkipEmptyParts);
    prelude_free_text(text);
    return list;
}

void Trial::clear() {
    keys_ = {};
    prelude_trial_clear(session_.get());
    emit changed();
}
void Trial::cancel() {
    keys_ = {};
    prelude_reset(session_.get());
    emit changed();
}
void Trial::page(bool forward) {
    if (prelude_trial_key(session_.get(), forward ? PRE_PAGE_DOWN : PRE_PAGE_UP, 0, 0)) emit changed();
}
} // namespace prelude
