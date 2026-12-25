// Exercise a real QLineEdit using either the native Wayland text input protocol
// or the distribution's Fcitx Qt module. Only used by isolated desktop tests.
#include <QApplication>
#include <QDir>
#include <QInputMethodEvent>
#include <QLineEdit>
#include <QSaveFile>
#include <QTimer>
#include <QVBoxLayout>
#include <QWidget>

class TestEdit final : public QLineEdit {
public:
    QString marker;
    void inputMethodEvent(QInputMethodEvent *event) override {
        // Remember even a one-frame inline draft. QLineEdit::text() alone
        // cannot distinguish an inline composition from a panel-only one.
        if (!event->preeditString().isEmpty() && !QFile(marker).open(QIODevice::WriteOnly))
            qFatal("Cannot record preedit event");
        QLineEdit::inputMethodEvent(event);
    }
};

int main(int argc, char **argv) {
    QApplication app(argc, argv);
    if (argc != 2) return 2;
    const QString destination = QString::fromLocal8Bit(argv[1]);
    QWidget window;
    window.setWindowTitle("Prelude Qt test");
    QVBoxLayout layout(&window);
    TestEdit text;
    text.marker = destination + ".draft";
    QLineEdit password;
    password.setEchoMode(QLineEdit::Password);
    layout.addWidget(&text);
    layout.addWidget(&password);
    window.resize(700, 220);
    window.show();
    text.setFocus();
    QTimer snapshot;
    QObject::connect(&snapshot, &QTimer::timeout, [&] {
        QSaveFile file(destination);
        if (!file.open(QIODevice::WriteOnly)) return;
        file.write(text.text().toUtf8());
        file.write(password.text() == "nihao" ? "|direct" : "|");
        file.commit();
    });
    snapshot.start(50);
    QTimer::singleShot(45000, &app, &QApplication::quit);
    return app.exec();
}
