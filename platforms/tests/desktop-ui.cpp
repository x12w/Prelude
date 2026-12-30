// Load the real QML with a private profile. Change the display language
// during composition, then lay out all ten pages at both ends of the rail.
#include "controller.h"
#include "ribbon_view.h"
#include <QGuiApplication>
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
    prelude::Controller model;
    qmlRegisterType<prelude::RibbonView>("Prelude", 1, 0, "RibbonView");
    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty("appModel", &model);
    engine.load(QUrl("qrc:/prelude/Main.qml"));
    CHECK(!engine.rootObjects().isEmpty());
    auto *window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
    CHECK(window);
    model.setWindow(window);
    auto *picker = window->findChild<QObject *>("displayLanguage");
    CHECK(picker);
    auto *variants = window->findChild<QQuickItem *>("historyVariants");
    auto *history = window->findChild<QQuickItem *>("historyShortcut");
    auto *personal = window->findChild<QQuickItem *>("personalPage");
    CHECK(variants && history && personal);
    CHECK(window->setProperty("section", 4));
    CHECK(!model.options()["learn"].toBool() && !variants->isVisible());
    CHECK(model.setOption("learn", 1));
    settle(window);
    CHECK(variants->isVisible() && model.options()["adaptive"].toBool());
    CHECK(model.setOption("adaptive", 0) && !model.options()["adaptive"].toBool());
    CHECK(model.setOption("adaptive", 1));
    CHECK(QMetaObject::invokeMethod(history, "clicked"));
    settle(window);
    CHECK(window->property("section").toInt() == 6 && personal->property("history").toBool());
    auto *library = model.library();
    CHECK(library->edit("history.import", "pinyin\tjiagou\t加购\t3\t1754000000\n", "", ""));
    CHECK(model.setOption("reviewOnly", 1) && model.setOption("trainDays", 7));
    settle(window);
    auto click = [&](const QString &id) {
        auto *action = named(window->contentItem(), id);
        CHECK(action && action->isEnabled());
        CHECK(QMetaObject::invokeMethod(action, "clicked"));
        settle(window);
    };
    auto state = [&]{ return library->rows("history").at(0).toStringList().at(5); };
    CHECK(state() == "0");
    CHECK(named(window->contentItem(),"trainDays")->property("currentIndex").toInt() == 2);
    CHECK(!named(window->contentItem(), "trainNow")->isEnabled());
    click("reviewEntry0");
    CHECK(state() == "1");
    click("trainNow");
    CHECK(state() == "2");
    click("reviewEntry0");
    CHECK(state() == "0");
    click("reviewEntry0");
    click("trainNow");
    CHECK(model.setOption("reviewOnly", 0));
    CHECK(window->setProperty("section", 0));
    const QString example = "nihao";
    for (auto ch : example) CHECK(model.trial()->key(ch.toUpper().unicode(), QString(ch), 0, false, false));
    const auto trial = model.trial()->view();
    CHECK(trial["composing"].toBool() && trial["words"].toStringList().contains("你好"));
    CHECK(model.trial()->key(Qt::Key_F9, {}, Qt::ControlModifier | Qt::ShiftModifier, false, false));
    CHECK(model.trial()->view()["methods"].toBool());
    CHECK(model.trial()->key(Qt::Key_Escape, {}, 0, false, false));
    CHECK(!model.trial()->view()["methods"].toBool());
    CHECK(model.trial()->view()["words"] == trial["words"]);
    const auto previousRevision = model.trial()->view()["revision"];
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
    CHECK(model.setOption("style", 0) && model.options()["accent"].toInt() == 1);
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
    click("style4");
    CHECK(named(window->contentItem(), "accent13") && model.options()["accent"].toInt() == 13);
    click("presetGroup0");
    CHECK(model.setOption("rememberAccent", 0) && model.setOption("style", 0));
    CHECK(model.options()["accent"].toInt() == 13 && model.setOption("accent", 0));
    CHECK(model.trial()->view()["revision"] == previousRevision && model.trial()->view()["words"] == trial["words"]);
    QSet<QString> issues;
    for (const auto size : {QSize(760, 580), QSize(960, 720)}) {
        window->resize(size);
        for (int locale = 0; locale < 9; ++locale) {
            CHECK(model.setOption("uiLanguage", locale));
            settle(window);
            CHECK(picker->property("currentIndex").toInt() == locale);
            CHECK(window->property("displayLanguage").toInt() == locale);
            for (int section = 0; section < 10; ++section) {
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
                if (qEnvironmentVariableIsSet("PRELUDE_TEST_SHOTS") && (locale == 6 || locale == 8 || ((section == 4 || section == 6) && locale <= 1)))
                    CHECK(window->grabWindow().save(QString("%1/qt-%2-%3-%4.png")
                        .arg(qEnvironmentVariable("PRELUDE_TEST_SHOTS")).arg(locale).arg(size.width()).arg(section)));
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
