#pragma once
#include <QByteArrayList>
#include <QDBusMessage>
#include <QDBusMetaType>
#include <QMap>
#include <QVariant>

namespace prelude {

inline QDBusMessage inputMethodChanged() {
    // KConfigWatcher expects a{saay}. Qt needs the nested byte-array
    // list registered first, even if the map itself is registered.
    using Changes = QMap<QString, QByteArrayList>;
    qDBusRegisterMetaType<QByteArrayList>();
    qDBusRegisterMetaType<Changes>();
    auto message = QDBusMessage::createSignal("/kwinrc", "org.kde.kconfig.notify", "ConfigChanged");
    message << QVariant::fromValue(Changes{{"Wayland", {QByteArrayLiteral("InputMethod")}}});
    return message;
}

} // namespace prelude
