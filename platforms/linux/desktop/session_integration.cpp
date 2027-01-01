#include "integration.h"
#include "../global/host.h"
#include <QFileInfo>
#include <QSettings>
#include <QGuiApplication>
#include <QStandardPaths>

namespace prelude {
namespace {
const QString program = QStringLiteral(PRELUDE_SESSION);
const QString loginEntry = QStringLiteral("autostart/org.wenxian.Prelude.Session.desktop");
const QString systemEntry = QStringLiteral("autostart/org.wenxian.Prelude.desktop");

bool selectedInKWin() {
    QProcess read;
    read.start(program, {"--kwin-selected"});
    return read.waitForFinished(1200) && read.exitStatus() == QProcess::NormalExit && read.exitCode() == 0;
}
bool privateGtk() {
    return qEnvironmentVariable("GTK_IM_MODULE") == "prelude-local" &&
           !qEnvironmentVariableIsEmpty("GTK_IM_MODULE_FILE");
}
} // namespace

// The executable and Qt both manage the same session. A successful command
// changes login settings. A live endpoint is reported separately, even when
// activation takes a new login or the compositor owns the process.
Integration::Integration(QObject *parent) : QObject(parent) {
    wayland_ = QGuiApplication::platformName().startsWith("wayland") ||
               qEnvironmentVariable("XDG_SESSION_TYPE") == "wayland";
    const auto names = qEnvironmentVariable("XDG_CURRENT_DESKTOP").split(':', Qt::SkipEmptyParts);
    desktop_ = names.contains("GNOME") ? "GNOME" : names.contains("KDE") ? "KDE Plasma" :
               names.isEmpty() ? QString() : names.last();
    platform_ = (desktop_.isEmpty() ? QString() : desktop_ + " · ") + (wayland_ ? "Wayland" : "X11");
    connect(qGuiApp, &QGuiApplication::applicationStateChanged, this, [this](Qt::ApplicationState state) {
        if (state == Qt::ApplicationActive) refresh();
    });
    session_.setStandardOutputFile(QProcess::nullDevice());
    session_.setStandardErrorFile(QProcess::nullDevice());
    transition_.setInterval(250);
    connect(&transition_, &QTimer::timeout, this, [this] {
        if (session_.state() != QProcess::NotRunning) return;
        refresh();
        if (session_.error() == QProcess::FailedToStart || session_.exitStatus() != QProcess::NormalExit ||
            session_.exitCode() != 0 || enabled_ != switchingOn_) {
            transition_.stop();
            if (enablingGnome_) emit notice("请确认 GNOME Shell 已识别并允许使用「Prelude Input Method」。");
            else emit notice("未检测到切换完成，请检查系统输入法设置");
        } else if (enablingGnome_ ? nativeWayland_ : active_ == switchingOn_) {
            transition_.stop();
        } else if (++checks_ >= 16) {
            transition_.stop();
            if (enablingGnome_) emit notice("Wayland 原生输入尚未接通，沙盒应用可能无法使用闻弦。");
        }
        emit changed();
    });
    refresh();
}

void Integration::refresh() {
    const auto flags = global::prelude_global_probe();
    active_ = flags & global::Local;
    nativeWayland_ = global::nativeWayland(flags);
    routes_.clear();
    if (flags & global::InputV1) routes_ << "Wayland v1";
    if (flags & global::InputV2) routes_ << "Wayland v2";
    if (flags & global::Xim) routes_ << "XIM";
    if (flags & global::Gnome) routes_ << "GNOME Shell";
    if (active_) routes_ << "Unix";
    selected_ = wayland_ && desktop_ == "KDE Plasma" && selectedInKWin();
    const auto dir = QStandardPaths::writableLocation(QStandardPaths::GenericConfigLocation);
    const QFileInfo link(dir + "/" + loginEntry);
    const auto system = QStandardPaths::locate(QStandardPaths::GenericConfigLocation, systemEntry);
    managed_ = !system.isEmpty() && !system.startsWith(dir + "/") &&
        QSettings(system, QSettings::IniFormat).value("Desktop Entry/X-Prelude-Backend") == "global";
    const bool automatic = qEnvironmentVariable("PRELUDE_AUTO_LOGIN") == program &&
                           !QFileInfo::exists(dir + "/prelude/session-disabled");
    const QString target = link.symLinkTarget();
    const bool personal = link.isSymLink() && target.endsWith("/prelude/session/login.desktop");
    enabled_ = managed_ || automatic || personal;
    // The live environment may still be from the previous login. Offer
    // migration only for the matching pair of personal login links.
    gtkProfile_.clear();
    if (personal) {
        const auto folder = QFileInfo(target).absolutePath();
        const auto env = QFileInfo(dir + "/environment.d/85-prelude.conf").symLinkTarget();
        if (env == folder + "/env.conf") gtkProfile_ = "direct";
        if (env == folder + "/wayland.conf" || env == folder + "/plasma.conf") gtkProfile_ = "wayland";
    }
    emit changed();
}

QVariantMap Integration::status() const {
    static const QStringList manual{"sway", "Hyprland", "niri", "river", "labwc", "Wayfire"};
    return {{"module", inputModule()}, {"independent", true}, {"standalone", true}, {"active", active_},
            {"enabled", enabled_}, {"managed", managed_}, {"routes", routes_.join(" · ")},
            {"other", false}, {"fcitxPinyinDefault", false}, {"wayland", wayland_},
            {"nativeWayland", nativeWayland_}, {"gnome", desktop_ == "GNOME"},
            {"privateGtk", privateGtk()}, {"gtkProfile", gtkProfile_}, {"canUseNativeGtk", canUseNativeGtk()},
            {"canEnableGnome", canEnableGnome()},
            {"kwin", wayland_ && desktop_ == "KDE Plasma"}, {"selected", selected_},
            {"pending", transition_.isActive()}, {"platform", platform_}, {"entry", PRELUDE_ENTRY},
            {"manual", wayland_ && manual.contains(desktop_, Qt::CaseInsensitive)}};
}

bool Integration::canUseNativeGtk() const {
    return wayland_ && nativeWayland_ && !managed_ && gtkProfile_ == "direct" && privateGtk() &&
           (desktop_ != "KDE Plasma" || selected_);
}

void Integration::useNativeGtk() {
    refresh();
    if (canUseNativeGtk()) requestLogin(true, {"--wayland"});
}

bool Integration::canEnableGnome() const {
    return wayland_ && desktop_ == "GNOME" && !managed_ && !nativeWayland_ &&
           QFileInfo::exists(QFileInfo(QStringLiteral(PRELUDE_ENTRY)).absolutePath() +
                             "/../gnome-shell/extensions/prelude@wenxian.org/metadata.json") &&
           !QStandardPaths::findExecutable("gnome-extensions").isEmpty();
}

void Integration::enableGnome() {
    refresh();
    if (canEnableGnome()) requestLogin(true, {"--gnome"});
}

void Integration::switchService() {
    refresh();
    requestLogin(!enabled_);
}

void Integration::requestLogin(bool enable, QStringList options) {
    if (managed_ || transition_.isActive()) return;
    if (!QFileInfo(program).isExecutable()) return emit notice("找不到闻弦输入服务，请检查安装");
    switchingOn_ = enable;
    enablingGnome_ = options.contains("--gnome");
    checks_ = 0;
    options.prepend(enable ? "--enable" : "--disable");
    session_.start(program, options);
    transition_.start();
    emit changed();
}

// The local service reloads preferences on its next request and the
// engine handling history is always Prelude.
void Integration::reload() {}
void Integration::checkHistoryEngine() {}
} // namespace prelude
