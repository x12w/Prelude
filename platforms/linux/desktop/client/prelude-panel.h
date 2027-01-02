#pragma once
struct _cairo;

namespace prelude {
// Toolkit-neutral adapter for Fcitx client-side input panels. The toolkit
// remains responsible for focus, placement, key delivery and selection.
class __attribute__((visibility("default"))) ClientPanel {
    struct Data;
    Data *data_ = nullptr;
public:
    ClientPanel() = default;
    ~ClientPanel();
    ClientPanel(const ClientPanel &) = delete;
    ClientPanel &operator=(const ClientPanel &) = delete;
    enum { NoHit = -1, Previous = -2, Next = -3 };

    // Return false to keep the toolkit renderer (including non-Prelude sessions).
    bool begin(const char *preedit, int cursor, const char *above, const char *below,
               int selected, bool previous, bool next);
    void add(const char *label, const char *value);
    void layout(int availableWidth = 752);
    void clear();
    explicit operator bool() const { return data_ != nullptr; }
    int width() const;
    int height() const;
    bool indicator() const;
    int hit(int x, int y) const;
    bool hover(int x, int y);
    void paint(_cairo *cr) const;
    bool paint(void *pixels, int width, int height, int stride, double scale) const;
};
} // namespace prelude
