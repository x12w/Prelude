#include "ribbon_view.h"
#include "prelude_platform.h"
#include "catalog.h"
#include <QPainter>
#include <QPainterPath>
#include <algorithm>
#include <cmath>

namespace prelude {
void RibbonView::setSceneData(const QVariantMap &data) {
    if (scene_ == data) return;
    scene_ = data;
    const auto options = data.value("options").toMap();
    const auto view = data.value("view").toMap();
    landscape_ = data.value("landscape").toBool();
    ribbon_.custom = prelude_keyboard_style(nullptr);
    ribbon_.dark = data.value("dark").toBool();
    ribbon_.quiet = options.value("quiet").toBool();
    ribbon_.style = std::clamp(options.value("style").toInt(), 0, int(looks::materials.size()) - 1);
    if (landscape_) {
        const int id = 2 * ribbon_.style + int(ribbon_.dark);
        if (id != backdropId_) {
            const auto name = ribbon_.style < 4 || ribbon_.style >= looks::builtin ?
                (ribbon_.dark ? "night" : "day") :
                QString::fromUtf8(looks::materials[ribbon_.style].id.data()) + (ribbon_.dark ? "-dark" : "-light");
            backdrop_ = QImage(":/prelude/theme/" + name + ".jpg");
            backdropId_ = id;
        }
    }
    ribbon_.accent = std::clamp(options.value("accent").toInt(), 0, int(looks::accents.size()) - 1);
    ribbon_.fontSize = std::clamp(options.value("fontSize").toInt(), 10, 22);
    ribbon_.vertical = options.value("vertical").toBool();
    ribbon_.translucent = !ribbon_.custom.enabled && looks::materials[ribbon_.style].blur && options.value("nativePanel").toBool() &&
        !options.value("reduceTransparency").toBool() && !options.value("privateMode").toBool();
    ribbon_.title = view.value("title").toString().toStdString();
    ribbon_.caret = view.value("caret", -1).toInt();
    ribbon_.page = view.value("page").toInt();
    ribbon_.pages = view.value("pages").toInt();
    ribbon_.selected = view.value("selected").toInt();
    ribbon_.items.clear();
    const bool numbered = view.value("numbered").toBool();
    const auto words = view.value("words").toStringList();
    for (int i = 0; i < words.size(); ++i)
        ribbon_.items.push_back({numbered ? std::to_string(i + 1) : "", words.at(i).toStdString()});
    layout();
    emit sceneChanged();
}

void RibbonView::geometryChange(const QRectF &now, const QRectF &before) {
    QQuickPaintedItem::geometryChange(now, before);
    if (now.width() != before.width()) layout();
}

void RibbonView::layout() {
    hover_ = pressed_ = Ribbon::None;
    QVariantList next;
    if (ribbon_.items.empty() && ribbon_.caret < 0) {
        recording_ = {};
        setImplicitSize(0, 0);
    } else {
        ribbon_.maxWidth = int(width()) - (landscape_ ? 40 : 0);
        recording_ = ribbon_.record();
        const int h = landscape_ ? std::max(166, ribbon_.height + 46) : ribbon_.height;
        origin_ = {landscape_ ? (int(width()) - ribbon_.width) / 2 : 0, (h - ribbon_.height) / 2};
        setImplicitSize(ribbon_.width, h);
        for (const auto &hit : ribbon_.hits) {
            const auto name = hit.index == Ribbon::Previous ? QStringLiteral("上一页")
                : hit.index == Ribbon::Next ? QStringLiteral("下一页")
                : QString::fromStdString(ribbon_.items[hit.index].text);
            next << QVariantMap{{"x", hit.x + origin_.x()}, {"y", hit.y + origin_.y()},
                                {"w", hit.width}, {"h", hit.height}, {"index", hit.index}, {"name", name}};
        }
    }
    if (targets_ != next) {
        targets_ = next;
        emit targetsChanged();
    }
    update();
}

void RibbonView::feedback(int index, bool hover, bool down) {
    const int before = hover_, wasPressed = pressed_;
    if (hover) hover_ = index;
    else if (hover_ == index) hover_ = Ribbon::None;
    if (down) pressed_ = index;
    else if (pressed_ == index) pressed_ = Ribbon::None;
    if (before == hover_ && wasPressed == pressed_) return;
    recording_ = ribbon_.record(hover_, pressed_);
    update();
}

// Only the bundled artwork is sampled. No desktop screenshot or application
// content is involved in previewing the two translucent materials.
void RibbonView::paintLandscape(QPainter *painter, const QRectF &panel) const {
    const auto &image = backdrop_;
    const auto &material = looks::materials[ribbon_.style];
    QPainterPath frame;
    frame.addRoundedRect(boundingRect(), 22, 22);
    painter->save();
    painter->setRenderHints(QPainter::Antialiasing | QPainter::SmoothPixmapTransform);
    painter->setClipPath(frame);
    painter->fillRect(boundingRect(), ribbon_.dark ? QColor(44, 55, 94) : QColor(212, 228, 243));
    if (!scene_.value("plain").toBool() && !image.isNull()) {
        const double scale = std::max(width() / image.width(), height() / image.height());
        const double w = width() / scale, h = height() / scale;
        const QRectF source((image.width() - w) * .5, (image.height() - h) * .27, w, h);
        painter->drawImage(boundingRect(), image, source);
        if (ribbon_.translucent) {
            QPainterPath blur;
            blur.addRoundedRect(panel, material.radius, material.radius);
            painter->save();
            painter->setClipPath(blur);
            const auto soft = image.scaledToWidth(int(width() * 1.7 / material.blur), Qt::SmoothTransformation);
            const auto ratio = double(soft.width()) / image.width();
            painter->drawImage(boundingRect(), soft, QRectF(source.topLeft() * ratio, source.size() * ratio));
            painter->restore();
        }
    }
    if (material.id != "contrast") {
        QPainterPath path;
        path.addRoundedRect(panel, material.radius, material.radius);
        painter->setClipPath(frame.subtracted(path));
        painter->setPen(Qt::NoPen);
        painter->setBrush(QColor(7, 17, 40, 9));
        for (int i = 1; i <= 10; ++i)
            painter->drawRoundedRect(panel.adjusted(-i, 4 - i, i, i + 4), material.radius + i, material.radius + i);
    }
    painter->restore();
}

void RibbonView::paint(QPainter *painter) {
    // A panel with only the raw spelling and caret is still visible.
    if (!recording_.surface || width() <= 0) return;
    // Qt Quick may scale the painter while the backing image reports DPR 1.
    // Rasterize at the combined pixel scale, keeping all hit boxes logical.
    const auto &transform = painter->deviceTransform();
    const auto scale = std::hypot(transform.m11(), transform.m12());
    if (!std::isfinite(scale) || scale <= 0) return;
    QImage pixels(std::ceil(ribbon_.width * scale), std::ceil(ribbon_.height * scale),
                  QImage::Format_ARGB32_Premultiplied);
    pixels.setDevicePixelRatio(scale);
    if (!recording_.paint(pixels.bits(), pixels.width(), pixels.height(), pixels.bytesPerLine(), scale)) return;
    if (landscape_) paintLandscape(painter, QRectF(origin_, QSizeF(ribbon_.width, ribbon_.height)));
    painter->drawImage(origin_, pixels);
}
} // namespace prelude
