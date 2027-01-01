#pragma once
#include <QObject>
#include <QTimer>
#include <QVariantMap>
#if PRELUDE_GLOBAL_HOST
#include <QProcess>
#else
#include <optional>
#endif

namespace prelude {

// Common settings API. The selected backend owns activation and detection.
class Integration final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap status READ status NOTIFY changed)
public:
    explicit Integration(QObject *parent = nullptr);
    QVariantMap status() const;
    static QString inputModule();
    void reload();
    Q_INVOKABLE void refresh();
    Q_INVOKABLE void checkHistoryEngine();
    Q_INVOKABLE void switchService();
#if PRELUDE_GLOBAL_HOST
    Q_INVOKABLE void useNativeGtk();
    Q_INVOKABLE void enableGnome();
#endif

signals:
    void changed();
    void notice(QString message);

private:
#if PRELUDE_GLOBAL_HOST
    void requestLogin(bool enable, QStringList options = {});
    bool canUseNativeGtk() const;
    bool canEnableGnome() const;
    QProcess session_;
    QString gtkProfile_;
    QString desktop_, platform_;
    QStringList routes_;
    bool wayland_ = false, enabled_ = false, managed_ = false, active_ = false;
    bool selected_ = false, switchingOn_ = false, nativeWayland_ = false;
    bool enablingGnome_ = false;
    int checks_ = 0;
    QTimer transition_;
#else
    void watchTransition();
    void finish(const QString &message);
    std::optional<QString> selected() const;
    std::optional<QString> previous() const;
    bool writeSelection(const QString &value);
    bool backup(const QString &value);
    bool registered(const QString &name) const;
    bool isOwnEntry(const QString &name) const;
    bool wayland_ = false;
    bool kwin_ = false;
    bool active_ = false;
    bool fcitxPinyinDefault_ = false;
    quint64 engineQuery_ = 0;
    bool other_ = false;
    bool chosen_ = false;
    bool restorable_ = false;
    bool switchingOn_ = false;
    bool reverting_ = false;
    int checks_ = 0;
    QTimer transition_;
    QString target_;
    QString old_;
#endif
};
} // namespace prelude
