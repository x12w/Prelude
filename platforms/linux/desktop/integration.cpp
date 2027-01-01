#include "integration.h"
#include "kwin_notification.h"
#include "preferences.h"
#include <QDBusConnection>
#include <QDBusConnectionInterface>
#include <QDBusPendingCallWatcher>
#include <QDBusPendingReply>
#include <QDBusServiceWatcher>
#include <QDir>
#include <QFileInfo>
#include <QGuiApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QProcess>
#include <QSaveFile>
#include <QStandardPaths>

namespace prelude {
namespace {
const QString service = QStringLiteral("org.wenxian.Prelude.Service");
const QString compat = QStringLiteral("org.fcitx.Fcitx5");
const QString kwin = QStringLiteral("org.kde.KWin");
const QString packagedEntry = QStringLiteral(PRELUDE_ENTRY);
const QStringList key{"--file", "kwinrc", "--group", "Wayland", "--key", "InputMethod"};

// A Nix profile can move to a new store path on every update. Prefer its
// stable desktop link, but never select an unrelated file with the same ID.
QString installedEntry() {
    const QFileInfo current(packagedEntry);
    const auto canonical = current.canonicalFilePath();
    if (canonical.isEmpty()) return packagedEntry;
    const auto entries = QStandardPaths::locateAll(QStandardPaths::GenericDataLocation,
                                                   "applications/" + current.fileName());
    for (const auto &candidate : entries) {
        if (QFileInfo(candidate).canonicalFilePath() == canonical) return candidate;
    }
    return packagedEntry;
}

QString backupPath() {
    auto path = Preferences::path();
    if (path.empty()) return {};
    return QString::fromStdString((path.parent_path() / "previous-input-method.json").string());
}

QDBusMessage request(const QString &method) {
    auto msg = QDBusMessage::createMethodCall(service, "/controller", "org.fcitx.Fcitx.Controller1", method);
    msg.setAutoStartService(false);
    return msg;
}

struct Owners {
    QString prelude, framework;
    bool active() const { return !prelude.isEmpty() && prelude == framework; }
};

Owners owners() {
    auto *bus = QDBusConnection::sessionBus().interface();
    if (!bus) return {};
    // During a KWin handover both names may exist briefly on different
    // connections. Only the same owner can receive the editor's input.
    return {bus->serviceOwner(service).value(), bus->serviceOwner(compat).value()};
}

bool run(QProcess &p, const QString &program, const QStringList &args) {
    p.start(program, args);
    return p.waitForFinished(1500) && p.exitStatus() == QProcess::NormalExit && p.exitCode() == 0;
}
} // namespace

Integration::Integration(QObject *parent) : QObject(parent) {
    wayland_ = QGuiApplication::platformName().startsWith("wayland") ||
               qEnvironmentVariable("XDG_SESSION_TYPE") == "wayland";
    auto *watch = new QDBusServiceWatcher(service, QDBusConnection::sessionBus(),
                                          QDBusServiceWatcher::WatchForOwnerChange, this);
    watch->addWatchedService(compat);
    watch->addWatchedService(kwin);
    connect(watch, &QDBusServiceWatcher::serviceOwnerChanged, this, &Integration::refresh);
    connect(qGuiApp, &QGuiApplication::applicationStateChanged, this, [this](Qt::ApplicationState state) {
        if (state == Qt::ApplicationActive) refresh();
    });
    transition_.setInterval(250);
    connect(&transition_, &QTimer::timeout, this, &Integration::watchTransition);
    refresh();
}

bool Integration::registered(const QString &name) const {
    auto *bus = QDBusConnection::sessionBus().interface();
    return bus && bus->isServiceRegistered(name).value();
}

bool Integration::isOwnEntry(const QString &name) const {
    return QFileInfo(name).fileName() == QFileInfo(packagedEntry).fileName();
}

std::optional<QString> Integration::selected() const {
    QProcess proc;
    if (!run(proc, "kreadconfig6", key)) return {};
    return QString::fromUtf8(proc.readAllStandardOutput()).trimmed();
}

bool Integration::writeSelection(const QString &value) {
    auto args = key;
    args << "--notify";
    if (value.isEmpty()) args << "--delete";
    else args << "--" << value;
    QProcess proc;
    if (!run(proc, "kwriteconfig6", args) || selected() != value) return false;
    // As in prelude-session, the short-lived writer can lose its queued
    // signal at exit. KWin ignores duplicates for an unchanged command.
    QDBusConnection::sessionBus().send(inputMethodChanged());
    return true;
}

bool Integration::backup(const QString &value) {
    const auto path = backupPath();
    if (path.isEmpty() || !QDir().mkpath(QFileInfo(path).absolutePath())) return false;
    QSaveFile file(path);
    const auto data = QJsonDocument(QJsonObject{{"InputMethod", value}}).toJson();
    return file.open(QIODevice::WriteOnly) && file.write(data) == data.size() && file.commit();
}

std::optional<QString> Integration::previous() const {
    QFile file(backupPath());
    if (!file.open(QIODevice::ReadOnly) || file.size() > 16384) return {};
    auto value = QJsonDocument::fromJson(file.readAll()).object().value("InputMethod");
    if (!value.isString() || isOwnEntry(value.toString())) return {};
    return value.toString();
}

void Integration::refresh() {
    const auto currentOwners = owners();
    active_ = PRELUDE_STANDALONE && currentOwners.active();
    other_ = !active_ && !currentOwners.framework.isEmpty();
    kwin_ = PRELUDE_STANDALONE && wayland_ && registered(kwin) && !QStandardPaths::findExecutable("kwriteconfig6").isEmpty()
        && !QStandardPaths::findExecutable("kreadconfig6").isEmpty();
    auto current = kwin_ ? selected() : std::nullopt;
    kwin_ = kwin_ && current.has_value();
    chosen_ = kwin_ && isOwnEntry(*current);
    restorable_ = chosen_ && previous().has_value();
    if (!active_) {
        ++engineQuery_;
        fcitxPinyinDefault_ = false;
    }
    emit changed();
}

void Integration::checkHistoryEngine() {
    if (!active_) return;
    // With no editor focused CurrentInputMethod often says "keyboard-us".
    // Ask for the active group's default engine (second field) instead.
    // "pinyin" here is the Fcitx addon, not Prelude's internal scheme.
    const auto query = ++engineQuery_;
    auto msg = request("FullInputMethodGroupInfo");
    msg << QString{};
    auto pending = QDBusConnection::sessionBus().asyncCall(msg, 1500);
    auto *watcher = new QDBusPendingCallWatcher(pending, this);
    connect(watcher, &QDBusPendingCallWatcher::finished, this, [this, query](QDBusPendingCallWatcher *call) {
        call->deleteLater();
        if (query != engineQuery_) return;
        const auto reply = call->reply();
        const bool pinyin = reply.type() == QDBusMessage::ReplyMessage &&
                            reply.arguments().value(1).toString() == QStringLiteral("pinyin");
        if (fcitxPinyinDefault_ != pinyin) {
            fcitxPinyinDefault_ = pinyin;
            emit changed();
        }
    });
}

QVariantMap Integration::status() const {
    return {{"independent", false}, {"routes", QString()}, {"module", inputModule()}, {"standalone", bool(PRELUDE_STANDALONE)}, {"active", active_}, {"other", other_}, {"wayland", wayland_}, {"kwin", kwin_},
            {"fcitxPinyinDefault", fcitxPinyinDefault_}, {"selected", chosen_}, {"pending", transition_.isActive()}, {"restorable", restorable_},
            {"entry", installedEntry()}, {"platform", kwin_ ? "KDE Plasma · Wayland" : wayland_ ? "Wayland" : "X11"}};
}

void Integration::reload() {
    if (!active_) return;
    auto msg = request("ReloadAddonConfig");
    msg << QStringLiteral("prelude");
    auto *result = new QDBusPendingCallWatcher(QDBusConnection::sessionBus().asyncCall(msg, 3000), this);
    connect(result, &QDBusPendingCallWatcher::finished, this, [this](QDBusPendingCallWatcher *call) {
        QDBusPendingReply<> reply = *call;
        call->deleteLater();
        if (reply.isError()) emit notice("设置已保存，服务重新启动后生效");
    });
}

void Integration::switchService() {
    if (!PRELUDE_STANDALONE) return;
    if (transition_.isActive()) return;
    refresh();
    if (wayland_) {
        if (!kwin_) return emit notice("请在桌面设置中选择「闻弦输入法」");
        auto current = selected();
        if (!current || chosen_ != isOwnEntry(*current)) return emit notice("系统输入法已变化，请刷新后重试");
        switchingOn_ = !chosen_;
        old_ = *current;
        if (switchingOn_) {
            const auto entry = installedEntry();
            if (!QFileInfo(entry).isFile() || !QFileInfo(PRELUDE_SERVICE).isExecutable())
                return emit notice("找不到闻弦输入服务，请检查安装");
            if (!backup(old_)) return emit notice("无法备份原输入法，已取消切换");
            target_ = entry;
        } else {
            const auto restore = previous();
            if (!restore) return emit notice("请到系统设置的「虚拟键盘」选择其他输入法");
            target_ = *restore;
            if (QDir::isAbsolutePath(target_) && !QFileInfo(target_).isFile())
                return emit notice("原输入法入口已失效，请在系统设置中重新选择");
        }
        if (!writeSelection(target_)) return emit notice("KWin 未接受更改，请检查虚拟键盘设置");
    } else {
        switchingOn_ = !active_;
        if (other_) return emit notice("请先退出当前 Fcitx 5 服务，再启动闻弦");
        if (active_) {
            QDBusConnection::sessionBus().asyncCall(request("Exit"));
        } else if (!QProcess::startDetached(PRELUDE_SERVICE, {})) {
            return emit notice("启动失败，请检查闻弦输入服务");
        }
    }
    checks_ = 0;
    reverting_ = false;
    transition_.start();
    emit changed();
}

void Integration::watchTransition() {
    const auto currentOwners = owners();
    const bool running = currentOwners.active();
    const bool restoringFcitx = wayland_ && !switchingOn_ &&
        QFileInfo(reverting_ ? old_ : target_).fileName() == "org.fcitx.Fcitx5.desktop";
    const bool stopped = currentOwners.prelude.isEmpty() &&
                         (!restoringFcitx || !currentOwners.framework.isEmpty());
    if (switchingOn_ ? running : stopped) {
        if (wayland_ && selected() != (reverting_ ? old_ : target_))
            return finish("系统已选择其他输入法，已保留当前选择");
        finish(reverting_ ? "闻弦启动超时，已恢复原输入法设置"
                          : running ? "闻弦服务已启动" : wayland_ ? "已恢复原输入法设置" : "闻弦服务已停止");
        return;
    }
    if (++checks_ < 40) return;
    // Never undo a selection the user made elsewhere during startup.
    if (wayland_ && switchingOn_ && selected() == target_ && writeSelection(old_)) {
        reverting_ = true;
        switchingOn_ = false;
        checks_ = 0;
        return;
    }
    finish("未检测到切换完成，请检查系统输入法设置");
}

void Integration::finish(const QString &message) {
    transition_.stop();
    refresh();
    emit notice(message);
}
} // namespace prelude
