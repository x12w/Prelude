// Thin Qt platform input adapter. No bus, input framework or dictionary
// loader runs inside an editor.
#include "client.h"
#include "client/prelude-qt-popup.h"
#include <qpa/qplatforminputcontext.h>
#include <QtGui/private/qhighdpiscaling_p.h>
#include <qpa/qplatforminputcontextplugin_p.h>
#include <QGuiApplication>
#include <QInputMethodEvent>
#include <QKeyEvent>
#include <QMouseEvent>
#include <QPainter>
#include <QPalette>
#include <QPointer>
#include <QRasterWindow>
#include <QScreen>
#include <QScopedValueRollback>
#include <QTextCharFormat>
#include <QTimer>
#include <QWindow>
#include <algorithm>
#include <cmath>
#include <functional>
#include <utility>

namespace prelude::direct {
namespace {
QPoint mousePoint(const QMouseEvent *e) {
#if QT_VERSION < QT_VERSION_CHECK(6, 0, 0)
    return e->pos();
#else
    return e->position().toPoint();
#endif
}

class Popup final : public QRasterWindow {
    Client &client_;
    bool beside_ = false;
    bool wayland_ = QGuiApplication::platformName().startsWith("wayland");
    std::function<void(std::optional<Edit>)> deliver_;
public:
    explicit Popup(Client &client, std::function<void(std::optional<Edit>)> deliver)
        : client_(client), deliver_(std::move(deliver)) {
        setFlags(Qt::ToolTip | Qt::FramelessWindowHint | Qt::WindowDoesNotAcceptFocus |
                 Qt::NoDropShadowWindowHint);
        auto surface = format();
        surface.setAlphaBufferSize(8);
        setFormat(surface);
    }
    void present(QWindow *parent) {
        if (parent != transientParent()) {
            hide();
            setTransientParent(parent);
        }
        QRect cursor = QGuiApplication::inputMethod()->cursorRectangle().toAlignedRect();
        cursor.setWidth(std::max(1, cursor.width()));
        cursor.setHeight(std::max(1, cursor.height()));
        const QSize panel(client_.width(), client_.height());
        // Some Qt Wayland versions resize a tooltip's buffer while keeping
        // the old xdg_positioner. Re-anchor when a row is added or a list
        // starts opening beside the caret. Never remap on a redraw alone.
        const bool beside = wayland_ && qtPopup(this, parent, panel, cursor);
        if (wayland_ && isVisible() && (beside != beside_ ||
            reanchorPopup({width(), height()}, {panel.width(), panel.height()}, client_.indicator())))
            hide();
        beside_ = beside;
        resize(panel);
        const auto bounds = parent->screen()->availableGeometry();
        QPoint pos = parent->mapToGlobal(cursor.bottomLeft()) + QPoint(0, 1);
        if (wayland_) {
            // Also set the fallback position for Qt plugins that do not
            // consume the explicit anchor properties.
            if (beside) pos = parent->mapToGlobal(QPoint{cursor.right() + 1, cursor.center().y() - height() / 2});
            // xdg_positioner uses surface coordinates. The buffer scale is
            // already applied by the compositor (also at 125% and 150%).
            const QRect bounds(QPoint(), parent->size().expandedTo(QSize(1, 1)));
            cursor.moveLeft(std::clamp(cursor.left(), 0, bounds.right()));
            cursor.moveTop(std::clamp(cursor.top(), 0, bounds.bottom()));
            setProperty("_q_waylandPopupAnchorRect",
                        QHighDpi::toNativeLocalPosition(cursor.intersected(bounds), parent));
        } else {
            pos.setX(std::clamp(pos.x(), bounds.left(), std::max(bounds.left(), bounds.right() - width() + 1)));
            if (pos.y() + height() > bounds.bottom() + 1)
                pos.setY(std::max(bounds.top(), parent->mapToGlobal(cursor.topLeft()).y() - height()));
        }
        setPosition(pos);
        show();
        update();
    }
protected:
    void paintEvent(QPaintEvent *) override {
        const qreal scale = devicePixelRatio();
        QImage image(std::ceil(client_.width()*scale), std::ceil(client_.height()*scale),
                     QImage::Format_ARGB32_Premultiplied);
        image.setDevicePixelRatio(scale);
        if (!client_.paint(image.bits(), image.width(), image.height(), image.bytesPerLine(), scale)) return;
        QPainter paint(this);
        paint.setCompositionMode(QPainter::CompositionMode_Source);
        paint.drawImage(QPoint{}, image);
    }
    void mouseMoveEvent(QMouseEvent *e) override {
        const auto pt = mousePoint(e);
        if (client_.hover(pt.x(), pt.y())) update();
    }
    bool event(QEvent *e) override {
        if (e->type() == QEvent::Leave && client_.hover(-1, -1)) update();
        return QRasterWindow::event(e);
    }
    void mousePressEvent(QMouseEvent *e) override {
        const auto pt = mousePoint(e);
        if (e->button() == Qt::LeftButton) client_.press(pt.x(), pt.y());
    }
    void mouseReleaseEvent(QMouseEvent *e) override {
        const auto pt = mousePoint(e);
        if (e->button() == Qt::LeftButton) deliver_(client_.click(pt.x(), pt.y()));
    }
    void wheelEvent(QWheelEvent *e) override {
        if (e->angleDelta().y()) deliver_(client_.page(e->angleDelta().y() < 0));
    }
};

class Context final : public QPlatformInputContext {
    Client client_;
    QPointer<QObject> focus_;
    QPointer<QWindow> window_;
    std::unique_ptr<Popup> popup_;
    QTimer refresh_;
    QString draft_;
    int cursor_ = 0;
    bool editing_ = false;

    bool allowed() const {
        if (!focus_ || focus_ != QGuiApplication::focusObject() || !inputMethodAccepted()) return false;
        QInputMethodQueryEvent query(Qt::ImHints | Qt::ImEnabled);
        QCoreApplication::sendEvent(focus_, &query);
        const auto hints = Qt::InputMethodHints(query.value(Qt::ImHints).toUInt());
        return focus_ && query.value(Qt::ImEnabled).toBool() &&
               !(hints & (Qt::ImhHiddenText | Qt::ImhSensitiveData | Qt::ImhExclusiveInputMask));
    }

    void clear() {
        client_.reset();
        refresh_.stop();
        if (popup_) popup_->hide();
        draft_.clear();
        cursor_ = 0;
    }

    void display() {
        auto *window = QGuiApplication::focusWindow();
        if (!window || !window->screen() || !client_.layout(window->screen()->availableGeometry().width(),
                 QGuiApplication::palette().color(QPalette::Window).lightness() < 128)) {
            refresh_.stop();
            if (popup_) popup_->hide();
            return;
        }
        if (!popup_) {
            popup_ = std::make_unique<Popup>(client_, [this](auto edit) { apply(std::move(edit)); });
            watchQtPopup(popup_.get(), [this] {
                popup_->hide();
                if (allowed()) display();
            });
        }
        popup_->present(window);
        if (!refresh_.isActive()) refresh_.start();
    }

    bool apply(std::optional<Edit> edit) {
        if (!edit || !focus_) return false;
        if (!allowed()) { clear(); return false; }
        auto *target = focus_.data();
        const auto draft = QString::fromStdString(edit->preedit);
        int cursor = 0;
        for (int n = 0; n < edit->caret && cursor < draft.size(); ++n) {
            if (draft.at(cursor).isHighSurrogate()) ++cursor;
            ++cursor;
        }
        if (!edit->commit.empty() || draft != draft_ || cursor != cursor_) {
            draft_ = draft;
            cursor_ = cursor;
            QList<QInputMethodEvent::Attribute> attrs;
            if (!draft.isEmpty()) {
                QTextCharFormat format;
                format.setFontUnderline(true);
                attrs.append({QInputMethodEvent::TextFormat, 0, int(draft.size()), format});
                attrs.append({QInputMethodEvent::Cursor, cursor, 1, QVariant{}});
            }
            QInputMethodEvent event(draft, attrs);
            if (!edit->commit.empty()) event.setCommitString(QString::fromStdString(edit->commit));
            QScopedValueRollback<bool> guard(editing_, true);
            QCoreApplication::sendEvent(target, &event);
        }
        if (focus_ == target) display();
        return edit->handled;
    }

public:
    Context() {
        client_.onTerminalFocus([this](Edit edit) { apply(std::move(edit)); });
        refresh_.setInterval(160);
        connect(&refresh_, &QTimer::timeout, this, [this] {
            if (!allowed()) { clear(); return; }
            apply(client_.refresh());
        });
    }
    bool isValid() const override { return true; }
    bool hasCapability(Capability) const override { return false; }
    void setFocusObject(QObject *object) override {
        auto *window = object ? QGuiApplication::focusWindow() : nullptr;
        if (window_ != window) {
            if (window_) window_->removeEventFilter(this);
            window_ = window;
            if (window_) window_->installEventFilter(this);
        }
        if (focus_ != object || !object) clear();
        focus_ = object;
    }
    bool eventFilter(QObject *object, QEvent *event) override {
        // QWidgetWindow can request commit() while the *old* window still
        // reports active. Cancel before that request, including panel-only
        // input which would otherwise send a candidate into a terminal.
        if (object == window_ && event->type() == QEvent::FocusAboutToChange) {
            const bool inlineDraft = !editing_ && !draft_.isEmpty() && allowed();
            clear();
            if (inlineDraft && focus_) {
                QScopedValueRollback<bool> guard(editing_, true);
                QInputMethodEvent cancel;
                QCoreApplication::sendEvent(focus_, &cancel);
            }
        }
        return false;
    }
    void reset() override { clear(); }
    void commit() override {
        if (!editing_ && !draft_.isEmpty() && allowed()) apply(client_.finish());
        clear();
    }
    void update(Qt::InputMethodQueries queries) override {
        if (editing_) return;
        if ((queries & (Qt::ImHints | Qt::ImEnabled)) && !allowed()) { clear(); return; }
        if (popup_ && popup_->isVisible() && (queries & Qt::ImCursorRectangle))
            display();
    }
    bool filterEvent(const QEvent *e) override {
        if (editing_ || (e->type() != QEvent::KeyPress && e->type() != QEvent::KeyRelease)) return false;
        if (!allowed()) { clear(); return false; }
        const auto *key = static_cast<const QKeyEvent *>(e);
        uint32_t sym = key->nativeVirtualKey();
        if (!sym && key->text().size() == 1) sym = key->text().front().unicode();
        uint32_t mask = key->nativeModifiers() & 2u;
        const auto mods = key->modifiers();
        if (mods & Qt::ShiftModifier) mask |= 1;
        if (mods & Qt::ControlModifier) mask |= 4;
        if (mods & Qt::AltModifier) mask |= 8;
        if (mods & (Qt::MetaModifier | Qt::GroupSwitchModifier)) mask |= 64;
        return apply(client_.key(sym, mask, e->type() == QEvent::KeyRelease));
    }
};
} // namespace

class Plugin final : public QPlatformInputContextPlugin {
    Q_OBJECT
    Q_PLUGIN_METADATA(IID QPlatformInputContextFactoryInterface_iid FILE "qt.json")
public:
    QPlatformInputContext *create(const QString &id, const QStringList &) override {
        return id.compare(QStringLiteral("prelude-local"), Qt::CaseInsensitive) == 0
            ? new Context : nullptr;
    }
};
} // namespace prelude::direct
#include "qt.moc"
