#pragma once
#include "settings_io.h"
#include <algorithm>
#include <cmath>
#include <thread>

namespace prelude::settings {
// A single in-flight request. New strokes invalidate the reply immediately
// without blocking the window procedure on a previous inference.
class Pen {
    ULONG_PTR revision = 0;
    std::thread worker;
    Result result;
public:
    static constexpr UINT Ready = WM_APP + 12;
    static constexpr UINT_PTR Timer = 31;
    std::vector<float> points;
    Table choices;
    Text output;
    bool down = false;

    ~Pen() { if (worker.joinable()) worker.join(); }
    void invalidate(HWND w) {
        KillTimer(w, Timer);
        ++revision;
        choices.clear();
    }
    void clear(HWND w) {
        invalidate(w);
        points.clear();
        down = false;
        if (GetCapture() == w) ReleaseCapture();
    }
    void undo(HWND w) {
        invalidate(w);
        while (!points.empty()) {
            bool first = points.back() != 0;
            points.resize(points.size() - 3);
            if (first) break;
        }
        if (!points.empty()) SetTimer(w, Timer, 130, nullptr);
    }
    void add(POINT pt, const RECT &board, bool first) {
        if (points.size() >= 8192 * 3) return;
        const auto x = std::clamp((pt.x-board.left)*512.f/(board.right-board.left), 0.f, 512.f);
        const auto y = std::clamp((pt.y-board.top)*512.f/(board.bottom-board.top), 0.f, 512.f);
        const auto n = points.size();
        if (!first && (!n || std::hypot(x-points[n-3], y-points[n-2]) < 1)) return;
        points.insert(points.end(), {x, y, first ? 1.f : 0.f});
    }
    void recognize(HWND w, const PreludeResources *resources) {
        if (worker.joinable()) return;
        KillTimer(w, Timer);
        if (points.empty() || down) return;
        worker = std::thread([this, w, resources, seq=revision, sample=points] {
            result = take(prelude_handwriting(resources, sample.data(), sample.size()/3));
            PostMessageW(w, Ready, seq, 0);
        });
    }
    bool complete(WPARAM seq) {
        if (!worker.joinable()) return false;
        worker.join();
        if (seq != revision) { result.reset(); return false; }
        choices = rows(result, 2);
        result.reset();
        return true;
    }
    void draw(HDC dc, RECT board, COLORREF line, COLORREF ink, int width) const {
        auto rule = CreatePen(PS_DASH, 1, line);
        auto previous = SelectObject(dc, rule);
        SetBkMode(dc, TRANSPARENT);
        int x = (board.left+board.right)/2, y = (board.top+board.bottom)/2;
        MoveToEx(dc, x, board.top, nullptr); LineTo(dc, x, board.bottom);
        MoveToEx(dc, board.left, y, nullptr); LineTo(dc, board.right, y);
        MoveToEx(dc, board.left, board.top, nullptr); LineTo(dc, board.right, board.bottom);
        MoveToEx(dc, board.left, board.bottom, nullptr); LineTo(dc, board.right, board.top);
        auto stroke = CreatePen(PS_SOLID, width, ink);
        SelectObject(dc, stroke);
        for (size_t i=0; i<points.size(); i+=3) {
            x = board.left + int(std::round(points[i]*(board.right-board.left)/512));
            y = board.top + int(std::round(points[i+1]*(board.bottom-board.top)/512));
            if (points[i+2]) { MoveToEx(dc, x, y, nullptr); LineTo(dc, x+1, y); }
            LineTo(dc, x, y);
        }
        SelectObject(dc, previous); DeleteObject(stroke); DeleteObject(rule);
    }
};
} // namespace prelude::settings
