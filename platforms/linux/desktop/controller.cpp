#include "controller.h"
#include "catalog.h"
#include <QColor>
#include <QDir>
#include <QFileInfo>
#include <QRegularExpression>
#include <QSaveFile>

namespace prelude {
Controller::Controller() : prefs_(Preferences::load(&valid_)) {
    connect(&system_, &Integration::notice, this, &Controller::notice);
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

QVariantMap Controller::options() const {
    return {{"valid", valid_}, {"autoNext", prefs_.autoNext}, {"privateMode", prefs_.privateMode},
            {"wubi", prefs_.wubi}, {"vertical", prefs_.vertical}, {"theme", prefs_.theme}, {"nativePanel", prefs_.nativePanel},
            {"style", prefs_.style}, {"accent", prefs_.accent}, {"reduceTransparency", prefs_.reduceTransparency},
            {"suggested", looks::materials[prefs_.style].suggested}, {"glass", looks::materials[prefs_.style].blur > 0},
            {"fontSize", prefs_.fontSize}, {"undoPick", prelude_undo_pick(nullptr, -1) != 0},
            {"onSwitch", prelude_composition_action(nullptr, PRE_ON_SWITCH, -1)},
            {"onClose", prelude_composition_action(nullptr, PRE_ON_CLOSE, -1)}};
}

QStringList Controller::styles() const {
    QStringList names;
    for (const auto &style : looks::materials) names << QString::fromUtf8(style.name.data());
    return names;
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
    const bool reset = prefs.wubi != prefs_.wubi || prefs.shortcuts != prefs_.shortcuts;
    const bool inputChanged = reset || prefs.privateMode != prefs_.privateMode || prefs.autoNext != prefs_.autoNext;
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
    if (key == "autoNext") prefs.autoNext = value;
    else if (key == "privateMode") prefs.privateMode = value;
    else if (key == "wubi") prefs.wubi = value;
    else if (key == "vertical") prefs.vertical = value;
    else if (key == "nativePanel") prefs.nativePanel = value;
    else if (key == "style" && value >= 0 && value < int(looks::materials.size())) prefs.style = value;
    else if (key == "accent" && value >= 0 && value < int(looks::accents.size())) prefs.accent = value;
    else if (key == "reduceTransparency") prefs.reduceTransparency = value;
    else if (key == "theme" && value >= 0 && value <= 2) prefs.theme = value;
    else if (key == "fontSize" && value >= 10 && value <= 22) prefs.fontSize = value;
    else if (key == "onSwitch" || key == "onClose" || key == "undoPick") {
        const int result = key == "undoPick" ? prelude_undo_pick(nullptr, value)
            : prelude_composition_action(nullptr, key == "onClose" ? PRE_ON_CLOSE : PRE_ON_SWITCH, value);
        if (result < 0) return reject("未能保存输入偏好");
        emit optionsChanged();
        return true;
    } else return false;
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
