#pragma once
#include "endpoint.h"
#include "panel_buffer.h"
#include "panel_input.h"
#include "panel_scale.h"
#include <array>
#include <functional>

struct zwlr_layer_shell_v1;
struct zwlr_layer_surface_v1;
struct zwp_input_panel_v1;
struct zwp_input_panel_surface_v1;
struct zwp_input_method_v2;
struct zwp_input_popup_surface_v2;

namespace prelude::global {
class Popup final : private PanelInput::Target {
public:
    using Changed = std::function<void(std::optional<Edit>)>;
    Popup(Client &client, Changed changed);
    void global(wl_registry *registry, uint32_t id, std::string_view type);
    void remove(uint32_t id);
    void listen(wl_seat *seat);
    void clear();
    void hide();
    bool visible() const { return surface_; }
    bool needsFallback();
    void show(wl_compositor *compositor, wl_shm *shm, zwp_input_panel_v1 *panel, zwp_input_method_v2 *method);
    void released(PanelBuffer<Popup> &frame);
private:
    void paint();
    void motion(int x, int y) override;
    bool press(int x, int y) override;
    void release(int x, int y) override;
    void page(bool next) override;
    Client &client_;
    Changed changed_;
    PanelScale scale_{[this] { paint(); }};
    PanelInput input_{*this};
    wl_shm *shm_ = nullptr;
    wl_surface *surface_ = nullptr;
    zwp_input_panel_surface_v1 *overlay_ = nullptr;
    zwp_input_popup_surface_v2 *popup_ = nullptr;
    std::array<PanelBuffer<Popup>, 3> frames_;
    zwlr_layer_shell_v1 *shell_ = nullptr;
    zwlr_layer_surface_v1 *layer_ = nullptr;
    enum class Placement { Probing, Caret, Bottom } placement_ = Placement::Probing;
    Clock::time_point requested_{};
    uint32_t shellId_ = 0;
    bool pending_ = false, configured_ = false, legacyKWin_ = false;
};
} // namespace prelude::global
