package com.shurufa.ime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import static com.shurufa.ime.KeyboardLayout.*;

/**
 * 一个轴上共享空间的约束。每条横切线/纵切线都是一串“空隙、按键、空隙…”。
 * 跨多行的回车、拼音栏、手写板在各条线上共用一对边界，不会被分开挤压。
 * 选中的尺寸保持精确，其他键按原尺寸同比例分摊，达到最小尺寸后停止缩小。
 */
final class KeyboardFlow {
    private static final class Edge {
        final Point from;
        final int min, weight;
        Edge(Point from, int min, int weight) {
            this.from = from;
            this.min = min;
            this.weight = weight;
        }
        double length(double scale) { return Math.max(min, weight * scale); }
    }

    private static final class Point {
        final List<Edge> previous = new ArrayList<>();
        int pin = -1;
        double left, right;
        Point via;
        void after(Point from, int min, int weight) {
            for (Edge edge : previous) if (edge.from == from) return;
            previous.add(new Edge(from, min, weight));
        }
    }

    private static final class Cell {
        final String id;
        final Box box;
        final int start, end, cross, crossEnd;
        final Point a = new Point(), b = new Point();
        Cell(String id, Box box, boolean vertical) {
            this.id = id;
            this.box = box;
            start = vertical ? box.y : box.x;
            end = vertical ? box.bottom() : box.right();
            cross = vertical ? box.x : box.y;
            crossEnd = vertical ? box.right() : box.bottom();
        }
    }

    private final boolean vertical;
    private final int limit;
    private final List<Cell> cells = new ArrayList<>();
    private final List<Point> graph = new ArrayList<>();

    KeyboardFlow(KeyboardLayout page, boolean vertical, Map<String, Integer> lengths) {
        this(page,vertical,lengths,null);
    }

    KeyboardFlow(KeyboardLayout page, boolean vertical, Map<String, Integer> lengths, KeyboardFit fit) {
        this.vertical = vertical;
        limit = vertical ? page.height() : WIDTH;
        Point start = new Point(), end = new Point();
        start.pin = 0;
        end.pin = limit;
        graph.add(start);
        ArrayList<Integer> cuts = new ArrayList<>();
        for (Map.Entry<String, Box> entry : page.cells.entrySet()) {
            String id = entry.getKey();
            Cell cell = new Cell(id, entry.getValue(), vertical);
            Integer fixed = lengths.get(id);
            int minimum=fit==null ? (vertical ? minH(id) : minW(id)) :
                    (vertical ? fit.height(id) : fit.width(id));
            cell.b.after(cell.a, fixed == null ? minimum : fixed,
                    fixed == null ? cell.end - cell.start : 0);
            cells.add(cell);
            if (!cuts.contains(cell.cross)) cuts.add(cell.cross);
            if (!cuts.contains(cell.crossEnd)) cuts.add(cell.crossEnd);
        }
        Collections.sort(cells, new Comparator<Cell>() {
            public int compare(Cell x, Cell y) { return Integer.compare(x.start, y.start); }
        });
        for (Cell cell : cells) { graph.add(cell.a); graph.add(cell.b); }
        graph.add(end);
        // 切线只在某个键开始或结束的地方改变。每个间隙只计一次。
        for (int cut : cuts) {
            Point prev = start;
            int position = 0;
            for (Cell cell : cells) if (cell.cross <= cut && cut < cell.crossEnd) {
                cell.a.after(prev, 0, cell.start - position);
                prev = cell.b;
                position = cell.end;
            }
            if (prev != start) end.after(prev, 0, limit - position);
        }
    }

    // 计算最早可达位置。返回第一条超过已固定边界的路径，供下一轮固定。
    private Point place(double scale) {
        for (Point point : graph) {
            point.via = null;
            point.left = point.pin;
            for (Edge edge : point.previous) {
                Point from = edge.from;
                double size = point.pin >= 0 && from.pin >= 0 ? edge.min : edge.length(scale);
                double next = from.left + size;
                if (next <= point.left) continue;
                point.via = from;
                point.left = next;
                if (point.pin >= 0) return point;
            }
        }
        return null;
    }

    private void latest() {
        for (Point p : graph) p.right = p.pin >= 0 ? p.pin : limit;
        for (int i = graph.size()-1; i >= 0; i--) {
            Point p = graph.get(i);
            for (Edge e : p.previous) if (e.from.pin < 0)
                e.from.right = Math.min(e.from.right, p.right - e.min);
        }
    }

    /** 对齐时各选中项按同一偏移落位。共同可行区间为空则保留原稿。 */
    boolean pin(Map<String, Integer> offsets, int preferred) {
        if (place(0) != null) return false;
        latest();
        int low = -limit, high = limit;
        for (Cell cell : cells) {
            Integer offset = offsets.get(cell.id);
            if (offset == null) continue;
            low = Math.max(low, (int) cell.a.left - offset);
            high = Math.min(high, (int) cell.a.right - offset);
        }
        if (low > high) return false;
        int at = KeyboardEdit.clamp(preferred, low, high);
        for (Cell cell : cells) {
            Integer offset = offsets.get(cell.id);
            if (offset == null) continue;
            cell.a.pin = at + offset;
            cell.b.pin = cell.a.pin + cell.b.previous.get(0).min;
        }
        return true;
    }

    /** 每次固定最先排满的一条路径，其余行列继续分配剩余空间。只在最终边界取整。 */
    boolean apply(KeyboardLayout page) {
        int left = 0;
        for (Point p : graph) if (p.pin < 0) left++;
        while (left > 0) {
            if (place(0) != null) return false;
            double lo = 0, hi = limit + 1;
            if (place(hi) == null) {
                // 没有可拉伸的邻键（例如全选整行后缩窄）。保留尺寸，两侧留白。
                latest();
                for (Point p : graph) if (p.pin < 0) p.pin = (int) Math.round((p.left + p.right) / 2);
                break;
            }
            for (int i = 0; i < 28; i++) {
                double scale = (lo + hi) / 2;
                if (place(scale) == null) lo = scale; else hi = scale;
            }
            Point stop = place(hi);
            if (stop == null || stop.via == null || stop.via.pin >= 0) return false;
            for (Point p = stop.via; p != null && p.pin < 0; p = p.via) {
                p.pin = (int) Math.round(p.left);
                left--;
            }
        }
        if (place(0) != null) return false;
        for (Cell cell : cells) {
            int at = cell.a.pin, size = cell.b.pin - at;
            Edge length = cell.b.previous.get(0);
            if (length.weight == 0 && size != length.min) return false;
            Box b = cell.box;
            page.cells.put(cell.id, vertical ? new Box(b.x, at, b.w, size) : new Box(at, b.y, size, b.h));
        }
        return page.geometryProblem() == null;
    }
}
