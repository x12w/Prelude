#pragma once

#include "ribbon_view.h"
#include <QQmlApplicationEngine>

namespace prelude {
inline void registerSettingsTypes() {
    qmlRegisterType<RibbonView>("Prelude", 1, 0, "RibbonView");
    qmlRegisterSingletonType(QUrl("qrc:/prelude/SettingsStyle.qml"), "Prelude", 1, 0, "SettingsStyle");
}
}
