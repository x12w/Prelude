// Exercise the actual native renderer on a private, off-screen bitmap.
// The dot field must survive fractional display scaling and a nonzero origin.
// Timing is diagnostic only. VM performance is not a correctness threshold.
#include "win.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <filesystem>
#include <fstream>

#define CHECK(x) do { if (!(x)) { std::fprintf(stderr,"Failed line %d: %s\n",__LINE__,#x); std::exit(1); } } while (0)

int main() {
    namespace fs = std::filesystem;
    const auto dir = fs::temp_directory_path() /
        (L"Prelude-paint-" + std::to_wstring(GetCurrentProcessId()) + L"-" + std::to_wstring(GetTickCount64()));
    CHECK(fs::create_directory(dir));
    CHECK(SetEnvironmentVariableW(L"LOCALAPPDATA", dir.c_str()));
    const auto file = dir / L"style.tsv";
    std::ofstream(file, std::ios::binary)
        << "PreludeStyle1\tlagoon\t1\tLagoon\n"
           "light\t#DBEEE9\t#FCFFFD\t#B9E0D6\t#123D3A\t#006A60\t#FFFFFF\n"
           "dark\t#102826\t#21413D\t#2D5650\t#E9FFF9\t#77E1CB\t#073B35\nshape\t13\t1\n";
    auto style = [&](const char *op, const char *arg = nullptr) {
        char *result = prelude_command(nullptr, op, arg, nullptr, nullptr);
        CHECK(result);
        prelude_free_text(result);
    };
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
                card.update(dc, dpi, 712*dpi/96, 313*dpi/96, view, appearance, 9, 0, false);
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
            // Keep the same Card alive. The next update must pick up both
            // the external palette and its removal, including the clip.
            style("style.install", reinterpret_cast<const char *>(file.u8string().c_str()));
            paint();
            CHECK(sample(304,11) == (theme == 1 ? 0xDBEEE9u : 0x102826u));
            CHECK(card.corner() == MulDiv(13, dpi, 96));
            CHECK(card.hit(82*dpi/96,60*dpi/96) == 0);
            style("style.pause");
            paint();
            CHECK(count()==0);
        }
    }
    SelectObject(dc,before);
    DeleteObject(bitmap);
    DeleteDC(dc);
    fs::remove_all(dir);
    return 0;
}
