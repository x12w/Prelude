// Load the real QML with a private profile. Change the display language
// during composition, then lay out every page at both ends of the rail.
#include "controller.h"
#include "settings_qml.h"
#include <QGuiApplication>
#include <QDir>
#include <QFile>
#include <QJsonDocument>
#include <QJsonObject>
#include <QPainter>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickItem>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QTemporaryDir>
#include <QThread>
#include <QElapsedTimer>
#include <QSet>
#include <cstdio>
#include <cstdlib>
#include <sys/file.h>

#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "FAILED %d: %s\n", __LINE__, #x); std::exit(1); } } while (0)

static void settle(QQuickWindow *window) {
    QElapsedTimer time;
    time.start();
    window->update();
    do {
        QCoreApplication::processEvents();
        QThread::msleep(1);
    } while (time.elapsed() < 23);
}

static int labels;
static bool overflow;
static void measure(QQuickItem *item, int section, int locale, int width, QSet<QString> &issues) {
    if (!item->isVisible() || item->opacity() == 0 || (item->clip() && item->width() < 1)) return;
    const auto text = item->property("text").toString();
    if (!text.isEmpty() && item->property("truncated").isValid()) {
        ++labels;
        const auto origin = item->mapToScene(QPointF());
        const bool outside = origin.x() < -1 || origin.x() + item->width() > width + 1;
        overflow |= outside;
        if (outside || item->property("truncated").toBool()) {
            const auto tag = QString::number(section) + " " + text;
            if (!issues.contains(tag)) {
                std::fprintf(stderr, "%s %d %d %d x%.0f w%.0f (%.0f) %s\n",
                    outside ? "outside" : "short", width, locale, section, origin.x(), item->width(),
                    item->implicitWidth(), qPrintable(text.left(60)));
                issues.insert(tag);
            }
        }
    }
    for (auto *child : item->childItems()) measure(child, section, locale, width, issues);
}

static QQuickItem *named(QQuickItem *item, const QString &id) {
    if (item->objectName() == id && item->isVisible()) return item;
    for (auto *child : item->childItems())
        if (auto *result = named(child, id)) return result;
    return nullptr;
}

// Qt Quick can encode the backing-store scale in the painter, the device
// or both. Every route should rasterize the same pixels as a real IM panel.
static void previewPixels() {
    prelude::RibbonView view;
    view.setWidth(580);
    for (const bool spellingOnly : {false, true}) {
        const QStringList words = spellingOnly ? QStringList{} : QStringList{"架构", "加购"};
        const int caret = spellingOnly ? 3 : -1;
        view.setSceneData({{"options", QVariantMap{{"fontSize", 13}}},
                           {"view", QVariantMap{{"title", "jiagou"}, {"pages", 1}, {"caret", caret},
                                                {"words", words}, {"numbered", true}}}});
        prelude::Ribbon reference;
        reference.title = "jiagou";
        reference.maxWidth = int(view.width());
        reference.caret = caret;
        for (int i = 0; i < words.size(); ++i)
            reference.items.push_back({std::to_string(i + 1), words[i].toStdString()});
        auto recording = reference.record();
        CHECK(view.implicitWidth() == reference.width && view.implicitHeight() == reference.height);
        const auto hits = view.targets();
        CHECK(hits.size() == words.size());
        for (const auto &entry : hits) {
            const auto hit = entry.toMap();
            const int x = hit["x"].toInt() + hit["w"].toInt() / 2;
            const int y = hit["y"].toInt() + hit["h"].toInt() / 2;
            CHECK(reference.hit(x, y) == hit["index"].toInt());
        }
        for (const qreal scale : {1., 1.25, 1.5, 1.75, 2.}) {
            QImage expected(qRound(reference.width * scale), qRound(reference.height * scale),
                            QImage::Format_ARGB32_Premultiplied);
            CHECK(recording.paint(expected.bits(), expected.width(), expected.height(), expected.bytesPerLine(), scale));
            CHECK(qAlpha(expected.pixel(expected.width() / 2, expected.height() / 2)) != 0);
            for (const qreal dpr : {1., scale, 2.}) {
                QImage painted(expected.size(), expected.format());
                painted.fill(Qt::transparent);
                painted.setDevicePixelRatio(dpr);
                QPainter painter(&painted);
                painter.scale(scale / dpr, scale / dpr);
                view.paint(&painter);
                painter.end();
                painted.setDevicePixelRatio(1);
                CHECK(painted == expected && view.targets() == hits);
            }
        }
    }
}

int main(int argc, char **argv) {
    QTemporaryDir tmp;
    CHECK(tmp.isValid());
    const auto home = tmp.path().toUtf8();
    qputenv("HOME", home);
    qputenv("XDG_DATA_HOME", home + "/data");
    qputenv("XDG_CONFIG_HOME", home + "/config");
    qputenv("XDG_CACHE_HOME", home + "/cache");
    qputenv("DBUS_SESSION_BUS_ADDRESS", "unix:path=" + home + "/no-bus");
    qputenv("QT_QPA_PLATFORM", "offscreen");
    qputenv("QT_QUICK_BACKEND", "software");
    QGuiApplication app(argc, argv);
    QQuickStyle::setStyle("Basic");
    previewPixels();
    CHECK(QDir().mkpath(tmp.filePath("config")));
    prelude::Controller model;
    // The terminal settings write the same files. An open window follows, and
    // its next change does not undo theirs.
    const auto external = [&](const QByteArray &text) {
        const auto path = tmp.path() + "/config/prelude/desktop.json";
        QFile next(path + ".new");
        CHECK(next.open(QIODevice::WriteOnly) && next.write(text) == text.size());
        next.close();
        CHECK(std::rename(qPrintable(path + ".new"), qPrintable(path)) == 0);
    };
    const auto awaitFontSize = [&](int size) {
        QElapsedTimer wait;
        wait.start();
        while (model.options()["fontSize"] != size && wait.elapsed() < 3000) {
            QCoreApplication::processEvents();
            QThread::msleep(5);
        }
        CHECK(model.options()["fontSize"] == size);
    };
    // Opening settings must not create a profile. Detect the first save
    // in a terminal even if prelude/ did not yet exist when the GUI opened.
    CHECK(!QFile::exists(tmp.filePath("config/prelude/desktop.json")));
    const bool terminal = !model.terminalCatalog().isEmpty();
    if (terminal) {
        const auto fileName = tmp.filePath("config/prelude/tui.json");
        CHECK(!QFile::exists(fileName) && !model.options()["tui.enabled"].toBool());
        CHECK(model.terminalCatalog()["style"].toList().size() == 16);
        CHECK(model.setOption("tui.enabled", 1));
        CHECK(model.setTerminal("preset", "nord"));
        CHECK(model.options()["tui.style"] == "bar");
        int changes = 0;
        auto link = QObject::connect(&model, &prelude::Controller::optionsChanged, [&] { ++changes; });
        QFile replacement(fileName + ".new");
        CHECK(replacement.open(QIODevice::WriteOnly));
        replacement.write(R"({"version":1,"style":"flat","layout":"list","enabled":false,"future":7})");
        replacement.close();
        CHECK(std::rename(qPrintable(fileName + ".new"), qPrintable(fileName)) == 0);
        QElapsedTimer timeout;
        timeout.start();
        while (changes == 0 && timeout.elapsed() < 2000) {
            QCoreApplication::processEvents();
            QThread::msleep(5);
        }
        QObject::disconnect(link);
        CHECK(changes > 0 && model.options()["tui.style"] == "flat" && !model.options()["tui.enabled"].toBool());
        CHECK(model.setTerminal("colors", "nord"));
        CHECK(!model.setTerminal("style", "missing"));
        QFile result(fileName);
        CHECK(result.open(QIODevice::ReadOnly));
        const auto values = QJsonDocument::fromJson(result.readAll()).object();
        CHECK(values["layout"] == "list" && values["style"] == "flat" && values["colors"] == "nord");
        CHECK(values["future"] == 7 && !values["enabled"].toBool());
    }
    CHECK(QDir().mkpath(tmp.filePath("config/prelude")));
    external(R"({"version":1,"fontSize":16})");
    awaitFontSize(16);
    CHECK(model.setOption("fontSize", 14));
    external(R"({"version":1,"fontSize":17,"shortcuts":{"wx":"word"},"later":{"a":true}})");
    CHECK(model.setOption("theme", 1));
    CHECK(model.options()["fontSize"] == 17 && model.shortcuts().size() == 1);
    const auto stored = [&] {
        QFile file(tmp.filePath("config/prelude/desktop.json"));
        CHECK(file.open(QIODevice::ReadOnly));
        return QJsonDocument::fromJson(file.readAll()).object();
    };
    CHECK(stored()["later"].toObject()["a"].toBool());
    // The TUI uses flock on desktop.lock. A concurrent save must never
    // wait on the UI thread or overwrite the other writer's changes.
    {
        QFile lock(tmp.filePath("config/prelude/desktop.lock"));
        CHECK(lock.open(QIODevice::ReadWrite) && flock(lock.handle(), LOCK_EX | LOCK_NB) == 0);
        CHECK(!model.setOption("fontSize", 20));
        CHECK(!model.setShortcut("hi", "hello"));
        CHECK(stored()["fontSize"].toInt() == 17 && model.options()["fontSize"] == 17);
    }
    external("{\"version\":1,\"fontSize\":18,\"theme\":2}");
    awaitFontSize(18);
    CHECK(model.options()["fontSize"] == 18 && model.options()["theme"] == 2);
    external("{\"fontSize\": ");
    CHECK(!model.setOption("theme", 1) && model.options()["fontSize"] == 18);
    external("{\"version\":1}");
    CHECK(model.setOption("theme", 1) && model.setOption("theme", 0));
    prelude::registerSettingsTypes();
    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty("appModel", &model);
    QElapsedTimer load;
    load.start();
    engine.load(QUrl("qrc:/prelude/Main.qml"));
    CHECK(!engine.rootObjects().isEmpty());
    auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
    CHECK(window);
    const auto elapsed=load.elapsed();
    std::printf("QML creation %lld ms, %lld initial visual items\n",
                static_cast<long long>(elapsed),
                static_cast<long long>(window->findChildren<QQuickItem *>().size()));
    model.setWindow(window);
    settle(window);
    CHECK(bool(window->flags() & Qt::FramelessWindowHint) == !model.systemFrame());
    for (auto *button : {"minimizeWindow", "maximizeWindow", "closeWindow"})
        CHECK(bool(named(window->contentItem(), button)) == !model.systemFrame());
    auto *picker = window->findChild<QObject *>("displayLanguage");
    CHECK(picker);
    CHECK(!window->findChild<QQuickItem *>("historyVariants"));
    CHECK(!window->findChild<QQuickItem *>("personalPage"));
    CHECK(!window->findChild<QObject *>("glossaryDialog"));
    CHECK(!window->findChild<QQuickItem *>("sample0"));
    CHECK(model.methodIds().size() == PRE_RUSSIAN - 1);
    for (const auto &id : model.methodIds()) {
        CHECK(id.toInt()!=PRE_ENGLISH && id.toInt()!=PRE_T9);
        auto code = model.methods(0)[id.toInt()].toStringList().first();
        CHECK(model.options().contains("enable."+code));
        const auto limits = model.methodLimits(id.toInt(), 0);
        CHECK(limits.size() == (id.toInt() == PRE_PINYIN ? 7 : 6));
        for (const auto &row : limits) {
            auto fields = row.toStringList();
            CHECK(fields.size() == 2 && !fields.last().isEmpty());
            CHECK(model.options().contains("skip."+code+"."+fields.first()));
        }
    }
    auto *shortcut = named(window->contentItem(),"predictionShortcut");
    CHECK(shortcut && QMetaObject::invokeMethod(shortcut,"clicked"));
    settle(window);
    CHECK(window->property("section").toInt()==4);
    auto *tabs = named(window->contentItem(),"predictionTabs");
    CHECK(tabs && QMetaObject::invokeMethod(tabs,"picked",Q_ARG(int,1)));
    settle(window);
    auto *variants = window->findChild<QQuickItem *>("historyVariants");
    auto *history = named(window->contentItem(),"historyShortcut");
    CHECK(variants && history && !window->findChild<QQuickItem *>("personalPage"));
    CHECK(!model.options()["learn"].toBool() && !variants->isVisible());
    CHECK(model.setOption("learn", 1));
    settle(window);
    CHECK(variants->isVisible() && model.options()["adaptive"].toBool());
    CHECK(model.setOption("adaptive", 0) && !model.options()["adaptive"].toBool());
    CHECK(model.setOption("adaptive", 1));
    CHECK(QMetaObject::invokeMethod(history, "clicked"));
    settle(window);
    auto *personal = named(window->contentItem(),"personalPage");
    CHECK(window->property("section").toInt() == 6 && personal && personal->property("history").toBool());
    auto *library = model.library();
    const auto english = library->english();
    CHECK(english["current"].toUInt() == 1 && !english["downloaded"].toBool() && !english["damaged"].toBool());
    // The IME writes confirmed selections in another process. Returning to
    // this page must update the snapshot without sending an addon reload.
    auto *recordSearch = named(window->contentItem(), "recordSearch");
    CHECK(recordSearch && recordSearch->setProperty("text", " JIA "));
    const auto pageCount = [&] { return personal->property("catalog").toMap()["count"].toInt(); };
    CHECK(pageCount() == 0 && named(window->contentItem(), "emptyEntries"));
    const int oldRevision = library->revision();
    {
        QQuickWindow editor;
        editor.show();
        editor.requestActivate();
        settle(window);
        CHECK(!window->isActive());
        prelude::Library writer;
        CHECK(writer.edit("history.import", "pinyin\tjiagou\t加购\t3\t1754000000\n", "", ""));
        window->requestActivate();
        settle(window);
        CHECK(window->isActive());
        CHECK(pageCount() == 1);
        CHECK(library->revision() == oldRevision && recordSearch->property("text") == " JIA ");
        CHECK(named(window->contentItem(), "reviewEntry0"));
    }
    CHECK(model.setOption("reviewOnly", 1) && model.setOption("trainDays", 7));
    settle(window);
    auto click = [&](const QString &id) {
        auto *action = named(window->contentItem(), id);
        CHECK(action && action->isEnabled());
        CHECK(QMetaObject::invokeMethod(action, "clicked"));
        settle(window);
    };
    auto currentRecord = [&]{
        const auto catalog = library->entryCatalog("history", {});
        const auto matches = library->filterEntries(catalog["snapshot"], " JIAGOU ", "pinyin", 0);
        CHECK(catalog["readable"].toBool() && matches.size() == 1);
        return library->entry(matches.first());
    };
    const auto counts = [&](int approved, int trained) {
        const auto summary = personal->property("historySummary").toString();
        CHECK(summary.contains("选词记录  1"));
        CHECK(summary.contains(QStringLiteral("待训练  %1").arg(approved - trained)));
        CHECK(summary.contains(QStringLiteral("已训练  %1").arg(trained)));
    };
    // An unreadable model must not turn existing selections into an
    // apparently empty history. A local refresh recovers after repair.
    QFile damaged(tmp.filePath("data/prelude/selection-model-v1.tsv"));
    CHECK(damaged.open(QIODevice::WriteOnly | QIODevice::NewOnly));
    CHECK(damaged.write("broken") == 6);
    damaged.close();
    const int beforeRefresh = library->revision();
    click("refreshEntries");
    CHECK(!personal->property("catalog").toMap()["readable"].toBool());
    CHECK(!named(window->contentItem(), "emptyEntries") && !named(window->contentItem(), "entryCounts"));
    CHECK(personal->property("historySummary").toString().contains("文件权限"));
    CHECK(damaged.remove());
    click("refreshEntries");
    CHECK(named(window->contentItem(), "entryCounts") && library->revision() == beforeRefresh);
    counts(0, 0);
    CHECK(!currentRecord()["approved"].toBool() && currentRecord()["text"] == "加购");
    CHECK(recordSearch->setProperty("text", "absent"));
    settle(window);
    CHECK(!named(window->contentItem(), "reviewEntry0") && named(window->contentItem(), "emptyEntries"));
    counts(0, 0);
    CHECK(recordSearch->setProperty("text", " JIA "));
    settle(window);
    CHECK(named(window->contentItem(),"trainDays")->property("currentIndex").toInt() == 2);
    CHECK(!named(window->contentItem(), "trainNow")->isEnabled());
    click("reviewEntry0");
    CHECK(currentRecord()["label"] == "待训练" && currentRecord()["approved"].toBool());
    counts(1, 0);
    click("trainNow");
    CHECK(currentRecord()["label"] == "已训练");
    counts(1, 1);
    click("reviewEntry0");
    CHECK(!currentRecord()["approved"].toBool() && currentRecord()["label"].toString().isEmpty());
    counts(0, 0);
    click("reviewEntry0");
    click("trainNow");
    CHECK(model.setOption("reviewOnly", 0));
    CHECK(window->setProperty("section", 4));
    CHECK(QMetaObject::invokeMethod(tabs, "picked", Q_ARG(int, 0)));
    settle(window);
    click("modelShortcut");
    CHECK(window->property("section").toInt() == 5 && window->property("packView").toString() == "models");
    CHECK(named(window->contentItem(),"importPrediction") && !named(window->contentItem(),"restorePrediction"));
    const auto selectionDigest = [&] {
        const auto model = library->componentCatalog(QString());
        CHECK(model["readable"].toBool());
        auto *components = named(window->contentItem(), "predictionComponents");
        const QString digest = model["selectionDigest"].toString();
        if (components) {
            CHECK(components->property("selectionDigest").toString() == digest);
            CHECK(components->property("bundled").toBool() == digest.isEmpty());
        }
        return digest;
    };
    auto finish = [&] {
        QElapsedTimer timer;
        timer.start();
        while (library->busy() && timer.elapsed()<30000) settle(window);
        CHECK(!library->busy());
        settle(window);
        return selectionDigest();
    };
    const auto capture = [window](const QString &name) {
        if (!qEnvironmentVariableIsSet("PRELUDE_TEST_SHOTS")) return;
        // Let the transient save notice fade before recording the controls.
        QElapsedTimer timer;
        timer.start();
        while (timer.elapsed() < 3600) settle(window);
        CHECK(window->grabWindow().save(qEnvironmentVariable("PRELUDE_TEST_SHOTS") + "/" + name + ".png"));
    };
    CHECK(named(window->contentItem(), "predictionComponents") && selectionDigest().isEmpty());
    library->installPrediction(QUrl::fromLocalFile(PRELUDE_DATA_DIR));
    CHECK(library->busy());
    auto installed = finish();
    CHECK(installed.size()==64 && named(window->contentItem(),"restorePrediction"));
    library->installPrediction(QUrl::fromLocalFile(tmp.path()));
    CHECK(finish() == installed);
    library->restorePrediction();
    CHECK(finish().isEmpty() && !named(window->contentItem(),"restorePrediction"));
    // An individual file uses the same worker as a full import. A
    // mismatched file must not change either the live or displayed choice.
    CHECK(named(window->contentItem(), "componentPicker") && named(window->contentItem(), "importComponent"));
    const auto source = QUrl::fromLocalFile(PRELUDE_DATA_DIR "/sentence.bin");
    library->installComponent("sentence", source);
    const auto replacement = finish();
    CHECK(replacement.size() == 64 && named(window->contentItem(), "revertComponent"));
    capture("component");
    library->installComponent("exact", source);
    CHECK(finish() == replacement);
    library->revertComponent("sentence");
    CHECK(finish().isEmpty() && !named(window->contentItem(), "revertComponent"));
    library->installComponent("exact", QUrl::fromLocalFile(PRELUDE_DATA_DIR "/exact-zh.bin"));
    const auto exact = finish();
    auto *parts = named(window->contentItem(), "componentPicker");
    CHECK(parts && exact.size() == 64 && named(window->contentItem(), "revertComponent"));
    const int current = parts->property("currentIndex").toInt();
    CHECK(current > 0 && parts->property("currentText").toString().contains("✓"));
    capture("component-exact");
    CHECK(QMetaObject::invokeMethod(parts, "activated", Q_ARG(int, 0)));
    settle(window);
    CHECK(parts->property("currentIndex").toInt() == 0 && !named(window->contentItem(), "revertComponent"));
    CHECK(QMetaObject::invokeMethod(parts, "activated", Q_ARG(int, current)));
    settle(window);
    CHECK(parts->property("currentIndex").toInt() == current && named(window->contentItem(), "revertComponent"));
    library->revertComponent("exact");
    CHECK(finish().isEmpty() && !named(window->contentItem(), "revertComponent"));
    // A missing receipt leaves a removable local row. The page must filter
    // its own snapshot even if another process changes the underlying index.
    QFile packs(tmp.filePath("data/prelude/packages-v1.json"));
    CHECK(packs.open(QIODevice::WriteOnly | QIODevice::NewOnly));
    const auto receipt = QByteArray(64, '0');
    const auto record = QByteArray(R"({"version":3,"channel":"stable","receipt":")") + receipt + R"("})";
    packs.write(QByteArray(R"({"version":1,"sources":{},"installed":{"interests:alpha":)") + record +
                R"(,"interests:beta":)" + record + R"(},"maximum":{},"revoked":{}})");
    packs.close();
    auto *resourceTabs = named(window->contentItem(), "resourceTabs");
    CHECK(resourceTabs && QMetaObject::invokeMethod(resourceTabs, "picked", Q_ARG(int, 1)));
    settle(window);
    const auto shows = [&](const char *key) { return named(window->contentItem(), QString("resourcePack-") + key); };
    CHECK(shows("alpha") && shows("beta"));
    CHECK(packs.remove());
    auto *search = named(window->contentItem(), "packSearch");
    auto *scope = named(window->contentItem(), "packScope");
    CHECK(search && scope && search->setProperty("text", " BET "));
    settle(window);
    CHECK(!shows("alpha") && shows("beta") && shows("beta")->property("key").toString() == "beta");
    CHECK(scope->setProperty("currentIndex", 2));
    settle(window);
    CHECK(!shows("alpha") && !shows("beta"));
    CHECK(scope->setProperty("currentIndex", 1));
    settle(window);
    CHECK(shows("beta"));
    library->reload();
    settle(window);
    CHECK(!shows("beta"));
    CHECK(window->setProperty("section", 2));
    settle(window);
    CHECK(named(window->contentItem(), "importStyle") && !named(window->contentItem(), "stylePicker"));
    QFile file(tmp.filePath("lagoon.tsv"));
    CHECK(file.open(QFile::WriteOnly));
    file.write("PreludeStyle1\tlagoon\t1\t海盐薄荷\n"
               "light\t#DBEEE9\t#FCFFFD\t#B9E0D6\t#123D3A\t#006A60\t#FFFFFF\n"
               "dark\t#102826\t#21413D\t#2D5650\t#E9FFF9\t#77E1CB\t#073B35\nshape\t13\t1\n");
    file.close();
    library->installStyle(QUrl::fromLocalFile(file.fileName()));
    finish();
    const auto styles = library->styleCatalog();
    CHECK(styles["index"] == 0 && styles["items"].toList().size() == 1);
    const auto mint = styles["items"].toList().first().toMap();
    CHECK(mint["key"] == "lagoon" && mint["version"] == 1 && mint["title"] == QStringLiteral("海盐薄荷"));
    auto *stylePicker = named(window->contentItem(), "stylePicker");
    CHECK(stylePicker && named(window->contentItem(), "removeStyle") && !named(window->contentItem(), "style0"));
    CHECK(stylePicker->property("currentIndex").toInt() == 1);
    CHECK(stylePicker->property("displayText") == mint["title"]);
    CHECK(stylePicker->property("currentText").toString().contains("lagoon"));
    capture("style");
    CHECK(QMetaObject::invokeMethod(stylePicker, "activated", Q_ARG(int, 0)));
    settle(window);
    CHECK(library->styleCatalog()["index"] == -1 && named(window->contentItem(), "style0"));
    CHECK(stylePicker->property("currentIndex").toInt() == 0);
    CHECK(stylePicker->property("displayText") == stylePicker->property("currentText"));
    CHECK(QMetaObject::invokeMethod(stylePicker, "activated", Q_ARG(int, 1)));
    settle(window);
    CHECK(library->styleCatalog()["index"] == 0 && stylePicker->property("displayText") == mint["title"]);
    CHECK(stylePicker->property("currentIndex").toInt() == 1);
    CHECK(library->edit("style.remove", "lagoon", "", ""));
    CHECK(window->setProperty("section", 5));
    settle(window);
    resourceTabs = named(window->contentItem(), "resourceTabs");
    CHECK(resourceTabs && QMetaObject::invokeMethod(resourceTabs, "picked", Q_ARG(int, 0)));
    CHECK(window->setProperty("section", 0));
    settle(window);
    auto *words = named(window->contentItem(),"wordsShortcut");
    CHECK(words && QMetaObject::invokeMethod(words,"clicked"));
    settle(window);
    CHECK(named(window->contentItem(),"personalPage")==personal && personal->property("vocabulary").toBool());
    // The picker must not point at the installed copy. Exercise the QML
    // preview and its delayed confirmation, including replacing the source.
    QFile wordsFile(tmp.filePath("selected.tsv"));
    const auto installedWords = tmp.filePath("data/prelude/personal-words-v1.tsv");
    const QByteArray wordData = "PreludeWords1\t1\t3\t9ccaeab9d0bba3bc08b37ca6a871c3a21253473793b00ec6636c69c2fc00f599\n"
                              "星河工坊\txing he gong fang\t95\n玉茵桦布\tyu yin hua bu\t85\n端云协同\tduan yun xie tong\t80\n";
    auto stageWords = [&](const QByteArray &bytes) {
        CHECK(wordsFile.open(QIODevice::WriteOnly | QIODevice::Truncate));
        CHECK(wordsFile.write(bytes) == bytes.size());
        wordsFile.close();
    };
    stageWords(wordData);
    const auto wordsUrl = QUrl::fromLocalFile(wordsFile.fileName());
    const auto preview = library->previewWords(wordsUrl);
    CHECK(preview["version"].toUInt() == 1 && preview["count"].toUInt() == 3);
    CHECK(preview["sample"] == "星河工坊、玉茵桦布、端云协同" && !preview["approval"].toString().isEmpty());
    CHECK(!library->transfer("words", false, wordsUrl, QStringLiteral("invalid")));
    auto *confirmation = window->findChild<QObject *>("confirmationDialog");
    auto *notice = window->findChild<QObject *>("noticeTimer");
    CHECK(confirmation && !QFile::exists(installedWords));
    CHECK(notice && notice->property("running").toBool());
    auto reviewWords = [&] {
        CHECK(QMetaObject::invokeMethod(personal, "confirmVocabulary", Q_ARG(QUrl, wordsUrl)));
        settle(window);
        CHECK(confirmation->property("visible").toBool() && !notice->property("running").toBool());
        const auto message = confirmation->property("message").toString();
        CHECK(message.contains("9ccaeab9d0bb") && message.contains(preview["sample"].toString()));
    };
    reviewWords();
    capture("word-import");
    CHECK(QMetaObject::invokeMethod(confirmation, "reject"));
    settle(window);
    CHECK(!QFile::exists(installedWords));
    reviewWords();
    stageWords(QByteArray(wordData).replace("\t1\t3\t", "\t2\t3\t"));
    CHECK(library->previewWords(wordsUrl)["version"].toUInt() == 2);
    CHECK(QMetaObject::invokeMethod(confirmation, "accept"));
    settle(window);
    CHECK(!QFile::exists(installedWords));
    stageWords(wordData);
    reviewWords();
    CHECK(QMetaObject::invokeMethod(confirmation, "accept"));
    settle(window);
    CHECK(QFile::exists(installedWords) && personal->property("loaded").toBool() && wordsFile.remove());
    CHECK(QMetaObject::invokeMethod(personal, "showPack", Q_ARG(QString, QString()), Q_ARG(QString, QStringLiteral("Test"))));
    settle(window);
    auto *glossary = window->findChild<QObject *>("glossaryDialog");
    CHECK(glossary && glossary->property("visible").toBool());
    auto *glossaryList = named(window->contentItem(), "glossaryResults");
    auto *glossarySearch = named(window->contentItem(), "glossarySearch");
    auto *glossaryKind = named(window->contentItem(), "glossaryKind");
    CHECK(glossaryList && glossarySearch && glossaryKind && glossaryList->property("count").toInt() == 3);
    CHECK(glossarySearch->setProperty("text", " YuYin "));
    settle(window);
    CHECK(glossaryList->property("count").toInt() == 1);
    CHECK(glossaryKind->setProperty("currentIndex", 2));
    settle(window);
    CHECK(!glossaryList->property("count").toInt());
    CHECK(QMetaObject::invokeMethod(glossary, "close"));
    settle(window);
    CHECK(!glossary->property("visible").toBool());
    auto *personalTabs = named(window->contentItem(), "personalTabs");
    CHECK(personalTabs && QMetaObject::invokeMethod(personalTabs, "picked", Q_ARG(int, 0)));
    settle(window);
    auto *draft = named(window->contentItem(), "phraseDraft");
    CHECK(draft && draft->setProperty("text", "draft"));
    click("navPage4");
    CHECK(library->edit("move", "pinyin", "down", ""));
    click("navPage6");
    CHECK(named(window->contentItem(),"phraseDraft") == draft && draft->property("text") == "draft");
    CHECK(personal->property("phraseMode").toInt() == PRE_PINYIN);
    CHECK(QMetaObject::invokeMethod(personalTabs, "picked", Q_ARG(int, 1)));
    settle(window);
    CHECK(personal->property("table").toString() == "history");
    auto openPersonalPrediction = [&] {
        click("navPage4");
        CHECK(QMetaObject::invokeMethod(tabs, "picked", Q_ARG(int, 1)));
        settle(window);
    };
    openPersonalPrediction();
    click("interestsShortcut");
    CHECK(window->property("section").toInt() == 5 && window->property("packView").toString() == "interests");
    openPersonalPrediction();
    click("phrasesShortcut");
    CHECK(window->property("section").toInt() == 6 && personal->property("table").toString() == "phrases");
    CHECK(named(window->contentItem(),"phraseDraft") == draft && draft->property("text") == "draft");
    auto *shortCode = named(window->contentItem(), "phraseCode");
    CHECK(shortCode && shortCode->setProperty("text", " WXsr "));
    CHECK(QMetaObject::invokeMethod(personal,"add"));
    settle(window);
    CHECK(draft->property("text").toString().isEmpty() && shortCode->property("text").toString().isEmpty());
    const auto phrases = library->entryCatalog("phrases", "");
    auto matches = library->filterEntries(phrases["snapshot"], "wxsr", "pinyin", 0);
    CHECK(matches.size() == 1);
    const auto saved = library->entry(matches.front());
    CHECK(saved["code"] == "wxsr" && saved["text"] == "draft");
    CHECK(library->edit("phrases.remove", "pinyin", "wxsr", "draft"));
    CHECK(library->edit("move", "pinyin", "up", ""));
    CHECK(window->setProperty("personalPrediction",false));
    click("navPage9");
    auto *pad = named(window->contentItem(), "inkPad");
    CHECK(pad && pad->isVisible());
    const int generation = pad->property("generation").toInt();
    model.trial()->recognize(generation, {9,45,1,88,42,0,52,6,1,49,91,0});
    QElapsedTimer inkWait;
    inkWait.start();
    while (!named(pad, "inkChoice0") && inkWait.elapsed() < 10000) settle(window);
    auto *firstInk = named(pad, "inkChoice0");
    CHECK(firstInk && firstInk->property("text") == "十");
    click("inkChoice0");
    CHECK(pad->property("output") == "十" && pad->property("generation").toInt() != generation);
    emit model.trial()->handwritten(generation, {QVariantMap{{"text", "迟"}, {"reading","chi"}}});
    settle(window);
    CHECK(!named(pad, "inkChoice0") && pad->property("output") == "十");
    click("navPage0");
    auto *trialInput = named(window->contentItem(), "trialInput");
    CHECK(trialInput && trialInput->hasActiveFocus());
    const QString example = "nihao";
    for (auto ch : example) CHECK(model.trial()->key(ch.toUpper().unicode(), QString(ch), 0, false, false));
    const auto trial = model.trial()->view();
    CHECK(trial["composing"].toBool() && trial["words"].toStringList().contains("你好"));
    click("navPage2");
    CHECK(named(window->contentItem(), "sample0"));
    click("navPage0");
    CHECK(trialInput->hasActiveFocus() && model.trial()->view()["words"] == trial["words"]);
    CHECK(model.trial()->key(Qt::Key_F9, {}, Qt::ControlModifier | Qt::ShiftModifier, false, false));
    CHECK(model.trial()->view()["methods"].toBool());
    CHECK(model.trial()->key(Qt::Key_Escape, {}, 0, false, false));
    CHECK(!model.trial()->view()["methods"].toBool());
    CHECK(model.trial()->view()["words"] == trial["words"]);
    const auto previousRevision = model.trial()->view()["revision"];
    int trialChanges = 0;
    auto observe = QObject::connect(model.trial(), &prelude::Trial::changed, [&] { ++trialChanges; });
    auto other = stored();
    const int externalFont = other["fontSize"].toInt() == 15 ? 16 : 15;
    other["fontSize"] = externalFont;
    external(QJsonDocument(other).toJson());
    awaitFontSize(externalFont);
    QObject::disconnect(observe);
    CHECK(trialChanges == 0 && model.trial()->view()["revision"] == previousRevision);
    CHECK(!model.options()["panelPreedit"].toBool());
    CHECK(model.setOption("panelPreedit", 1));
    settle(window);
    const auto panel = model.trial()->view();
    CHECK(model.options()["panelPreedit"].toBool() && panel["panelOnly"].toBool());
    CHECK(panel["title"] == example && panel["caret"].toInt() == example.size());
    CHECK(panel["left"].toString().isEmpty() && panel["right"].toString().isEmpty());
    CHECK(panel["revision"] == previousRevision && panel["words"] == trial["words"]);
    CHECK(model.setOption("panelPreedit", 0));
    CHECK(model.trial()->view()["left"].toString() == example);
    CHECK(model.setOption("accent", 1) && model.setOption("rememberAccent", 1));
    CHECK(model.setOption("style", 4) && model.options()["accent"].toInt() == 8);
    CHECK(model.setOption("accent", 13));
    const auto savedLight = model.swatch(4, false), savedDark = model.swatch(4, true);
    CHECK(model.setOption("style", 0) && model.options()["accent"].toInt() == 1);
    CHECK(model.swatch(4, false) == savedLight && model.swatch(4, true) == savedDark);
    CHECK(model.swatch(-1, true).isEmpty() && model.swatch(model.styles().size(), false).isEmpty());
    CHECK(model.setOption("style", 4) && model.options()["accent"].toInt() == 13);
    // Selecting a group only browses it. A preset has its own palette,
    // and switching back must restore the previous style's chosen swatch.
    CHECK(window->setProperty("section", 2));
    settle(window);
    const auto groups = model.presetGroups();
    CHECK(groups.size() == 12 && model.styles().size() == 92);
    int nextStyle = 12;
    for (int i = 0; i < groups.size(); ++i) {
        const auto group = groups.at(i).toMap();
        const int from = group["first"].toInt(), count = group["count"].toInt();
        CHECK(from == nextStyle && count > 0);
        const auto before = model.options()["style"].toInt();
        click("presetGroup" + QString::number(i));
        CHECK(model.options()["style"].toInt() == before);
        for (int j = from; j < from + count; ++j) {
            const auto id = "style" + QString::number(j);
            auto *button = named(window->contentItem(), id);
            CHECK(button && button->isEnabled() && button->width() > 0);
            CHECK(!button->property("text").toString().isEmpty());
        }
        nextStyle += count;
        click("style" + QString::number(nextStyle - 1));
        CHECK(model.options()["style"].toInt() == nextStyle - 1);
        CHECK(!named(window->contentItem(), "accent0"));
    }
    CHECK(nextStyle == model.styles().size());
    // Browsing chips must not disconnect the grid from a later style
    // selection made by a different settings client.
    click("presetGroup0");
    CHECK(model.setOption("style", nextStyle - 2));
    settle(window);
    CHECK(named(window->contentItem(), "style" + QString::number(nextStyle - 2)));
    click("style4");
    CHECK(named(window->contentItem(), "accent13") && model.options()["accent"].toInt() == 13);
    click("presetGroup0");
    CHECK(model.setOption("rememberAccent", 0) && model.setOption("style", 0));
    CHECK(model.options()["accent"].toInt() == 13 && model.setOption("accent", 0));
    CHECK(model.trial()->view()["revision"] == previousRevision && model.trial()->view()["words"] == trial["words"]);
    // Old notices should never cover the next locale. A long unbroken
    // message should wrap within the narrow content pane before the switch.
    window->resize(760, 580);
    CHECK(QMetaObject::invokeMethod(window, "flash", Q_ARG(QVariant, QVariant(QString(120, 'W')))));
    settle(window);
    auto *noticeText = window->findChild<QQuickItem *>("noticeText");
    CHECK(noticeText && noticeText->property("lineCount").toInt() > 1);
    CHECK(noticeText->mapToScene(QPointF()).x() + noticeText->width() < window->width());
    CHECK(notice->property("running").toBool());
    CHECK(model.setOption("uiLanguage", window->property("displayLanguage").toInt() ? 0 : 1));
    settle(window);
    CHECK(!notice->property("running").toBool());
    QSet<QString> issues;
    for (const auto size : {QSize(760, 580), QSize(960, 720)}) {
        window->resize(size);
        for (int locale = 0; locale < 9; ++locale) {
            CHECK(model.setOption("uiLanguage", locale));
            settle(window);
            CHECK(picker->property("currentIndex").toInt() == locale);
            CHECK(window->property("displayLanguage").toInt() == locale);
            for (int section = 0; section < (terminal ? 11 : 10); ++section) {
                CHECK(window->setProperty("section", section));
                settle(window);
                labels = 0;
                measure(window->contentItem(), section, locale, window->width(), issues);
                CHECK(labels > 12);
                if (section == 2) {
                    for (int i = 1; i < groups.size(); ++i) {
                        click("presetGroup" + QString::number(i));
                        measure(window->contentItem(), section, locale, window->width(), issues);
                    }
                    click("presetGroup0");
                }
                if (qEnvironmentVariableIsSet("PRELUDE_TEST_SHOTS") && (locale == 6 || locale == 8 || ((section == 4 || section == 6 || section == 10) && locale <= 1)))
                    CHECK(window->grabWindow().save(QString("%1/qt-%2-%3-%4.png")
                        .arg(qEnvironmentVariable("PRELUDE_TEST_SHOTS")).arg(locale).arg(size.width()).arg(section)));
                if (section == 4 || section == 5) {
                    for (int tab : {1, 2, 0}) {
                        // Change only the view, preserving the test composition.
                        if (section == 4) {
                            CHECK(window->setProperty("personalPrediction", tab == 1));
                            CHECK(window->setProperty("predictionMode", tab == 2 ? 0 : -1));
                        } else CHECK(QMetaObject::invokeMethod(resourceTabs, "picked", Q_ARG(int, tab)));
                        settle(window);
                        if (!tab) continue;
                        labels = 0;
                        measure(window->contentItem(), section, locale, window->width(), issues);
                        CHECK(labels > 12);
                        if (qEnvironmentVariableIsSet("PRELUDE_TEST_SHOTS") && (locale <= 1 || locale == 6 || locale == 8))
                            CHECK(window->grabWindow().save(QString("%1/qt-%2-%3-%4-%5.png")
                                .arg(qEnvironmentVariable("PRELUDE_TEST_SHOTS")).arg(locale).arg(size.width()).arg(section).arg(tab)));
                    }
                }
            }
            const auto current = model.trial()->view();
            for (const auto *key : {"mode", "composing", "left", "right", "words", "selected"})
                CHECK(trial[key] == current[key]);
            CHECK(previousRevision == current["revision"]);
        }
    }
    // Individual elision depends on system fonts. Geometry must still fit
    // the window on every supported locale, including the narrow layout.
    std::printf("%lld layout warnings\n", static_cast<long long>(issues.size()));
    CHECK(!overflow);
    const int greeting = trial["words"].toStringList().indexOf("你好");
    model.trial()->choose(previousRevision.toULongLong(), greeting);
    CHECK(model.trial()->view()["text"].toString() == "你好");
    return 0;
}
