#pragma once
#include "preferences.h"
#include <QObject>
#include <QThreadPool>
#include <QVariantMap>
#include <memory>
#include <xkbcommon/xkbcommon-keysyms.h>
#define XK(name) XKB_KEY_##name
#include "../keys.h"

namespace prelude {

// The trial belongs to the settings window. No synthetic keyboard events or
// service switch are necessary to exercise the real engine.
class Trial final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap view READ view NOTIFY changed)
public:
    explicit Trial(QObject *parent = nullptr);
    ~Trial() override;
    QVariantMap view() const;
    Q_INVOKABLE void recognize(int generation, const QVariantList &strokes);
    bool apply(const Preferences &prefs, bool resetScheme);
    Q_INVOKABLE bool key(int key, const QString &text, int modifiers, bool release, bool repeat);
    Q_INVOKABLE void choose(qulonglong revision, int index);
    Q_INVOKABLE void clear();
    Q_INVOKABLE QStringList expressions(const QString &query);
    Q_INVOKABLE void mode(int mode);
    Q_INVOKABLE void cancel();
    Q_INVOKABLE void page(bool forward);
signals:
    void changed();
    void handwritten(int generation, QStringList candidates);

private:
    void deliver();
    std::unique_ptr<PreludeResources, decltype(&prelude_unload)> data_;
    std::unique_ptr<PreludeSession, decltype(&prelude_destroy)> session_;
    LinuxKeys keys_;
    QString committed_;
    QThreadPool pen_;
};
} // namespace prelude
