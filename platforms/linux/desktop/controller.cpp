#include "controller.h"
#include "catalog.h"
#include "prelude_art.h"
#include <QColor>
#include <QDir>
#include <QLocale>
#include <QFileInfo>
#include <QRegularExpression>
#include <QSaveFile>

namespace prelude {
Controller::Controller() : prefs_(Preferences::load(&valid_)) {
    // Never show learning as active in a private profile.
    const int privacy = prelude_option(nullptr,"private",-1);
    if (privacy < 0) valid_ = false;
    prefs_.privateMode |= privacy != 0;
    connect(&system_, &Integration::notice, this, &Controller::notice);
    connect(&library_, &Library::notice, this, &Controller::notice);
    connect(&library_, &Library::changed, this, [this] {
        trial_.apply(prefs_, false);
        emit optionsChanged();
        system_.reload();
    });
    if (!valid_ || !trial_.apply(prefs_, true)) {
        valid_ = false;
        prefs_ = {};
        prefs_.privateMode = true;
        trial_.apply(prefs_, true);
    }
}

void Controller::Raise() {
    if (!window_) return;
    if (window_->visibility() == QWindow::Minimized) window_->showNormal();
    window_->show();
    window_->raise();
    window_->requestActivate();
}

int Controller::uiLocale(int setting) const {
    return prelude_ui_locale(setting, QLocale::system().name().toUtf8().constData());
}

QString Controller::uiText(int locale, const QString &label) const {
    const auto key=label.toUtf8();
    return QString::fromUtf8(prelude_ui_label(locale, key.constData()));
}

QVariantMap Controller::options() const {
    QVariantMap result = {{"valid", valid_}, {"privateMode", prefs_.privateMode},
            {"wubi", prefs_.wubi}, {"vertical", prefs_.vertical}, {"theme", prefs_.theme}, {"nativePanel", prefs_.nativePanel},
            {"rememberAccent", prefs_.rememberAccent}, {"quiet", prefs_.quiet}, {"style", prefs_.style}, {"accent", prefs_.accent}, {"reduceTransparency", prefs_.reduceTransparency},
            {"suggested", looks::materials[prefs_.style].suggested}, {"glass", looks::materials[prefs_.style].blur > 0},
            {"fontSize", prefs_.fontSize}, {"undoPick", prelude_undo_pick(nullptr, -1) != 0},
            {"onSwitch", prelude_composition_action(nullptr, PRE_ON_SWITCH, -1)},
            {"onClose", prelude_composition_action(nullptr, PRE_ON_CLOSE, -1)}};
    auto current=Library::settings();
    for (auto it=current.constBegin();it!=current.constEnd();++it)
        if (!result.contains(it.key())) result.insert(it.key(),it.value());
    if (prefs_.wubi && !result.value("managed").toBool()) result["default"]=PRE_WUBI;
    return result;
}

QStringList Controller::styles() const {
    QStringList names;
    for (const auto &style : looks::materials) names << QString::fromUtf8(style.name.data());
    return names;
}

// Styles of one group are adjacent in presets.json.
QVariantList Controller::presetGroups() const {
    static_assert(int(looks::materials.size()) == PRE_PRESET + PRE_PRESETS && looks::builtin == PRE_PRESET);
    QVariantList groups;
    for (int g = 0, style = PRE_PRESET; g < int(std::size(pre_preset_groups)); ++g) {
        const int first = style;
        while (pre_is_preset(style) && pre_preset(style)->group == g) ++style;
        groups << QVariantMap{{"name", QString::fromUtf8(pre_preset_groups[g])}, {"first", first}, {"count", style - first}};
    }
    return groups;
}

QVariantList Controller::accents() const {
    QVariantList colors;
    for (const auto &accent : looks::accents)
        colors << QVariantMap{{"name", QString::fromUtf8(accent.name.data())},
                              {"light", QColor::fromRgb(accent.light)}, {"dark", QColor::fromRgb(accent.dark)}};
    return colors;
}

QVariantList Controller::shortcuts() const {
    QVariantList entries;
    for (const auto &[key, word] : prefs_.shortcuts)
        entries << QVariantMap{{"key", QString::fromStdString(key)}, {"word", QString::fromStdString(word)}};
    return entries;
}

bool Controller::reject(const QString &message) {
    emit notice(message);
    return false;
}

bool Controller::save(const Preferences &prefs) {
    if (!valid_) return reject("设置文件无法读取，已保留原文件");
    if (prefs == prefs_) return true;
    const auto path = QString::fromStdString(Preferences::path().string());
    const auto data = QByteArray::fromStdString(prefs.encode());
    if (path.isEmpty() || !QDir().mkpath(QFileInfo(path).absolutePath())) return reject("无法打开设置目录");
    if (prefs.rows().size() > 256 * 1024 || data.size() > 512 * 1024) return reject("短语总长度已达上限");
    QSaveFile file(path);
    if (!file.open(QIODevice::WriteOnly) || file.write(data) != data.size() || !file.commit())
        return reject("保存失败，请检查设置目录的写入权限");
    // Linux also accepts a shared profile copied from another desktop. Its
    // private flag is a second veto, cleared only by an explicit user action.
    if (prefs_.privateMode && !prefs.privateMode && prelude_option(nullptr, "private", -1) != 0 &&
        prelude_option(nullptr, "private", 0) != 0) {
        // The shared flag still keeps every client private.
        return reject("无法关闭隐私模式，请检查用户配置目录");
    }
    const bool reset = prefs.wubi != prefs_.wubi || prefs.shortcuts != prefs_.shortcuts;
    const bool inputChanged = reset || prefs.privateMode != prefs_.privateMode;
    prefs_ = prefs;
    // Restyling a live trial should not rebuild the phrase table or issue a
    // second candidate update. The view observes optionsChanged directly.
    if (inputChanged) trial_.apply(prefs_, reset);
    emit optionsChanged();
    system_.reload();
    return true;
}

bool Controller::setOption(const QString &key, int value) {
    auto prefs = prefs_;
    if (key == "privateMode") prefs.privateMode = value;
    else if (key == "wubi") prefs.wubi = value;
    else if (key == "vertical") prefs.vertical = value;
    else if (key == "nativePanel") prefs.nativePanel = value;
    else if (key == "style" && value >= 0 && value < int(looks::materials.size())) prefs.setStyle(value);
    else if (key == "accent" && value >= 0 && value < int(looks::accents.size())) prefs.setAccent(value);
    else if (key == "rememberAccent" && (value == 0 || value == 1)) prefs.setRememberAccent(value);
    else if (key == "quiet") prefs.quiet = value;
    else if (key == "reduceTransparency") prefs.reduceTransparency = value;
    else if (key == "theme" && value >= 0 && value <= 2) prefs.theme = value;
    else if (key == "fontSize" && value >= 10 && value <= 22) prefs.fontSize = value;
    else if (key == "onSwitch" || key == "onClose" || key == "undoPick") {
        const int result = key == "undoPick" ? prelude_undo_pick(nullptr, value)
            : prelude_composition_action(nullptr, key == "onClose" ? PRE_ON_CLOSE : PRE_ON_SWITCH, value);
        if (result < 0) return reject("未能保存输入偏好");
        emit optionsChanged();
        return true;
    } else {
        if (!valid_) return reject("设置文件不可用");
        if (prelude_option(nullptr,key.toUtf8().constData(),value)<0) {
            if (key.startsWith("cycle.")) return reject("请在快捷切换中保留至少一种输入法");
            if (key.startsWith("enable.")) return reject("请先下载语言包，并保留至少一种可用输入法");
            return reject("未能保存这项设置");
        }
        library_.reload();
        return true;
    }
    if (key == "privateMode") {
        const char *setting="private";
        const int old=prelude_option(nullptr,setting,-1);
        if (old<0 || prelude_option(nullptr,setting,value)<0) return reject("共享设置无法保存");
        if (save(prefs)) return true;
        prelude_option(nullptr,setting,old);
        return false;
    }
    return save(prefs);
}

bool Controller::setShortcut(const QString &key, const QString &word) {
    static const QRegularExpression code("^[a-z]{1,32}$");
    static const QRegularExpression control("[\\p{Cc}\\p{Zl}\\p{Zp}]");
    const auto keys = key.trimmed().toLower();
    const auto text = word.trimmed();
    if (!code.match(keys).hasMatch()) return reject("简码需要 1 至 32 个英文字母");
    if (text.isEmpty() || text.toUcs4().size() > 64 || text.contains(control))
        return reject("请输入最多 64 个字符的单行短语");
    auto prefs = prefs_;
    prefs.shortcuts[keys.toStdString()] = text.toStdString();
    if (prefs.shortcuts.size() > 1000) return reject("最多可保存 1000 条短语");
    return save(prefs);
}

bool Controller::removeShortcut(const QString &key) {
    auto prefs = prefs_;
    if (!prefs.shortcuts.erase(key.toStdString())) return false;
    return save(prefs);
}
} // namespace prelude
