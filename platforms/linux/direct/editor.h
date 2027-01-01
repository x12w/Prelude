// The one editing session of a frontend that serves many programs. X11 and
// GNOME differ in how a field is reached and who maps the panel, not in this.
#pragma once
#include "client.h"
#include "../global/keys.h"
#include <glib.h>
#include <algorithm>
#include <utility>

namespace prelude::direct {
struct Rect { int x = 0, y = 0, width = 0, height = 0; };

// A text field of some program. Only one at a time has the focus.
struct Field {
    bool secret = false, discreet = false, fresh = true;
    std::string before;
    virtual ~Field() = default;
    virtual Rect caret() = 0;
    virtual void commit(const std::string &text) = 0;
    virtual void preedit(const std::string &text, int caret) = 0;
};

// Where the panel appears. Its pixels always come from Client::paint.
struct Surface {
    double scale = 1;
    virtual ~Surface() = default;
    virtual bool visible() const = 0;
    virtual void measure() = 0;
    virtual Rect monitor(const Rect &caret) = 0;
    virtual void show(const Client &client, const Rect &caret, const Rect &bounds) = 0;
    virtual void redraw(const Client &client) = 0;
    virtual void hide() = 0;
};
enum class Pointer { Move, Leave, Expose, Press, Release };

// The one editing session. Fields come and go, the chosen mode stays.
class Editor {
    Client client_;
    global::Keys keys_;
    Surface &panel_;
    Field *focus_ = nullptr;
    std::string draft_;
    int caret_ = 0;
    guint timer_ = 0;
    // The field may vanish while it receives text.
    void sync() {
        const auto edit = client_.refresh();
        if (edit) apply(*edit);
    }
    void clear() {
        client_.clear();
        keys_.reset();
        draft_.clear();
        caret_ = 0;
        hide();
    }
    void hide() {
        panel_.hide();
        if (timer_) g_source_remove(std::exchange(timer_, 0));
    }

public:
    explicit Editor(Surface &panel, bool allowLearning) : client_(allowLearning), panel_(panel) {
        client_.onTerminalFocus([this](const Edit &edit) { apply(edit); });
    }
    ~Editor() { if (timer_) g_source_remove(timer_); }
    Field *focus() const { return focus_; }

    void enter(Field *field) {
        if (focus_ == field) return;
        leave(focus_);
        focus_ = field;
        field->fresh = true;
        panel_.measure();
    }
    // The toolkit has discarded or committed its preedit by itself.
    void leave(Field *field) {
        if (!field || focus_ != field) return;
        focus_ = nullptr;
        if (!draft_.empty()) field->preedit("", 0);
        clear();
    }
    void reset(Field *field) {
        if (focus_ != field) return;
        const bool drafted = !draft_.empty();
        clear();
        if (drafted) field->preedit("", 0);
        field->fresh = true;
    }

    bool key(Field *field, uint32_t sym, uint32_t mask, bool release, uint32_t code = 0) {
        enter(field);
        if (field->secret) return false;
        if (field->fresh && !release && draft_.empty() && sym > 32 && sym < 127) {
            field->fresh = false;
            client_.context(field->discreet ? std::string{} : field->before);
        }
        if (code) return keys_.filter(client_, code, sym, mask, release, [this](Edit edit) { apply(edit); });
        const auto edit = client_.key(sym, mask, release);
        if (!edit) return false;
        apply(*edit);
        // The program received the press of this key, so it needs the release.
        // GNOME would otherwise keep Shift held after switching the mode.
        return edit->handled && !release;
    }
    void apply(const Edit &edit) {
        if (!focus_) return;
        if (!edit.commit.empty()) focus_->commit(edit.commit);
        if (edit.preedit != draft_ || edit.caret != caret_) {
            draft_ = edit.preedit;
            caret_ = edit.caret;
            focus_->preedit(draft_, caret_);
        }
        // Learning needs this receipt. Private browsing never sends it.
        if (!edit.commit.empty() && !focus_->discreet) client_.delivered();
        show();
    }
    void show() {
        if (!focus_) return hide();
        const Rect caret = focus_->caret(), bounds = panel_.monitor(caret);
        if (!client_.layout(std::min(752, int(bounds.width / panel_.scale)), false)) return hide();
        panel_.show(client_, caret, bounds);
        if (!timer_) timer_ = g_timeout_add(160, [](gpointer self) -> gboolean {
            static_cast<Editor *>(self)->sync();
            return G_SOURCE_CONTINUE;
        }, this);
    }
    void moved(Field *field) {
        if (focus_ == field && panel_.visible()) show();
    }
    void pointer(Pointer type, int button, int x, int y) {
        const int px = int(x / panel_.scale), py = int(y / panel_.scale);
        std::optional<Edit> edit;
        if (type == Pointer::Move) {
            if (client_.hover(px, py)) panel_.redraw(client_);
        } else if (type == Pointer::Leave) {
            if (client_.hover(-1, -1)) panel_.redraw(client_);
        } else if (type == Pointer::Expose) {
            panel_.redraw(client_);
        } else if (button == 1) {
            if (type == Pointer::Press) client_.press(px, py);
            else edit = client_.click(px, py);
        } else if (type == Pointer::Press && (button == 4 || button == 5)) {
            edit = client_.page(button == 5);
        }
        if (edit) apply(*edit);
    }
};
} // namespace prelude::direct
