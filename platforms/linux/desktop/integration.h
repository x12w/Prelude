#pragma once
#include <QObject>
#include <QTimer>
#include <QVariantMap>
#include <optional>

namespace prelude {

// KWin owns the privileged Wayland input socket. Switching the desktop entry
// lets KWin hand the socket to its new child and retire the previous service.
class Integration final : public QObject {
    Q_OBJECT
    Q_PROPERTY(QVariantMap status READ status NOTIFY changed)
public:
    explicit Integration(QObject *parent = nullptr);
    QVariantMap status() const;
    void reload();
    Q_INVOKABLE void refresh();
    Q_INVOKABLE void switchService();

signals:
    void changed();
    void notice(QString message);

private:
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
    bool other_ = false;
    bool chosen_ = false;
    bool restorable_ = false;
    bool switchingOn_ = false;
    bool reverting_ = false;
    int checks_ = 0;
    QTimer transition_;
    QString target_;
    QString old_;
};
} // namespace prelude
