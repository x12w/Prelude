#include "controller.h"
#include "prelude_settings.h"
#include "catalog.h"
#include "prelude_art.h"
#include <QColor>
#include <QDir>
#include <QFile>
#include <QLocale>
#include <QFileInfo>
#include <QRegularExpression>
#include <QProcess>
#include <QSaveFile>
#include <sys/file.h>
#include <sys/stat.h>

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
    settle_.setSingleShot(true);
    settle_.setInterval(120);
    connect(&watcher_, &QFileSystemWatcher::directoryChanged, &settle_, qOverload<>(&QTimer::start));
    connect(&settle_, &QTimer::timeout, this, &Controller::sync);
    seen_ = stamp();
    watch();
}

static QStringList settingsFiles() {
    const auto look = QString::fromStdString(Preferences::path().string());
    auto data = qEnvironmentVariable("XDG_DATA_HOME");
    if (!QDir::isAbsolutePath(data)) data = QDir::homePath() + "/.local/share";
    data += "/prelude/";
    return {look, data + "desktop-v1.json", data + "phrases-v1.tsv",
            data + "keyboard-style.v1", data + "personal-words-v1.tsv", data + "packages-v1.json",
            QFileInfo(look).dir().filePath("tui.json")};
}

Controller::Stamp Controller::stamp() const {
    Stamp result;
    const auto paths = settingsFiles();
    for (const auto &path : paths) {
        // A replaced file may keep its size, and its time within a tick.
        struct stat file {};
        if (::stat(QFile::encodeName(path).constData(), &file) != 0) file = {};
        auto &bytes = path == paths.first() ? result.desktop :
                      path == paths.last() ? result.terminal : result.profile;
        for (const qint64 part : {qint64(file.st_ino), qint64(file.st_size), qint64(file.st_mtim.tv_sec), qint64(file.st_mtim.tv_nsec)})
            bytes += QByteArray::number(part) + ' ';
    }
    return result;
}

// Every writer replaces the whole file, so watch the directories.
void Controller::watch() {
    QStringList wanted;
    for (const auto &path : settingsFiles()) {
        // On a clean installation the terminal may create the profile first.
        // Follow its parent only until the missing directory appears.
        auto dir = QFileInfo(path).absoluteDir();
        while (!dir.exists() && !dir.isRoot()) dir = QFileInfo(dir.absolutePath()).absoluteDir();
        if (!dir.isRoot() && !wanted.contains(dir.absolutePath())) wanted << dir.absolutePath();
    }
    const auto watching = watcher_.directories();
    for (const auto &dir : wanted)
        if (!watching.contains(dir)) watcher_.addPath(dir);
    for (const auto &dir : watching)
        if (!wanted.contains(dir)) watcher_.removePath(dir);
}

void Controller::sync() {
    watch();
    const auto now = stamp();
    if (now == seen_) return;
    const bool profileChanged = now.profile != seen_.profile;
    const bool terminalOnly = !profileChanged && now.desktop == seen_.desktop;
    seen_ = now;
    if (terminalOnly) {
        // No change to the candidate engine or the desktop test editor.
        emit optionsChanged();
        return;
    }
    bool readable = false;
    auto latest = Preferences::load(&readable);
    const int privacy = prelude_option(nullptr, "private", -1);
    // Keep the last good state. The file itself is never replaced then.
    valid_ = readable && privacy >= 0;
    if (valid_) {
        latest.privateMode |= privacy != 0;
        const bool reset = latest.wubi != prefs_.wubi || latest.shortcuts != prefs_.shortcuts;
        const bool inputChanged = reset || latest.privateMode != prefs_.privateMode;
        prefs_ = latest;
        if (!profileChanged) {
            // A font or palette change must not refresh a live composition.
            if (inputChanged) trial_.apply(prefs_, reset);
            emit optionsChanged();
            system_.reload();
            return;
        }
        if (reset) trial_.apply(prefs_, true);
    }
    library_.reload();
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

QVariantList Controller::methodIds() const {
    QVariantList ids;
    for (const auto id : pre_desktop_modes) ids.append(id);
    return ids;
}

QVariantList Controller::methods(int locale) const {
    QVariantList rows;
    for (int id = PRE_PINYIN; id <= PRE_RUSSIAN; ++id) {
        const auto info = pre_mode_info(id);
        rows.append(QStringList{QString::fromUtf8(info.code), uiText(locale, QString::fromUtf8(info.title)),
                                QString::fromUtf8(info.example), uiText(locale, QString::fromUtf8(info.language))});
    }
    return rows;
}

QVariantList Controller::methodLimits(int mode, int locale) const {
    QVariantList rows;
    for (const auto &limit : pre_method_limits) {
        if (limit.pinyinOnly && mode != PRE_PINYIN) continue;
        rows.append(QStringList{QString::fromUtf8(limit.key), uiText(locale, QString::fromUtf8(limit.label))});
    }
    return rows;
}

QVariantMap Controller::options() const {
    QVariantMap result = {{"libraryRevision", library_.revision()}, {"valid", valid_}, {"privateMode", prefs_.privateMode},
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
    const auto terminal = Library::terminal();
    result["tui.valid"] = !terminal.isEmpty();
    for (auto it = terminal.constBegin(); it != terminal.constEnd(); ++it)
        result["tui." + it.key()] = it.value();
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

// The active style shows the chosen accent. Other built-in styles show
// the accent they would open with, so a tile never promises a colour the
// candidate window will not use.
QVariantMap Controller::swatch(int style, bool dark) const {
    if (style < 0 || style >= int(looks::materials.size())) return {};
    const auto &material = looks::materials[style];
    const auto &palette = dark ? material.dark : material.light;
    const PreArt art = pre_art(nullptr, nullptr, style, prefs_.accentForStyle(style), dark, prefs_.quiet);
    const auto rgb = [](unsigned value) { return QColor::fromRgb(value & 0xffffff); };
    return {{"base", rgb(palette.base)}, {"edge", rgb(palette.edge)}, {"ink", rgb(palette.ink)},
            {"muted", rgb(palette.muted)}, {"accent", rgb(art.accent)}, {"onAccent", rgb(palette.onAccent)},
            {"radius", material.radius}, {"focus", material.focus}};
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

bool Controller::changeDesktop(const std::function<bool(Preferences &)> &edit, bool privacy) {
    // Match local/settings.rs: one lock covers both the latest read and
    // atomic replacement. A busy terminal must never block the Qt event loop.
    auto path = Preferences::path();
    if (path.empty() || !QDir().mkpath(QString::fromStdString(path.parent_path().string())))
        return reject("无法打开设置目录");
    QFile lock(QString::fromStdString(path.replace_extension("lock").string()));
    if (!lock.open(QIODevice::ReadWrite, QFileDevice::ReadOwner | QFileDevice::WriteOwner))
        return reject("无法打开设置目录");
    if (flock(lock.handle(), LOCK_EX | LOCK_NB) != 0)
        return reject("其他窗口正在保存设置，请稍后重试。");
    sync();
    if (!valid_) return reject("设置文件无法读取，已保留原文件");
    auto prefs = prefs_;
    if (!edit(prefs)) return false;
    if (!privacy) return save(prefs);
    const int old = prelude_option(nullptr, "private", -1);
    if (old < 0 || prelude_option(nullptr, "private", prefs.privateMode) < 0)
        return reject("共享设置无法保存");
    if (save(prefs)) return true;
    prelude_option(nullptr, "private", old);
    return false;
}

bool Controller::save(const Preferences &prefs) {
    if (prefs == prefs_) return true;
    const auto path = QString::fromStdString(Preferences::path().string());
    const auto data = QByteArray::fromStdString(prefs.encode());
    if (prefs.rows().size() > 256 * 1024 || data.size() > 512 * 1024) return reject("短语总长度已达上限");
    QSaveFile file(path);
    if (!file.open(QIODevice::WriteOnly) || !file.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner)
        || file.write(data) != data.size() || !file.commit())
        return reject("保存失败，请检查设置目录的写入权限");
    seen_.desktop = stamp().desktop;
    watch();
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

bool Controller::setTerminal(const QString &key, const QString &value) {
    if (!Library::changeTerminal(key, value))
        return reject("无法保存终端设置，请检查 tui.json");
    sync();
    return true;
}

bool Controller::openTerminal() {
    // Use the CLI from this installation. Starting an emulator must not
    // block Qt, and the new terminal should outlive the settings window.
    return QProcess::startDetached(PRELUDE_GUI, {"tui", "open"}) ||
           reject("无法启动终端");
}

bool Controller::setOption(const QString &key, int value) {
    const auto change = [&](auto apply) {
        return changeDesktop([&](Preferences &p) { apply(p); return true; }, key == "privateMode");
    };
    if (value == 0 || value == 1) {
        if (key == "tui.enabled") return setTerminal("enabled", value ? "on" : "off");
        if (key == "privateMode") return change([=](auto &p) { p.privateMode = value; });
        if (key == "wubi") return change([=](auto &p) { p.wubi = value; });
        if (key == "vertical") return change([=](auto &p) { p.vertical = value; });
        if (key == "nativePanel") return change([=](auto &p) { p.nativePanel = value; });
        if (key == "rememberAccent") return change([=](auto &p) { p.setRememberAccent(value); });
        if (key == "quiet") return change([=](auto &p) { p.quiet = value; });
        if (key == "reduceTransparency") return change([=](auto &p) { p.reduceTransparency = value; });
    }
    if (key == "style" && value >= 0 && value < int(looks::materials.size()))
        return change([=](auto &p) { p.setStyle(value); });
    if (key == "accent" && value >= 0 && value < int(looks::accents.size()))
        return change([=](auto &p) { p.setAccent(value); });
    if (key == "theme" && value >= 0 && value <= 2) return change([=](auto &p) { p.theme = value; });
    if (key == "fontSize" && value >= 10 && value <= 22) return change([=](auto &p) { p.fontSize = value; });
    sync();
    if (key == "onSwitch" || key == "onClose" || key == "undoPick") {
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
        seen_.profile = stamp().profile;
        watch();
        library_.reload();
        return true;
    }
}

bool Controller::setShortcut(const QString &key, const QString &word) {
    static const QRegularExpression code("^[a-z]{1,32}$");
    static const QRegularExpression control("[\\p{Cc}\\p{Zl}\\p{Zp}]");
    const auto keys = key.trimmed().toLower();
    const auto text = word.trimmed();
    if (!code.match(keys).hasMatch()) return reject("简码需要 1 至 32 个英文字母");
    if (text.isEmpty() || text.toUcs4().size() > 64 || text.contains(control))
        return reject("请输入最多 64 个字符的单行短语");
    return changeDesktop([&](Preferences &p) {
        p.shortcuts[keys.toStdString()] = text.toStdString();
        return p.shortcuts.size() <= 1000 || reject("最多可保存 1000 条短语");
    });
}

bool Controller::removeShortcut(const QString &key) {
    return changeDesktop([&](Preferences &p) { return p.shortcuts.erase(key.toStdString()) != 0; });
}
} // namespace prelude
