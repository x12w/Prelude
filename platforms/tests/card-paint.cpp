// Exercise the actual native renderer on a private, off-screen bitmap.
// The dot field must survive fractional display scaling and a nonzero origin.
// Timing is diagnostic only. VM performance is not a correctness threshold.
#include "win.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>

#define CHECK(x) do { if (!(x)) { std::fprintf(stderr,"Failed line %d: %s\n",__LINE__,#x); std::exit(1); } } while (0)

int main() {
    constexpr int stride = 1500, height = 720;
    BITMAPINFO info{};
    info.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
    info.bmiHeader.biWidth = stride;
    info.bmiHeader.biHeight = -height;
    info.bmiHeader.biPlanes = 1;
    info.bmiHeader.biBitCount = 32;
    auto dc = CreateCompatibleDC(nullptr);
    void *bits = nullptr;
    auto bitmap = CreateDIBSection(dc, &info, DIB_RGB_COLORS, &bits, nullptr, 0);
    CHECK(dc && bitmap && bits);
    auto before = SelectObject(dc, bitmap);
    auto *pixels = static_cast<const DWORD *>(bits);
    PreludeView view{};
    view.count = 9;
    view.total = 54;
    view.mode = PRE_PINYIN;
    view.composing = 1;
    view.preedit = "nihao";
    view.cursor = 5;
    for (int i=0; i<view.count; ++i) {
        view.words[i] = i ? "好" : "你好";
        view.hints[i] = "";
    }
    prelude::Card card;
    for (int dpi : {96, 120, 144, 192}) {
        for (int theme : {1, 2}) {
            PreludeAppearance appearance{PRE_PIXEL, 0, theme, 16, 1, 0, 0};
            auto paint = [&] {
                card.update(dc, dpi, 712*dpi/96, 313*dpi/96, view, appearance, 9, false, 0, false);
                CHECK(card.width()+32 < stride && card.height()+19 < height);
                card.draw(dc, 32, 19);
                GdiFlush();
            };
            paint();
            const auto start = std::chrono::steady_clock::now();
            const int frames = 6;
            for (int i=0; i<frames; ++i) {
                card.draw(dc, 32, 19);
                GdiFlush();
            }
            const double ms = std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count()/frames;
            const auto color = pre_looks[PRE_PIXEL];
            auto base = (theme == 1 ? color.light : color.dark).base;
            auto sample = [&](int x, int y) { return pixels[stride*(y+19)+32+x] & 0xffffff; };
            auto count = [&] {
                // Empty strip in the middle of the title bar. 5 columns of
                // 1-DIP dots per 25 DIPs, independent of the chosen font.
                int changed = 0;
                for (int y=5*dpi/96; y<30*dpi/96; ++y)
                    for (int x=300*dpi/96; x<500*dpi/96; ++x)
                        changed += sample(x,y) != base;
                return changed;
            };
            auto dots = count();
            std::printf("%d dpi, theme %d, %d x %d, %d dot pixels, %.3f ms/frame\n",
                        dpi, theme, card.width(), card.height(), dots, ms);
            int area = (25*dpi/96)*(200*dpi/96);
            CHECK(dots > area / 100 && dots < area / 4);
            CHECK(card.hit(82*dpi/96,60*dpi/96) == 0);
            if (dpi==96) {
                CHECK(sample(303,11) != base && sample(304,11) == base);
                CHECK(sample(308,16) == sample(303,11));
            }
            appearance.quiet = 1;
            paint();
            CHECK(count()==0);
        }
    }
    SelectObject(dc,before);
    DeleteObject(bitmap);
    DeleteDC(dc);
    return 0;
}
