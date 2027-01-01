// File storage and the settings-window trial must work without a running
// input service or access to the user's desktop and application data.
#include "kwin_notification.h"
#include "preferences.h"
#include "trial.h"
#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QTemporaryDir>
#include <cstdio>
#include <cstdlib>

#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "FAILED %d: %s\n", __LINE__, #x); std::exit(1); } } while (0)

int main(int argc, char **argv) {
    QCoreApplication app(argc, argv);
    // Check the wire format without opening a D-Bus connection.
    const auto update = prelude::inputMethodChanged();
    CHECK(update.path() == "/kwinrc" && update.interface() == "org.kde.kconfig.notify");
    CHECK(update.member() == "ConfigChanged" && update.arguments().size() == 1);
    const auto group = update.arguments().constFirst();
    CHECK(QByteArray(QDBusMetaType::typeToSignature(group.metaType())) == "a{saay}");
    using Changes = QMap<QString, QByteArrayList>;
    const Changes expected{{"Wayland", {QByteArrayLiteral("InputMethod")}}};
    CHECK(group.value<Changes>() == expected);
    QTemporaryDir tmp;
    CHECK(tmp.isValid());
    qputenv("HOME", tmp.path().toUtf8());
    qputenv("XDG_DATA_HOME", (tmp.path() + "/data").toUtf8());
    qputenv("XDG_CONFIG_HOME", (tmp.path() + "/config").toUtf8());
    qputenv("XDG_CONFIG_DIRS", ("relative::" + tmp.path() + "/empty:" + tmp.path() + "/system").toUtf8());
    using prelude::Preferences;
    bool valid;
    CHECK(Preferences::load(&valid) == Preferences{} && valid);
    const auto path = QString::fromStdString(Preferences::path().string());
    CHECK(path == tmp.path() + "/config/prelude/desktop.json");
    CHECK(QDir().mkpath(tmp.path() + "/system/prelude"));
    QFile defaults(tmp.path() + "/system/prelude/desktop.json");
    CHECK(defaults.open(QIODevice::WriteOnly));
    CHECK(defaults.write(R"({"style":"grid","fontSize":18})") > 0);
    defaults.close();
    const auto system = Preferences::load(&valid);
    CHECK(valid && system.fontSize == 18 && system.encode().find("grid") != std::string::npos);
    CHECK(!QFile::exists(path));
    CHECK(QDir().mkpath(tmp.path() + "/config/prelude"));
    const auto write = [&](const std::string &bytes) {
        QFile file(path);
        CHECK(file.open(QIODevice::WriteOnly));
        CHECK(file.write(bytes.data(), bytes.size()) == qint64(bytes.size()));
    };
    for (const auto *bad : {"", "{", "[]", R"({"version":2})", R"({"theme":-1})",
                            R"({"privateMode":"on"})", R"({"fontSize":23})",
                            R"({"theme":4294967296})", R"({"fontSize":13.5})", R"({"version":1.5})",
                            R"({"style":"invalid"})", R"({"style":2})", R"({"accent":"#ff0000"})",
                            R"({"reduceTransparency":1})", R"({"rememberAccent":"on"})",
                            R"({"savedAccents":{"liquid":"typo"}})", R"({"savedAccents":{"typo":"ocean"}})",
                            R"({"shortcuts":{"A":"invalid"}})", R"({"shortcuts":{"x":"a\u0000b"}})"}) {
        write(bad);
        Preferences::load(&valid);
        CHECK(!valid);
    }
    write(std::string(512 * 1024 + 1, ' '));
    Preferences::load(&valid);
    CHECK(!valid);
    // An existing v1 profile (including private phrases) is upgraded only
    // after an edit. Changing material must never choose a new accent.
    write(R"({"version":1,"autoNext":true,"wubi":true,"vertical":true,"privateMode":true,"shortcuts":{"wx":"闻弦"}})");
    auto old = Preferences::load(&valid);
    CHECK(old.encode().find("autoNext")==std::string::npos);
    CHECK(valid && old.wubi && old.vertical && old.privateMode && old.shortcuts.at("wx") == "闻弦");
    CHECK(old.style == 0 && old.accent == 0 && !old.reduceTransparency && old.fontSize == 13);
    old.setAccent(6);
    old.setStyle(1);
    CHECK(!old.rememberAccent && old.accent == 6 && old.savedAccents.empty());
    old.reduceTransparency = true;
    write(old.encode());
    CHECK(Preferences::load(&valid) == old && valid);
    CHECK(old.encode().find("liquid") != std::string::npos && old.encode().find("amber") != std::string::npos);
    old.setRememberAccent(true);
    old.setStyle(11);
    CHECK(old.accent == 15);
    old.setAccent(4);
    old.setStyle(1);
    CHECK(old.accent == 6);
    write(old.encode());
    auto restored = Preferences::load(&valid);
    CHECK(valid && restored == old);
    restored.setStyle(11);
    CHECK(restored.accent == 4);
    restored.setRememberAccent(false);
    restored.setStyle(1);
    CHECK(restored.accent == 4);
    Preferences settings;
    settings.vertical = true;
    settings.theme = 2;
    settings.fontSize = 19;
    settings.nativePanel = false;
    settings.shortcuts["nh"] = "个人短语";
    write(settings.encode());
    CHECK(Preferences::load(&valid) == settings && valid);

    prelude::Trial trial;
    CHECK(trial.apply(settings, true));
    const auto type = [&](const QString &keys) {
        for (auto ch : keys) CHECK(trial.key(ch.toUpper().unicode(), QString(ch), 0, false, false));
    };
    type("nh");
    const auto previous = trial.view();
    CHECK(previous["words"].toStringList().value(0) == "个人短语");
    settings.style = 2;
    settings.accent = 1;
    settings.fontSize = 22;
    settings.vertical = false;
    CHECK(trial.apply(settings, false));
    CHECK(trial.view() == previous);
    settings.privateMode = true;
    CHECK(trial.apply(settings, false));
    type("nh");
    trial.choose(previous["revision"].toULongLong(), 0);
    CHECK(trial.view()["text"].toString().isEmpty());
    type(" ");
    CHECK(trial.view()["text"] == "你好" && trial.view()["words"].toStringList().isEmpty());
    trial.clear();
    settings.privateMode = false;
    CHECK(trial.apply(settings, false));
    type("rengong ");
    CHECK(trial.view()["words"].toStringList().isEmpty() && trial.view()["pages"].toInt() == 0);
    CHECK(!trial.view()["composing"].toBool());
    type("1 ");
    CHECK(trial.view()["text"] == "人工1 ");
    trial.clear();
    CHECK(trial.view()["text"].toString().isEmpty());
    CHECK(prelude_option(nullptr, "panelPreedit", 1) == 1);
    CHECK(trial.apply(settings, false));
    type("nihao");
    CHECK(trial.key(Qt::Key_Left, {}, 0, false, false));
    const auto panel = trial.view();
    CHECK(panel["panelOnly"].toBool() && panel["title"] == "nihao" && panel["caret"].toInt() == 4);
    CHECK(panel["left"] == "" && panel["right"] == "" && panel["text"] == "");
    CHECK(trial.key(Qt::Key_Return, {}, 0, false, false));
    CHECK(trial.view()["text"] == "nihao" && !trial.view()["panelOnly"].toBool());
}
