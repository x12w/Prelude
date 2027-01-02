#pragma once
#include <cstdint>
#include <functional>
#include <memory>
#include <optional>
#include <string>
#include <vector>

struct _cairo;

namespace prelude::direct {
// A text edit owns its strings. A toolkit notification may synchronously
// change focus, release the link or request another event.
struct Edit {
    std::string commit, preedit;
    int caret = 0;
    bool handled = false;
};

// The panel as text, for a desktop shell that insists on drawing it.
struct Listing {
    struct Item { std::string label, text; };
    std::string title;
    int caret = -1; // byte offset, negative for an ordinary label
    std::vector<Item> items;
    int selected = 0, page = 0, pages = 1;
    bool vertical = false;
};

class __attribute__((visibility("default"))) Client {
public:
    // A resident client serves every application of the session. It starts
    // the host when needed and may learn if the user's settings allow it.
    explicit Client(bool resident = false);
    ~Client();
    Client(const Client &) = delete;
    Client &operator=(const Client &) = delete;

    void reset();
    // Keep the connection and the chosen input method for the next field.
    void clear();
    // A pane switch can leave a visible popup without a toolkit focus-out.
    void onTerminalFocus(std::function<void(Edit)> deliver);
    void context(const std::string &before);
    // The application was given the text of the last edit.
    void delivered();
    std::optional<Edit> key(uint32_t sym, uint32_t mask, bool release);
    std::optional<Edit> finish();
    std::optional<Edit> refresh();
    std::optional<Edit> page(bool next);
    std::optional<Edit> click(int x, int y);
    bool press(int x, int y);
    bool hover(int x, int y);
    std::optional<Edit> choose(int index);
    Listing listing() const; // after layout()
    bool layout(int width, bool dark);
    int width() const;
    int height() const;
    bool indicator() const;
    bool verticalList() const;
    void paint(_cairo *cr) const;
    bool paint(void *pixels, int w, int h, int stride, double scale) const;
private:
    std::optional<Edit> yieldToTerminal();
    struct Data;
    std::unique_ptr<Data> data_;
};
} // namespace prelude::direct
