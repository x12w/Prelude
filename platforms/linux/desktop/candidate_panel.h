#pragma once
#include <memory>
namespace fcitx {
class Instance;
class InputContext;
}
namespace prelude {
struct Preferences;

// Native Wayland overlay and appearance shared with Qt/GTK client panels.
class CandidatePanel {
public:
    CandidatePanel(fcitx::Instance *instance, const Preferences &prefs);
    ~CandidatePanel();
    void reload();
    // Called immediately after InputPanel::reset(), before publishing a list.
    void prepare(fcitx::InputContext *ic, bool candidates);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace prelude
