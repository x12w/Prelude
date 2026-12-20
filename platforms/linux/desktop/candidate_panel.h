#pragma once
#include <memory>
namespace fcitx {
class Instance;
class InputContext;
}
namespace prelude {
struct Preferences;

// Native Wayland candidate UI. Other input contexts continue through the
// toolkit's client-side panel or the themed Fcitx compatibility renderer.
class CandidatePanel {
public:
    CandidatePanel(fcitx::Instance *instance, const Preferences &prefs);
    ~CandidatePanel();
    // Called immediately after InputPanel::reset(), before publishing a list.
    void prepare(fcitx::InputContext *ic, bool candidates, bool passive);

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};
} // namespace prelude
