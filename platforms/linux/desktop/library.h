#pragma once
#include <QObject>
#include <QProcess>
#include <QUrl>
#include <QVariantMap>

namespace prelude {
// The settings process is the only desktop component that can start an
// update. Nothing here runs in a Wayland, Fcitx or IBus key callback.
class Library final : public QObject {
    Q_OBJECT
    Q_PROPERTY(bool busy READ busy NOTIFY statusChanged)
    Q_PROPERTY(QString status READ status NOTIFY statusChanged)
    Q_PROPERTY(int revision READ revision NOTIFY changed)
public:
    explicit Library(QObject *parent = nullptr);
    static QVariantMap settings();
    bool busy() const { return running_; }
    QString status() const { return status_; }
    int revision() const { return revision_; }
    Q_INVOKABLE QVariantList rows(const QString &name) const;
    Q_INVOKABLE QVariantList terms(const QString &id) const;
    Q_INVOKABLE QStringList english() const;
    Q_INVOKABLE bool edit(const QString &op, const QString &a, const QString &b, const QString &c);
    Q_INVOKABLE QStringList personalWords() const;
    Q_INVOKABLE QStringList previewWords(const QUrl &file);
    Q_INVOKABLE bool transfer(const QString &name, bool exporting, const QUrl &file, const QString &approved);
    Q_INVOKABLE void update(const QString &which, const QString &id, bool install);
    Q_INVOKABLE void reload();
    Q_INVOKABLE void copy(const QString &text);
signals:
    void statusChanged();
    void changed();
    void notice(QString text);
private:
    void end(bool ok);
    QProcess download_;
    bool running_ = false;
    int revision_ = 1;
    QString status_;
};
} // namespace prelude
