#include "controller.h"
#include "integration.h"
#include <QJsonDocument>
#include <QJsonObject>
#include <cstdio>
#include "settings_qml.h"
#include <QDBusConnection>
#include <QDBusMessage>
#include <QGuiApplication>
#include <QIcon>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickStyle>
#include <sys/stat.h>

int main(int argc, char **argv) {
    umask(077);
    // KWin supplies this file descriptor to the service only.
    qunsetenv("WAYLAND_SOCKET");
    QGuiApplication app(argc, argv);
    if (app.arguments().contains("--check-input")) {
        // Do not take over the settings window, change KWin or start any IM.
        const auto state = prelude::Integration().status();
        const QJsonObject report{
            {"platform", app.platformName()},
            {"qtModule", state["module"].toString()},
            {"serviceActive", state["active"].toBool()},
            {"independent", state["independent"].toBool()},
            {"nativeWayland", state["nativeWayland"].toBool()},
            {"privateGtk", state["privateGtk"].toBool()},
            {"gtkProfile", state["gtkProfile"].toString()},
            {"canUseNativeGtk", state["canUseNativeGtk"].toBool()},
            {"canEnableGnome", state["canEnableGnome"].toBool()},
            {"loginEnabled", state["enabled"].toBool()},
            {"loginManaged", state["managed"].toBool()},
            {"routes", state["routes"].toString()},
            {"otherFramework", state["other"].toBool()},
            {"kwinSelected", state["selected"].toBool()},
        };
        std::puts(QJsonDocument(report).toJson(QJsonDocument::Compact).constData());
        return 0;
    }
    app.setApplicationName("Prelude");
    app.setApplicationDisplayName("闻弦");
    app.setDesktopFileName("org.wenxian.Prelude");
    app.setWindowIcon(QIcon(":/prelude/ic_launcher.png"));
    QQuickStyle::setStyle("Basic");
    auto bus = QDBusConnection::sessionBus();
    const QString name = "org.wenxian.Prelude";
    if (bus.isConnected() && !bus.registerService(name)) {
        auto msg = QDBusMessage::createMethodCall(name, "/Window", "org.wenxian.Prelude.Window", "Raise");
        if (bus.call(msg, QDBus::Block, 1000).type() == QDBusMessage::ReplyMessage) return 0;
    }
    prelude::Controller controller;
    bus.registerObject("/Window", &controller, QDBusConnection::ExportAllSlots);
    prelude::registerSettingsTypes();
    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty("appModel", &controller);
    engine.load(QUrl("qrc:/prelude/Main.qml"));
    if (engine.rootObjects().isEmpty()) return 1;
    controller.setWindow(qobject_cast<QWindow *>(engine.rootObjects().front()));
    return app.exec();
}
