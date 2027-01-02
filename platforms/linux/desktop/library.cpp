#include "library.h"
#include "prelude_settings.hpp"
#include <QClipboard>
#include <QCoreApplication>
#include <QFile>
#include <QGuiApplication>
#include <QJsonDocument>
#include <QJsonObject>
#include <QSaveFile>
#include <memory>

namespace prelude {
namespace {
QString run(const QString &name, const QString &a = {}, const QString &b = {}, const QString &c = {}) {
    std::unique_ptr<char,decltype(&prelude_free_text)> value(
        prelude_command(nullptr, name.toUtf8().constData(), a.toUtf8().constData(), b.toUtf8().constData(),
                        c.toUtf8().constData()), prelude_free_text);
    return value ? (*value.get() ? QString::fromUtf8(value.get()) : QStringLiteral("")) : QString{};
}
QString channel() { return prelude_option(nullptr,"beta",-1) == 1 ? "beta" : "stable"; }
}
Library::Library(QObject *parent): QObject(parent) {
    connect(&download_, &QProcess::finished, this, [this](int code, QProcess::ExitStatus exit){
        end(exit == QProcess::NormalExit && code == 0);
    });
    connect(&download_, &QProcess::errorOccurred, this, [this](QProcess::ProcessError error){
        if (error == QProcess::FailedToStart) end(false);
    });
}

QVariantMap Library::terminal(bool catalog) {
    return QJsonDocument::fromJson(run(catalog ? "tui.catalog" : "tui.status").toUtf8()).object().toVariantMap();
}

bool Library::changeTerminal(const QString &key, const QString &value) {
    return !run("tui.set", key, value).isNull();
}

QVariantMap Library::settings() {
    QVariantMap values;
    DesktopSettings config;
    if (!config.reload()) return {};
    for (const auto &[key, value] : config.values) values.insert(QString::fromStdString(key), value);
    QVariantList ordered, available;
    for (int mode : config.ordered) ordered.append(mode);
    for (int mode : config.available) available.append(mode);
    values.insert("methodOrder", ordered);
    values.insert("availableMethods", available);
    return values;
}

// Match handles pin the same list as the page. Only visible delegates
// convert the borrowed UTF-8 fields to Qt strings.
struct EntryMatch {
    std::shared_ptr<EntryCatalog> catalog;
    size_t index;
};
QVariantMap Library::entryCatalog(const QString &name, const QString &id) const {
    auto catalog = std::make_shared<EntryCatalog>();
    bool ok = catalog->load(name.toUtf8().constData(), id.toStdString());
    const auto &info = catalog->summary();
    return {{"snapshot", QVariant::fromValue(catalog)}, {"readable", ok}, {"count", int(info.count)},
            {"version", info.version}, {"sample", QString::fromUtf8(info.sample)},
            {"approved", int(info.approved)}, {"trained", int(info.trained)}, {"trainedAt", qulonglong(info.trained_at)}};
}

QVariantList Library::filterEntries(const QVariant &snapshot, const QString &text, const QString &mode, int kind) const {
    const auto catalog = snapshot.value<std::shared_ptr<EntryCatalog>>();
    QVariantList rows;
    if (catalog) {
        const auto indices = catalog->filter(text.toStdString(), mode.toUtf8().constData(), kind);
        rows.reserve(indices.size());
        for (auto i : indices) rows.append(QVariant::fromValue(EntryMatch{catalog, i}));
    }
    return rows;
}

QVariantMap Library::entry(const QVariant &match) const {
    const auto item = match.value<EntryMatch>();
    if (!item.catalog) return {};
    const auto r = item.catalog->at(item.index);
    return {{"mode", QString::fromUtf8(r.mode)}, {"code", QString::fromUtf8(r.code)},
            {"text", QString::fromUtf8(r.text)}, {"note", QString::fromUtf8(r.note)},
            {"label", QString::fromUtf8(r.label)}, {"last", qulonglong(r.last)},
            {"count", r.count}, {"approved", bool(r.approved)}};
}

QVariantMap Library::packCatalog(const QString &family, const QString &languageGroup) const {
    // QML keeps the snapshot for the lifetime of this page revision. Queries
    // never observe another page's channel, even while an update completes.
    auto catalog = std::make_shared<PackCatalog>();
    const bool ok = catalog->load(family.toStdString(), channel().toStdString(), languageGroup.toStdString());
    QStringList groups;
    for (const auto &p : catalog->entries()) {
        const auto name = QString::fromStdString(p.group);
        if (!groups.contains(name)) groups.append(name);
    }
    return {{"snapshot", QVariant::fromValue(catalog)}, {"readable", ok},
            {"count", int(catalog->entries().size())}, {"groups", groups}};
}
QVariantList Library::filterPacks(const QVariant &snapshot, const QString &text, int language,
                                  const QString &group, int scope) const {
    const auto catalog = snapshot.value<std::shared_ptr<PackCatalog>>();
    QVariantList matches;
    if (!catalog) return matches;
    for (size_t i : catalog->filter(text.toStdString(), language, group.toStdString(), scope)) {
        const auto &p = catalog->entries()[i];
        matches.push_back(QVariantMap{
            {"key", QString::fromStdString(p.key)}, {"title", QString::fromStdString(p.title)},
            {"description", QString::fromStdString(p.description)}, {"locale", QString::fromStdString(p.locale)},
            {"group", QString::fromStdString(p.group)}, {"version", qulonglong(p.local)},
            {"remote", p.remote}, {"count", p.count}, {"kib", p.kib},
            {"enabled", p.enabled}, {"available", p.available}, {"newer", p.newer}});
    }
    return matches;
}

QVariantMap Library::english() const {
    const auto info = prelude_english_status(nullptr);
    return {{"current", info.current}, {"downloaded", bool(info.downloaded)}, {"damaged", bool(info.damaged)}};
}

QVariantMap Library::componentCatalog(const QString &preferred) const {
    const ExtensionCatalog catalog("prediction", preferred.toStdString());
    QVariantList parts;
    for (const auto &p : catalog.entries)
        parts << QVariantMap{{"key", QString::fromStdString(p.key)}, {"title", QString::fromStdString(p.title)},
                             {"format", QString::fromStdString(p.format)}, {"digest", QString::fromStdString(p.digest)},
                             {"active", p.active}};
    return {{"parts", parts}, {"index", catalog.selected}, {"readable", catalog.readable},
            {"selectionDigest", QString::fromStdString(catalog.selectionDigest)}};
}

QVariantMap Library::styleCatalog() const {
    const ExtensionCatalog catalog("style");
    QVariantList items;
    for (const auto &row : catalog.entries)
        items << QVariantMap{{"key", QString::fromStdString(row.key)}, {"title", QString::fromStdString(row.title)},
                             {"version", row.version}};
    return {{"items", items}, {"index", catalog.selected}, {"damaged", !catalog.readable},
            {"examples", QUrl::fromLocalFile(QStringLiteral(PRELUDE_DATA_DIR "/extensions"))}};
}

void Library::installStyle(const QUrl &file) {
    if (!file.isLocalFile()) { emit notice("未更改样式，请检查文件类型、版本和存储空间。"); return; }
    start({"extension", "style", "install", file.toLocalFile()}, "正在验证本地资源…");
}

void Library::installComponent(const QString &key, const QUrl &file) {
    if (!file.isLocalFile()) { emit notice("切换失败，请检查资源和文件权限。"); return; }
    start({"prediction", "set", key, file.toLocalFile(), PRELUDE_DATA_DIR}, "正在验证本地资源…");
}

void Library::revertComponent(const QString &key) {
    start({"prediction", "unset", key, PRELUDE_DATA_DIR}, "正在恢复内置资源…");
}


void Library::installPrediction(const QUrl &directory) {
    if (!directory.isLocalFile() || directory.toLocalFile().isEmpty()) {
        emit notice("请选择本机文件夹");
        return;
    }
    start({"prediction", "install", directory.toLocalFile()}, "正在验证本地资源…");
}

void Library::restorePrediction() {
    start({"prediction", "restore"}, "正在恢复内置资源…");
}

void Library::reload() {
    ++revision_;
    emit changed();
}

bool Library::edit(const QString &op, const QString &a, const QString &b, const QString &c) {
    if (busy() && op.startsWith("packs.")) return false;
    if (run(op,a,b,c).isNull()) {
        if (op.startsWith("style.")) emit notice("未更改样式，请检查文件类型、版本和存储空间。");
        else if (op.startsWith("phrases.")) emit notice("无法保存，请检查输入方式、简码和短语");
        else if (op.startsWith("history.")) emit notice("请检查选词记录、学习开关和文件权限。");
        else emit notice("操作未完成，请保留至少一种可用输入法");
        return false;
    }
    reload();
    return true;
}

static QString readTsv(const QUrl &file, qint64 limit) {
    QFile in(file.toLocalFile());
    if (file.isLocalFile() && in.open(QIODevice::ReadOnly)) {
        const auto data = in.read(limit+1);
        if (data.size()<=limit && in.atEnd() && in.error()==QFileDevice::NoError &&
            !data.isEmpty() && !data.contains('\0') && data.isValidUtf8())
            return QString::fromUtf8(data);
    }
    return {};
}
QVariantMap Library::previewWords(const QUrl &file) {
    const WordPreview preview(readTsv(file,512<<10).toStdString());
    if (!preview) {
        emit notice("请检查词库格式、校验值和版本，最大 512 KB");
        return {};
    }
    return {{"version", preview.version}, {"count", preview.count},
            {"sample", QString::fromStdString(preview.sample)}, {"digest", QString::fromStdString(preview.digest)},
            {"approval", QString::fromStdString(preview.approval)}};
}
bool Library::transfer(const QString &name, bool exporting, const QUrl &file, const QString &approved) {
    if (!file.isLocalFile() || (name!="history" && name!="phrases" && name!="words")) return false;
    const auto path = file.toLocalFile();
    if (exporting) {
        const auto content = run(name+".list");
        QSaveFile out(path);
        const auto bytes = content.toUtf8();
        if (!content.isNull() && out.open(QIODevice::WriteOnly) &&
            out.setPermissions(QFileDevice::ReadOwner|QFileDevice::WriteOwner) &&
            out.write(bytes)==bytes.size() && out.commit()) {
            emit notice("已导出 UTF-8 表格");
            return true;
        }
        emit notice("导出失败，请检查目录权限");
    } else {
        const bool dictionary = name=="words";
        const auto content = readTsv(file,dictionary ? 512<<10 : 8<<20);
        if (!content.isEmpty() && !run(name+".import",content,approved).isNull()) {
            emit notice(dictionary ? "已载入个人词库" : "已合并并去重");
            reload();
            return true;
        }
        if (dictionary) {
            emit notice("词库已变化或无法读取，请重新选择文件");
            return false;
        }
        emit notice("导入失败。请检查 TSV 列和编码，文件最大 8 MB");
    }
    return false;
}

void Library::update(const QString &which, const QString &id, bool install) {
    if (busy() || (which!="english" && which!="languages" && which!="interests")) return;
    QStringList args{which, install ? "install" : "check"};
    if (install && which!="english") {
        if (id.isEmpty() || id.startsWith('-')) return;
        args.append(id);
    }
    args << "--channel" << channel();
    start(args, install ? "正在下载并验证签名…" : "正在检查可用资源…");
}

void Library::start(const QStringList &args, const QString &status) {
    if (busy()) return;
    status_ = status;
    running_ = true;
    emit statusChanged();
#ifdef PRELUDE_TEST_CLI
    download_.start(QStringLiteral(PRELUDE_TEST_CLI), args);
#else
    download_.start(QStringLiteral(PRELUDE_SETTINGS_CLI), args);
#endif
}

void Library::end(bool ok) {
    if (!running_) return;
    auto result=QString::fromUtf8(download_.readAllStandardOutput()).trimmed();
    const auto log=download_.readAllStandardError();
    running_ = false;
    if (!ok && download_.arguments().value(0) == "extension") {
        status_ = "未更改样式，请检查文件类型、版本和存储空间。";
        emit notice(status_);
    } else if (!ok && download_.arguments().value(0) == "prediction") status_ = "切换失败，请检查资源和文件权限。";
    else if (!ok) status_ = log.contains("404") ? "此频道暂未提供目录，请切换频道后重试" : "更新未完成，请检查网络、目录和版本";
    else if (result.startsWith("English")) status_=result.replace('\n'," · ");
    else status_="已核验并刷新本地资源";
    emit statusChanged();
    reload();
}
void Library::copy(const QString &text) {
    if (text.isEmpty()) return;
    QGuiApplication::clipboard()->setText(text);
    emit notice("已复制，可粘贴到当前应用");
}
} // namespace prelude
