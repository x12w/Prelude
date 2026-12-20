#pragma once
#include <windows.h>
#include <gdiplus.h>
#include <algorithm>
#include <memory>
#include <string>

namespace prelude::settings {
// Companion to the 24-unit stroke icons in Linux's Glyph.qml. Draw at the
// actual window scale instead of depending on an installed symbol font.
class SettingsArt {
    ULONG_PTR token = 0;
    std::wstring path;
    std::unique_ptr<Gdiplus::Image> picture;
public:
    SettingsArt() {
        Gdiplus::GdiplusStartupInput startup;
        Gdiplus::GdiplusStartup(&token, &startup, nullptr);
    }
    SettingsArt(const SettingsArt &) = delete;
    ~SettingsArt() {
        picture.reset();
        if (token) Gdiplus::GdiplusShutdown(token);
    }
    // Center-crop the supplied artwork. Match the vertical bias of Qt's
    // preview to keep the horizon visible in wide, short rectangles.
    void scene(HDC dc, const std::wstring &file, int width, int height, int radius,
               RECT card, int curve, bool shadow) {
        if (!token || width <= 0 || height <= 0) return;
        using namespace Gdiplus;
        if (path != file) {
            path = file;
            picture.reset(Image::FromFile(file.c_str()));
            if (picture && picture->GetLastStatus() != Ok) picture.reset();
        }
        if (!picture) return;
        const int w = int(picture->GetWidth()), h = int(picture->GetHeight());
        if (w <= 0 || h <= 0) return;
        const REAL ratio = std::max(REAL(width) / w, REAL(height) / h);
        const REAL sw = width / ratio, sh = height / ratio;
        Graphics g(dc);
        g.SetInterpolationMode(InterpolationModeHighQualityBicubic);
        g.SetSmoothingMode(SmoothingModeAntiAlias);
        auto round = [](GraphicsPath &p, int l, int t, int r, int b, int radius) {
            int d = std::max(2, 2 * radius);
            p.AddArc(l,t,d,d,180.f,90.f); p.AddArc(r-d,t,d,d,270.f,90.f);
            p.AddArc(r-d,b-d,d,d,0.f,90.f); p.AddArc(l,b-d,d,d,90.f,90.f); p.CloseFigure();
        };
        GraphicsPath frame;
        round(frame,0,0,width,height,radius);
        g.SetClip(&frame);
        g.DrawImage(picture.get(),RectF(0,0,REAL(width),REAL(height)),
                    (w-sw)*.5f,(h-sh)*.27f,sw,sh,UnitPixel);
        if (!shadow) return;
        SolidBrush tint(Color(10,7,17,40));
        for (int i=1; i<=10; ++i) {
            const int gap = (i*radius+7)/14, down = radius/4;
            GraphicsPath halo;
            round(halo,card.left-gap,card.top-gap+down,card.right+gap,card.bottom+gap+down,curve+gap);
            g.FillPath(&tint,&halo);
        }
    }
    void mark(HDC dc, int x, int y, int size, int index, COLORREF color) const {
        if (!token) return;
        using namespace Gdiplus;
        Graphics g(dc);
        g.SetSmoothingMode(SmoothingModeAntiAlias);
        g.TranslateTransform(REAL(x), REAL(y));
        g.ScaleTransform(size/24.f, size/24.f);
        Gdiplus::Pen p(Color(GetRValue(color), GetGValue(color), GetBValue(color)), 1.85f);
        p.SetLineCap(LineCapRound, LineCapRound, DashCapRound);
        p.SetLineJoin(LineJoinRound);
        auto line = [&](int x1, int y1, int x2, int y2) { g.DrawLine(&p,x1,y1,x2,y2); };
        auto dot = [&](float a, float b) { g.DrawLine(&p,a,b,a+.15f,b); };
        auto ring = [&](int a, int b, int r) { g.DrawEllipse(&p,a-r,b-r,2*r,2*r); };
        auto rectangle = [&](int l, int t, int r, int b) {
            GraphicsPath q;
            q.AddArc(l,t,4,4,180.f,90.f);
            q.AddArc(r-4,t,4,4,270.f,90.f);
            q.AddArc(r-4,b-4,4,4,0.f,90.f);
            q.AddArc(l,b-4,4,4,90.f,90.f);
            q.CloseFigure();
            g.DrawPath(&p,&q);
        };
        switch (index) {
        case 0: case 1:
            rectangle(2,index?3:5,22,index?15:19);
            for (int i=6;i<21;i+=4) {
                dot(float(i), index?7.f:9.f);
                if (!index) dot(float(i),12.f);
            }
            line(9,index?11:15,15,index?11:15);
            if (index) { line(9,18,12,21); line(12,21,15,18); }
            break;
        case 2:
            g.DrawBezier(&p,10,6,12,12,12,12,18,14);
            g.DrawBezier(&p,18,14,12,16,12,16,10,22);
            g.DrawBezier(&p,10,22,8,16,8,16,2,14);
            g.DrawBezier(&p,2,14,8,12,8,12,10,6);
            line(19,2,19,8); line(16,5,22,5); dot(4,5);
            break;
        case 3:
            rectangle(4,3,20,21); line(4,16,20,16); line(9,7,16,7); line(9,11,14,11);
            break;
        case 4:
            g.DrawArc(&p,3,3,18,18,185.f,308.f);
            line(3,5,3,11); line(3,11,9,11); line(12,7,12,12); line(12,12,16,15);
            break;
        case 5:
            g.DrawArc(&p,3,3,18,18,90.f,270.f);
            g.DrawBezier(&p,21,12,21,19,11,11,14,18);
            g.DrawBezier(&p,14,18,15,20,14,21,12,21);
            p.SetWidth(2.5f); dot(7,12); dot(9,8); dot(13,7); dot(17,10);
            break;
        case 6:
            ring(12,12,9); dot(9,10); dot(15,10); g.DrawArc(&p,8,10,8,7,25.f,130.f);
            break;
        case 7: {
            Point a[] = {{4,15},{16,3},{21,8},{9,20},{3,21}};
            g.DrawPolygon(&p,a,5); line(14,6,18,10); line(14,21,21,21);
            break;
        }
        case 8:
            line(3,7,7,7); ring(10,7,3); line(13,7,21,7);
            line(3,17,11,17); ring(14,17,3); line(17,17,21,17);
            break;
        case 9:
            ring(12,12,9); line(12,11,12,17); dot(12,7);
            break;
        case 10:
            line(6,9,12,15); line(12,15,18,9);
            break;
        }
    }
};
} // namespace prelude::settings
