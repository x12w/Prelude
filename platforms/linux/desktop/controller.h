#pragma once
#include "integration.h"
#include "library.h"
#include "trial.h"
#include <QFileSystemWatcher>
#include <QPointer>
#include <QTimer>
#include <QWindow>
#include <functional>

namespace prelude {
class Controller final : public QObject {
    Q_OBJECT
    Q_CLASSINFO("D-Bus Interface", "org.wenxian.Prelude.Window")
    Q_PROPERTY(QVariantMap options READ options NOTIFY optionsChanged)
    Q_PROPERTY(QVariantList methodIds READ methodIds CONSTANT)
    Q_PROPERTY(QStringList styles READ styles CONSTANT)
    Q_PROPERTY(QVariantList presetGroups READ presetGroups CONSTANT)
    Q_PROPERTY(QVariantList accents READ accents CONSTANT)
    Q_PROPERTY(QVariantMap terminalCatalog READ terminalCatalog CONSTANT)
    // The window draws its own title bar to match the pages. Tiling or
    // unusual window managers can ask for the system frame instead.
    Q_PROPERTY(bool systemFrame READ systemFrame CONSTANT)
    Q_PROPERTY(QVariantList shortcuts READ shortcuts NOTIFY optionsChanged)
    Q_PROPERTY(prelude::Library *library READ library CONSTANT)
    Q_PROPERTY(prelude::Trial *trial READ trial CONSTANT)
    Q_PROPERTY(prelude::Integration *system READ system CONSTANT)
public:
    Controller();
    QVariantMap options() const;
    QVariantList methodIds() const;
    Q_INVOKABLE QVariantList methods(int locale) const;
    Q_INVOKABLE QVariantList methodLimits(int mode, int locale) const;
    // Candidate colours of one style, from the catalogue the Ribbon paints with.
    Q_INVOKABLE QVariantMap swatch(int style, bool dark) const;
    QStringList styles() const;
    QVariantList presetGroups() const;
    QVariantList accents() const;
    bool systemFrame() const { return qEnvironmentVariableIntValue("PRELUDE_SYSTEM_FRAME") == 1; }
    QVariantList shortcuts() const;
    Library *library() { return &library_; }
    Trial *trial() { return &trial_; }
    Integration *system() { return &system_; }
    void setWindow(QWindow *window) { window_ = window; }

    Q_INVOKABLE int uiLocale(int setting) const;
    Q_INVOKABLE QString uiText(int locale, const QString &label) const;
    Q_INVOKABLE bool setOption(const QString &key, int value);
    QVariantMap terminalCatalog() const { return Library::terminal(true); }
    Q_INVOKABLE bool setTerminal(const QString &key, const QString &value);
    Q_INVOKABLE bool openTerminal();
    Q_INVOKABLE bool setShortcut(const QString &key, const QString &word);
    Q_INVOKABLE bool removeShortcut(const QString &key);

public slots:
    void Raise();

signals:
    void optionsChanged();
    void notice(QString message);

private:
    bool changeDesktop(const std::function<bool(Preferences &)> &edit, bool privacy = false);
    bool save(const Preferences &prefs);
    bool reject(const QString &message);
    // The terminal settings change the same files. Take over what they wrote
    // before the next change here, and show it in an open window.
    void sync();
    struct Stamp {
        QByteArray desktop, profile, terminal;
        bool operator==(const Stamp &) const = default;
    };
    Stamp stamp() const;
    void watch();
    QFileSystemWatcher watcher_;
    QTimer settle_;
    Stamp seen_;
    bool valid_ = true;
    Preferences prefs_;
    Trial trial_;
    Integration system_;
    Library library_;
    QPointer<QWindow> window_;
};
} // namespace prelude
