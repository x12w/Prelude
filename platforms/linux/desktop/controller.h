#pragma once
#include "integration.h"
#include "library.h"
#include "trial.h"
#include <QPointer>
#include <QWindow>

namespace prelude {
class Controller final : public QObject {
    Q_OBJECT
    Q_CLASSINFO("D-Bus Interface", "org.wenxian.Prelude.Window")
    Q_PROPERTY(QVariantMap options READ options NOTIFY optionsChanged)
    Q_PROPERTY(QStringList styles READ styles CONSTANT)
    Q_PROPERTY(QVariantList presetGroups READ presetGroups CONSTANT)
    Q_PROPERTY(QVariantList accents READ accents CONSTANT)
    Q_PROPERTY(QVariantList shortcuts READ shortcuts NOTIFY optionsChanged)
    Q_PROPERTY(prelude::Library *library READ library CONSTANT)
    Q_PROPERTY(prelude::Trial *trial READ trial CONSTANT)
    Q_PROPERTY(prelude::Integration *system READ system CONSTANT)
public:
    Controller();
    QVariantMap options() const;
    QStringList styles() const;
    QVariantList presetGroups() const;
    QVariantList accents() const;
    QVariantList shortcuts() const;
    Library *library() { return &library_; }
    Trial *trial() { return &trial_; }
    Integration *system() { return &system_; }
    void setWindow(QWindow *window) { window_ = window; }

    Q_INVOKABLE int uiLocale(int setting) const;
    Q_INVOKABLE QString uiText(int locale, const QString &label) const;
    Q_INVOKABLE bool setOption(const QString &key, int value);
    Q_INVOKABLE bool setShortcut(const QString &key, const QString &word);
    Q_INVOKABLE bool removeShortcut(const QString &key);

public slots:
    void Raise();

signals:
    void optionsChanged();
    void notice(QString message);

private:
    bool save(const Preferences &prefs);
    bool reject(const QString &message);
    bool valid_ = true;
    Preferences prefs_;
    Trial trial_;
    Integration system_;
    Library library_;
    QPointer<QWindow> window_;
};
} // namespace prelude
