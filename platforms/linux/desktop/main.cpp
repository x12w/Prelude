#include "controller.h"
#include "ribbon_view.h"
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
    qmlRegisterType<prelude::RibbonView>("Prelude", 1, 0, "RibbonView");
    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty("appModel", &controller);
    engine.load(QUrl("qrc:/prelude/Main.qml"));
    if (engine.rootObjects().isEmpty()) return 1;
    controller.setWindow(qobject_cast<QWindow *>(engine.rootObjects().front()));
    return app.exec();
}
