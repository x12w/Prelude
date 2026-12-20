// Exercise a real QLineEdit using either the native Wayland text input protocol
// or the distribution's Fcitx Qt module. Only used by isolated desktop tests.
#include <QApplication>
#include <QDir>
#include <QLineEdit>
#include <QSaveFile>
#include <QTimer>
#include <QVBoxLayout>
#include <QWidget>

int main(int argc, char **argv) {
    QApplication app(argc, argv);
    if (argc != 2) return 2;
    const QString destination = QString::fromLocal8Bit(argv[1]);
    QWidget window;
    window.setWindowTitle("Prelude Qt test");
    QVBoxLayout layout(&window);
    QLineEdit text, password;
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
