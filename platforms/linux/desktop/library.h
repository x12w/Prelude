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
    static QVariantMap terminal(bool catalog = false);
    static bool changeTerminal(const QString &key, const QString &value);
    bool busy() const { return running_; }
    QString status() const { return status_; }
    int revision() const { return revision_; }
    Q_INVOKABLE QVariantMap entryCatalog(const QString &name, const QString &id) const;
    Q_INVOKABLE QVariantList filterEntries(const QVariant &snapshot, const QString &text,
                                           const QString &mode, int kind) const;
    Q_INVOKABLE QVariantMap entry(const QVariant &match) const;
    Q_INVOKABLE QVariantMap packCatalog(const QString &family, const QString &languageGroup) const;
    Q_INVOKABLE QVariantList filterPacks(const QVariant &snapshot, const QString &text, int language,
                                         const QString &group, int scope) const;
    Q_INVOKABLE QVariantMap english() const;
    Q_INVOKABLE QVariantMap componentCatalog(const QString &preferred) const;
    Q_INVOKABLE QVariantMap styleCatalog() const;
    Q_INVOKABLE void installStyle(const QUrl &file);
    Q_INVOKABLE void installComponent(const QString &key, const QUrl &file);
    Q_INVOKABLE void revertComponent(const QString &key);
    Q_INVOKABLE void installPrediction(const QUrl &directory);
    Q_INVOKABLE void restorePrediction();
    Q_INVOKABLE bool edit(const QString &op, const QString &a, const QString &b, const QString &c);
    Q_INVOKABLE QVariantMap previewWords(const QUrl &file);
    Q_INVOKABLE bool transfer(const QString &name, bool exporting, const QUrl &file, const QString &approved);
    Q_INVOKABLE void update(const QString &which, const QString &id, bool install);
    Q_INVOKABLE void reload();
    Q_INVOKABLE void copy(const QString &text);
signals:
    void statusChanged();
    void changed();
    void notice(QString text);
private:
    void start(const QStringList &args, const QString &status);
    void end(bool ok);
    QProcess download_;
    bool running_ = false;
    int revision_ = 1;
    QString status_;
};
} // namespace prelude
