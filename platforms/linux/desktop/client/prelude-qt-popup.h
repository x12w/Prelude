#pragma once
#include "prelude-popup.h"
#include <QScreen>
#include <QVariant>
#include <QWindow>

namespace prelude {
// Qt may keep an xdg_positioner's old slide offset until the tooltip is
// remapped. Reflow after Qt has processed the new screen metrics, including
// when the caret and the list themselves have not moved.
template<class Refresh>
void watchQtPopup(QWindow *popup, Refresh refresh) {
    auto watch = [popup, refresh, current = QMetaObject::Connection{}](QScreen *screen) mutable {
        QObject::disconnect(current);
        if (screen)
            current = QObject::connect(screen, &QScreen::availableGeometryChanged, popup,
                [popup, refresh] {
                    if (popup->isVisible()) refresh();
                }, Qt::QueuedConnection);
    };
    watch(popup->screen());
    QObject::connect(popup, &QWindow::screenChanged, popup, watch);
}

inline bool qtPopup(QWindow *popup, QWindow *parent, QSize panel, QRect cursor) {
    const auto screen = parent && parent->screen() ? parent->screen()->availableSize() : QSize();
    const bool side = besideCaret({panel.width(), panel.height()},
                                  {cursor.width(), cursor.height()},
                                  {screen.width(), screen.height()});
    const Qt::Edges right = Qt::RightEdge;
    const auto anchor = side ? right : (Qt::BottomEdge | Qt::LeftEdge);
    const auto gravity = side ? right : (Qt::BottomEdge | Qt::RightEdge);
    popup->setProperty("_q_waylandPopupAnchor", QVariant::fromValue(anchor));
    popup->setProperty("_q_waylandPopupGravity", QVariant::fromValue(gravity));
    // xdg_positioner: flip across the caret, then slide within the output.
    constexpr unsigned slideX = 1, slideY = 2, flipX = 4, flipY = 8;
    popup->setProperty("_q_waylandPopupConstraintAdjustment",
                       slideX | slideY | (side ? flipX : flipY));
    return side;
}
} // namespace prelude
