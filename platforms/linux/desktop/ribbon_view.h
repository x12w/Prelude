#pragma once
#include "ribbon.h"
#include <QQuickPaintedItem>
#include <QImage>
#include <QVariantMap>

namespace prelude {
// Qt supplies focus, accessibility and pointer events for each target. All
// text measurement, painting and hit rectangles come from the service UI.
class RibbonView : public QQuickPaintedItem {
    Q_OBJECT
    Q_PROPERTY(QVariantMap sceneData READ sceneData WRITE setSceneData NOTIFY sceneChanged)
    Q_PROPERTY(QVariantList targets READ targets NOTIFY targetsChanged)
public:
    enum PageAction { Previous = Ribbon::Previous, Next = Ribbon::Next };
    Q_ENUM(PageAction)
    QVariantMap sceneData() const { return scene_; }
    void setSceneData(const QVariantMap &data);
    QVariantList targets() const { return targets_; }
    Q_INVOKABLE void feedback(int index, bool hover, bool down);
    void paint(QPainter *painter) override;
signals:
    void sceneChanged();
    void targetsChanged();

protected:
    void geometryChange(const QRectF &newGeometry, const QRectF &oldGeometry) override;

private:
    void layout();
    void paintLandscape(QPainter *painter, const QRectF &panel) const;
    QVariantMap scene_;
    QVariantList targets_;
    Ribbon ribbon_;
    Ribbon::Recording recording_;
    QPoint origin_;
    QImage backdrop_;
    int backdropId_ = -1;
    bool landscape_ = false;
    int hover_ = Ribbon::None, pressed_ = Ribbon::None;
};
} // namespace prelude
