#include "library.h"
#include "prelude_platform.h"
#include <QClipboard>
#include <QCoreApplication>
#include <QFile>
#include <QGuiApplication>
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

QVariantMap Library::settings() {
    QVariantMap values;
    for (const auto &line : run("settings").split('\n',Qt::SkipEmptyParts)) {
        const auto pair = line.split('\t');
        if (pair.size() == 2) values.insert(pair[0],pair[1].toInt());
    }
    return values;
}

QVariantList Library::rows(const QString &name) const {
    QString content;
    if (name == "languages" || name == "interests") content = run("packs.list",name,"",channel());
    else if (name == "history") content = run("history.review");
    else if (name == "training") content = run("history.status");
    else if (name == "phrases") content = run("phrases.list");
    QVariantList rows;
    for (const auto &line : content.split('\n',Qt::SkipEmptyParts)) rows.push_back(line.split('\t'));
    return rows;
}
QVariantList Library::terms(const QString &id) const {
    QVariantList rows;
    const auto content = id.isEmpty() ? run("words.terms") : run("packs.terms","interests",id);
    for (const auto &line : content.split('\n',Qt::SkipEmptyParts)) {
        const auto fields = line.split('\t');
        if (fields.size() == 4) rows.push_back(fields);
    }
    return rows;
}

QStringList Library::english() const { return run("english.status").split('\t'); }

void Library::reload() {
    ++revision_;
    emit changed();
}

bool Library::edit(const QString &op, const QString &a, const QString &b, const QString &c) {
    if (busy() && op.startsWith("packs.")) return false;
    if (run(op,a,b,c).isNull()) {
        if (op.startsWith("phrases.")) emit notice("无法保存，请检查输入方式、简码和短语");
        else if (op.startsWith("history.")) emit notice("请检查选词记录、学习开关和文件权限。");
        else emit notice("操作未完成，请保留至少一种可用输入法");
        return false;
    }
    reload();
    return true;
}

QStringList Library::personalWords() const {
    const auto content = run("words.status");
    if (content.isNull()) return {"-1"};
    return content.isEmpty() ? QStringList{} : content.split('\t');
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
QStringList Library::previewWords(const QUrl &file) {
    const auto preview = run("words.preview",readTsv(file,512<<10));
    if (preview.isEmpty()) {
        emit notice("请检查词库格式、校验值和版本，最大 512 KB");
        return {};
    }
    return preview.split('\t');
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
    status_ = install ? "正在下载并验证签名…" : "正在检查可用资源…";
    running_ = true;
    emit statusChanged();
    download_.start(QCoreApplication::applicationDirPath()+"/prelude-settings", args);
}

void Library::end(bool ok) {
    if (!running_) return;
    auto result=QString::fromUtf8(download_.readAllStandardOutput()).trimmed();
    const auto log=download_.readAllStandardError();
    running_ = false;
    if (!ok) status_ = log.contains("404") ? "此频道暂未提供目录，请切换频道后重试" : "更新未完成，请检查网络、目录和版本";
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
