#include <fcitx-utils/utf8.h>
#include <fcitx-utils/trackableobject.h>
#include <fcitx-utils/event.h>
#include <fcitx/addonfactory.h>
#include <fcitx/addonmanager.h>
#include <fcitx/inputcontext.h>
#include <fcitx/inputcontextmanager.h>
#include <fcitx/inputcontextproperty.h>
#include <fcitx/inputmethodengine.h>
#include <fcitx/inputpanel.h>
#include <fcitx/instance.h>
#include <fcitx/surroundingtext.h>
#include <algorithm>
#include <memory>
#include <vector>
#include <utility>
#include "terminal_focus.h"
#ifdef PRELUDE_EMBEDDED
#include "desktop/preferences.h"
#include "catalog.h"
#include "desktop/candidate_panel.h"
#include <fcitx-config/rawconfig.h>
#endif
#ifdef PRELUDE_GUI
#include <fcitx-utils/misc.h>
#include <fcitx/action.h>
#include <fcitx/statusarea.h>
#include <fcitx/userinterfacemanager.h>
#endif
#define XK(name) FcitxKey_##name
#include "keys.h"

namespace {
using namespace fcitx;

struct State final : InputContextProperty {
    explicit State(PreludeResources *data) : session(prelude_create(data, 0)) {}
    ~State() override { prediction.reset(); prelude_destroy(session); }
    PreludeSession *session;
    std::unique_ptr<EventSourceIO> prediction;
    void stopPrediction() {
        prediction.reset();
        prelude_unwatch_predictions(session);
    }
    LinuxKeys keys;
    EnglishAnchor english;
    EnglishAnchor observed;
    uint64_t observedRevision = 0;
    bool pendingErase = false;
    bool terminal = false;
    bool sentInline = false;
    int privacy = PRE_NORMAL;
    bool privateMode = false;
    bool vertical = false;
#ifdef PRELUDE_EMBEDDED
    prelude::CandidatePanel *panel = nullptr;
    void configure(const prelude::Preferences &prefs, bool setScheme) {
        privateMode = prefs.privateMode;
        vertical = prefs.vertical;
        if (setScheme && prelude_option(nullptr,"managed",-1)==0) {
            prelude_reset(session);
            prelude_key(session, prefs.wubi ? PRE_SET_WUBI : PRE_SET_PINYIN, 0);
        }
    }
#endif
};

int privacyOf(InputContext *ic, const State *state) {
    const auto flags = ic->capabilityFlags();
    if (flags.testAny(CapabilityFlags(CapabilityFlag::Password) | CapabilityFlag::Disable |
                      CapabilityFlag::Digit | CapabilityFlag::Number | CapabilityFlag::Dialable))
        return PRE_SECURE;
    return state->privateMode || flags.test(CapabilityFlag::Sensitive) ? PRE_PRIVATE : PRE_NORMAL;
}

Surrounding readSurrounding(InputContext *ic, State *state) {
    if (state->privacy != PRE_NORMAL || !prelude_can_context(state->session) ||
        !ic->capabilityFlags().test(CapabilityFlag::SurroundingText)) return {};
    const auto &surrounding = ic->surroundingText();
    if (!surrounding.isValid()) return {};
    const auto &text = surrounding.text();
    const auto end = std::min(surrounding.cursor(), surrounding.anchor());
    const auto start = end > 64 ? end - 64 : 0;
    const auto firstByte = start ? utf8::ncharByteLength(text.begin(), start) : 0;
    const auto endByte = end ? utf8::ncharByteLength(text.begin(), end) : 0;
    return {text.substr(firstByte, endByte - firstByte), end, true,
            surrounding.cursor() != surrounding.anchor()};
}

void render(InputContext *ic, State *state, bool deliver, bool resultsOnly = false);

class Word final : public CandidateWord {
    State *state_;
    uint64_t revision_;
    int index_;
public:
    Word(State *state, const PreludeView &v, int index)
        : CandidateWord(Text(label(v, index))), state_(state), revision_(v.revision), index_(index) {}
    void select(InputContext *ic) const override {
        const auto keepAlive = ic->inputPanel().candidateList();
        if (!keepAlive || index_ >= keepAlive->size() || &keepAlive->candidate(index_) != this ||
            ic->property("preludeSession") != state_ || !ic->hasFocus() || privacyOf(ic, state_) != state_->privacy) return;
        if (prelude_choose(state_->session, revision_, index_)) render(ic, state_, true);
    }
};

class Page final : public CommonCandidateList {
    TrackableObjectReference<InputContext> ic_;
    State *state_;
    uint64_t revision_;
    int page_, pages_;
    void turn(unsigned key) {
        auto *ic = ic_.get();
        if (!ic || ic->property("preludeSession") != state_) return;
        const auto keepAlive = ic->inputPanel().candidateList();
        PreludeView v{};
        if (keepAlive.get() == this && ic->hasFocus() && privacyOf(ic, state_) == state_->privacy && prelude_view(state_->session, &v)
            && v.revision == revision_ && prelude_key(state_->session, key, 0))
            render(ic, state_, false);
    }
public:
    Page(InputContext *ic, State *state, const PreludeView &v)
        : ic_(ic->watch()), state_(state), revision_(v.revision), page_(v.page),
          pages_((v.total + prelude_page_size(state->session) - 1) / prelude_page_size(state->session)) {
        setPageSize(prelude_page_size(state->session));
        if (!numberedCandidates(v, prelude_choosing_method(state->session)))
            setLabels(std::vector<std::string>(PRE_PAGE_SIZE, ""));
        else
            setLabels({"1. ", "2. ", "3. ", "4. ", "5. ", "6. ", "7. ", "8. ", "9. "});
        setLayoutHint(state->vertical ? CandidateLayoutHint::Vertical : CandidateLayoutHint::Horizontal);
        for (int i = 0; i < v.count; ++i) append<Word>(state, v, i);
        setGlobalCursorIndex(v.highlighted);
    }
    bool hasPrev() const override { return page_ > 0; }
    bool hasNext() const override { return page_ + 1 < pages_; }
    void prev() override { if (hasPrev()) turn(PRE_PAGE_UP); }
    void next() override { if (hasNext()) turn(PRE_PAGE_DOWN); }
    int totalPages() const override { return pages_; }
    int currentPage() const override { return page_; }
};

void render(InputContext *ic, State *state, bool deliver, bool resultsOnly) {
    PreludeView v{};
    if (!prelude_view(state->session, &v)) return;
    auto &panel = ic->inputPanel();
    // Keep the existing window until its replacement is ready. Its words
    // carry the previous revision, so they cannot select the new spelling.
    const bool pending = prelude_prediction_pending(state->session);
    const bool client = ic->capabilityFlags().test(CapabilityFlag::Preedit) &&
                        !prelude_panel_preedit(state->session);
    const bool inPanel = v.composing && !client;
    if (!pending) panel.reset();
    if (deliver && *v.commit) {
        auto live = ic->watch();
        auto revision = v.revision;
        const char *raw = nullptr;
        const int change = prelude_english_edit(state->session, &raw);
        if (change >= PRE_EN_APPEND && *raw) {
            const std::string prefix(raw);
            const bool replace = change == PRE_EN_REPLACE;
            if (!ic->hasFocus() || !state->english.matches(readSurrounding(ic, state), prefix, replace)) {
                prelude_reset(state->session);
                render(ic, state, false);
                return;
            }
            if (replace) {
                ic->deleteSurroundingText(-int(prefix.size()), prefix.size());
                if (!live.isValid() || ic->property("preludeSession") != state ||
                    !prelude_view(state->session, &v) || v.revision != revision) return;
            }
        }
        ic->commitString(std::string(v.commit));
        if (!live.isValid() || ic->property("preludeSession") != state ||
            !prelude_view(state->session, &v) || v.revision != revision) return;
        prelude_acknowledge(state->session, revision);
    }
#ifdef PRELUDE_EMBEDDED
    if (!pending || (inPanel && !panel.customInputPanelCallback()))
        state->panel->prepare(ic, v.count || inPanel);
#endif
    // A pending decode reuses the last page, never the previous editor
    // preedit. This also handles a setting change during a live composition.
    if (pending) {
        panel.setClientPreedit(Text());
        panel.setPreedit(Text());
        panel.setAuxUp(Text());
    }
    if (v.composing) {
        Text preedit(v.preedit, TextFormatFlags(TextFormatFlag::Underline) | TextFormatFlag::DontCommit);
        preedit.setCursor(utf8::ncharByteLength(v.preedit, v.cursor));
        if (client) panel.setClientPreedit(preedit);
        else if (!prelude_choosing_method(state->session)) panel.setPreedit(preedit);
    }
    if (!pending && v.count) {
        panel.setCandidateList(std::make_unique<Page>(ic, state, v));
        if (prelude_choosing_method(state->session)) panel.setAuxUp(Text(panelLabel(state->session, "全部输入法")));
        if (v.total > prelude_page_size(state->session))
            panel.setAuxDown(Text(std::to_string(v.page + 1) + "/" +
                                   std::to_string((v.total + prelude_page_size(state->session) - 1) / prelude_page_size(state->session))));
    }
    // Do not start even an empty editor composition in panel-only mode.
    // Withdraw a previous inline draft once on commit, reset or route change.
    const bool showInline = client && v.composing;
    if (state->sentInline != showInline || (showInline && !resultsOnly)) {
        state->sentInline = showInline;
        auto live = ic->watch();
        ic->updatePreedit();
        if (!live.isValid() || ic->property("preludeSession") != state) return;
    }
    if (!pending || inPanel) ic->updateUserInterface(UserInterfaceComponent::InputPanel);
}

class Engine final : public InputMethodEngine {
    Instance *instance_;
    std::unique_ptr<PreludeResources, decltype(&prelude_unload)> data_;
    FactoryFor<State> factory_;
    std::unique_ptr<HandlerTableEntry<EventHandler>> capabilities_, surrounding_, terminal_;
    TerminalFocusWatch focusWatch_;
    std::unique_ptr<EventSourceIO> focusChanged_;
#ifdef PRELUDE_EMBEDDED
    prelude::Preferences prefs_;
    prelude::CandidatePanel panel_{instance_, prefs_};
#endif
#ifdef PRELUDE_GUI
    SimpleAction settings_;
#endif

    State *makeState() {
        auto *state = new State(data_.get());
#ifdef PRELUDE_EMBEDDED
        state->configure(prefs_, true);
        state->panel = &panel_;
#endif
        return state;
    }

    void watchPrediction(InputContext *ic, State *state) {
        if (state->prediction || !instance_->isRunning()) return;
        int fd = prelude_watch_predictions(data_.get(), state->session);
        if (fd < 0) return;
        try {
            state->prediction = instance_->eventLoop().addIOEvent(fd, IOEventFlag::In,
                [this, live = ic->watch(), state](EventSource *, int, IOEventFlags) {
                    auto *ic = live.get();
                    if (!ic || ic->property("preludeSession") != state) return false;
                    if (!ic->hasFocus() || instance_->inputMethod(ic) != "prelude" ||
                        privacyOf(ic, state) != state->privacy) {
                        prelude_reset(state->session);
                        state->stopPrediction();
                        return false;
                    }
                    if (prelude_collect_prediction(state->session)) render(ic, state, false, true);
                    return true;
                });
        } catch (const EventLoopException &) {
            // A missing watch must leave a fully synchronous input method.
        }
        if (!state->prediction) state->stopPrediction();
    }

    void checkPrivacy(InputContext *ic, State *state) {
        const int privacy = privacyOf(ic, state);
        if (privacy != state->privacy) {
            state->privacy = privacy;
            state->keys = {};
            state->english = {};
            state->observed = {};
            state->pendingErase = false;
            prelude_privacy(state->session, privacy);
            state->stopPrediction();
            render(ic, state, false);
        }
    }
    // Qt can report the new surrounding text and immediately withdraw support
    // for range edits (e.g. a cursor-rectangle-only query). Let the widget
    // handle Backspace in that case. Resume suffix prediction only after a
    // subsequent update confirms the exact edit, cursor and preceding edge.
    void observeEnglish(InputContext *ic, State *state) {
        if (state->privacy != PRE_NORMAL || privacyOf(ic, state) != PRE_NORMAL) return;
        const char *raw = nullptr;
        PreludeView v{};
        if (prelude_english_edit(state->session, &raw) != PRE_EN_TYPING ||
            !prelude_view(state->session, &v) || !raw || !*raw) return;
        std::string_view prefix(raw);
        auto text = readSurrounding(ic, state);
        if (!text.available) return;
        if (state->pendingErase) {
            state->pendingErase = false;
            prefix.remove_suffix(1);
            if (!state->observed.matches(text, prefix, true) ||
                !prelude_key(state->session, PRE_ENGLISH_ERASED_BY_CLIENT, 0)) {
                resetState(ic);
                return;
            }
            state->english = {};
            prelude_view(state->session, &v);
            state->observedRevision = v.revision;
            render(ic, state, false);
            return;
        }
        state->observed.valid = !text.selected && text.before.ends_with(prefix) && prefix.size() <= 32;
        if (state->observed.valid) {
            state->observed.position = text.position - prefix.size();
            state->observed.edge = EnglishAnchor::fingerprint(
                std::string_view(text.before).substr(0, text.before.size() - prefix.size()));
            state->observedRevision = v.revision;
        }
    }
public:
    Engine(Instance *instance, PreludeResources *data)
        : instance_(instance), data_(data, prelude_unload),
          factory_([this](InputContext &) { return makeState(); }) {
#ifdef PRELUDE_GUI
        settings_.setShortText("Prelude");
        settings_.setIcon("prelude");
        settings_.connect<SimpleAction::Activated>([](InputContext *) { startProcess({PRELUDE_GUI}); });
        instance_->userInterfaceManager().registerAction("prelude-settings", &settings_);
#endif
#ifdef PRELUDE_EMBEDDED
        reloadConfig();
#endif
        instance_->inputContextManager().registerProperty("preludeSession", &factory_);
        if (focusWatch_.fd() >= 0) {
            focusChanged_ = instance_->eventLoop().addIOEvent(focusWatch_.fd(), IOEventFlag::In,
                [this](EventSource *, int, IOEventFlags) {
                    if (!focusWatch_.claimed()) return true;
                    auto *ic = instance_->lastFocusedInputContext();
                    if (!ic || !ic->hasFocus() || ic->inputPanel().empty()) return true;
#ifndef PRELUDE_EMBEDDED
                    if (instance_->inputMethod(ic) != "prelude") return true;
#endif
                    ic->reset();
                    return true;
                });
        }
        // Fcitx processes switch shortcuts before the engine's keyEvent.
        // Filter without accepting so the original event reaches the PTY.
        terminal_ = instance_->watchEvent(EventType::InputContextKeyEvent, EventWatcherPhase::PreInputMethod,
            [this](Event &event) {
                auto &key = static_cast<KeyEvent &>(event);
                auto *ic = key.inputContext();
                if (instance_->inputMethod(ic) != "prelude") {
#ifdef PRELUDE_EMBEDDED
                    if (prelude_tui_focused()) key.filter();
#endif
                    return;
                }
                auto *state = ic->propertyFor(&factory_);
                if (!prelude_tui_focused()) {
                    state->terminal = false;
                    return;
                }
                key.filter();
                if (!std::exchange(state->terminal, true))
                    resetState(ic);
            });
        capabilities_ = instance_->watchEvent(EventType::InputContextCapabilityChanged, EventWatcherPhase::Default,
            [this](Event &event) {
                auto *ic = static_cast<InputContextEvent &>(event).inputContext();
                if (ic->hasFocus() && instance_->inputMethod(ic) == "prelude")
                    checkPrivacy(ic, ic->propertyFor(&factory_));
            });
        surrounding_ = instance_->watchEvent(EventType::InputContextSurroundingTextUpdated, EventWatcherPhase::Default,
            [this](Event &event) {
                auto *ic = static_cast<InputContextEvent &>(event).inputContext();
                if (ic->hasFocus() && instance_->inputMethod(ic) == "prelude")
                    observeEnglish(ic, ic->propertyFor(&factory_));
            });
    }
#ifdef PRELUDE_GUI
    void activate(const InputMethodEntry &, InputContextEvent &event) override {
        auto *ic = event.inputContext();
        auto *state = ic->propertyFor(&factory_);
        checkPrivacy(ic, state);
        settings_.setShortText(panelLabel(state->session, "闻弦设置…"));
        ic->statusArea().addAction(StatusGroup::InputMethod, &settings_);
    }

#endif
#ifdef PRELUDE_EMBEDDED
    void reloadConfig() override {
        bool valid = false;
        auto next = prelude::Preferences::load(&valid);
        const bool shortcutsChanged = prefs_.shortcuts != next.shortcuts;
        if (!valid || (shortcutsChanged && !prelude_set_shortcuts(data_.get(), next.rows().c_str()))) {
            // On first startup we have no known-good privacy setting.
            if (!factory_.registered()) prefs_.privateMode = true;
            FCITX_WARN() << "Invalid Prelude settings, ignoring update";
            return;
        }
        const bool schemeChanged = prefs_.wubi != next.wubi;
        const bool appearanceChanged = prefs_.fontSize != next.fontSize || prefs_.theme != next.theme ||
                                       prefs_.style != next.style || prefs_.accent != next.accent;
        prefs_ = std::move(next);
        panel_.reload();
        if (!factory_.registered() || appearanceChanged) {
            // Keep the compatibility renderer for XIM, unsupported compositors
            // and clients which cannot place their own candidate window.
            if (auto *ui = instance_->addonManager().addon("classicui")) {
                RawConfig config;
                config["Theme"] = prelude::looks::theme(prefs_.style, prefs_.accent, prefs_.theme == 2);
                config["DarkTheme"] = prelude::looks::theme(prefs_.style, prefs_.accent, true);
                config["UseDarkTheme"] = prefs_.theme == 0 ? "True" : "False";
                config["UseAccentColor"] = "False";
                config["Font"] = "Sans " + std::to_string(prefs_.fontSize);
                ui->setConfig(config);
            }
        }
        if (!factory_.registered()) return;
        instance_->inputContextManager().foreach([&](InputContext *ic) {
            auto *state = ic->propertyFor(&factory_);
            state->configure(prefs_, schemeChanged);
            if (shortcutsChanged) prelude_reset(state->session);
            const auto privacy = privacyOf(ic, state);
            if (schemeChanged || shortcutsChanged || privacy != state->privacy) {
                state->privacy = privacy;
                prelude_privacy(state->session, state->privacy);
                state->english = {};
                state->observed = {};
                state->pendingErase = false;
                state->keys = {};
            }
            if (ic->hasFocus() && instance_->inputMethod(ic) == "prelude") {
                prelude_refresh(state->session);
                render(ic, state, false);
            }
            return true;
        });
    }
#endif
    void keyEvent(const InputMethodEntry &, KeyEvent &event) override {
        auto *ic = event.inputContext();
        auto *state = ic->propertyFor(&factory_);
        checkPrivacy(ic, state);
        if (state->privacy == PRE_SECURE) return;
        const auto raw = event.rawKey();
        if (event.isRelease() && raw.sym() != FcitxKey_Shift_L && raw.sym() != FcitxKey_Shift_R) return;
        prelude_privacy(state->session, state->privacy);
        if (state->pendingErase && !event.isRelease()) resetState(ic);
#ifdef PRELUDE_GUI
        if (!event.isRelease() && raw.sym()==FcitxKey_F10 && (raw.states().toInteger() & ~0x12u)==5u) {
            state->keys.shift=0;
            event.filterAndAccept();
            startProcess({PRELUDE_GUI});
            return;
        }
#endif
        PreludeView before{};
        prelude_view(state->session, &before);
        if (before.mode == PRE_PINYIN && raw.sym() >= FcitxKey_a && raw.sym() <= FcitxKey_z)
            watchPrediction(ic, state);
        bool typing = prelude_english_edit(state->session, nullptr) == PRE_EN_TYPING;
        prepareContext(state->session, state->english, raw.sym(), raw.states().toInteger(), event.isRelease(),
                       [&] { return readSurrounding(ic, state); });
        if (state->keys.dispatch(state->session, raw.sym(), raw.states().toInteger(), event.isRelease())) {
            event.filterAndAccept();
            PreludeView now{};
            prelude_view(state->session, &now);
            auto live = ic->watch();
            render(ic, state, true);
            if (live.isValid() && !now.composing && (now.mode != before.mode || now.punctuation != before.punctuation))
                instance_->showInputMethodInformation(ic);
        } else if (typing && ic->hasFocus() && !event.isRelease() && raw.sym() == FcitxKey_BackSpace &&
                   !(raw.states().toInteger() & ~0x12u) &&
                   state->english.erased(state->session, readSurrounding(ic, state))) {
            auto live = ic->watch();
            event.filterAndAccept();
            ic->deleteSurroundingText(-1, 1);
            if (live.isValid() && ic->property("preludeSession") == state) render(ic, state, false);
        } else if (typing && !event.isRelease() && raw.sym() == FcitxKey_BackSpace &&
                   !(raw.states().toInteger() & ~0x12u) && state->observed.valid &&
                   state->observedRevision == before.revision && ic->hasFocus()) {
            state->pendingErase = true;
        } else if (!event.isRelease() && !before.composing && !raw.isModifier()) {
            // The application may delete, replace or move away from our last
            // commit without supplying new surrounding text (Qt, XIM).
            // Do not let an old editor prefix keep reordering the next word.
            resetState(ic);
        }
    }
    void resetState(InputContext *ic) {
        auto *state = ic->propertyFor(&factory_);
        state->keys = {};
        state->english = {};
        state->observed = {};
        state->pendingErase = false;
        prelude_reset(state->session);
        render(ic, state, false);
    }
    void reset(const InputMethodEntry &, InputContextEvent &event) override { resetState(event.inputContext()); }
    void deactivate(const InputMethodEntry &, InputContextEvent &event) override {
        auto *ic = event.inputContext();
        auto *state = ic->propertyFor(&factory_);
        if (event.type() == EventType::InputContextSwitchInputMethod && ic->hasFocus() &&
            state->privacy == PRE_NORMAL && privacyOf(ic, state) == PRE_NORMAL) {
            auto reason = static_cast<InputContextSwitchInputMethodEvent &>(event).reason();
            using Reason = InputMethodSwitchedReason;
            // A capability change may mean a different field. Only handle
            // unambiguous user actions while the original client has focus.
            unsigned key = 0;
            if (reason == Reason::Trigger || reason == Reason::Deactivate)
                key = PRE_CLOSE;
            // The default alternative trigger is solo Shift. Fcitx can
            // consume it before the engine sees KeyRelease and switch to
            // the system layout. Match the engine's own Shift behaviour.
            if (reason == Reason::AltTrigger || reason == Reason::Enumerate || reason == Reason::GroupChange)
                key = PRE_SWITCH_OUT;
            if (key && prelude_key(state->session, key, 0)) {
                auto live = ic->watch();
                render(ic, state, true);
                if (!live.isValid() || ic->property("preludeSession") != state) return;
            }
        }
        state->stopPrediction();
        resetState(ic);
    }
    std::string subMode(const InputMethodEntry &, InputContext &ic) override {
        PreludeView v{};
        prelude_view(ic.propertyFor(&factory_)->session, &v);
        return modeName(v, ic.propertyFor(&factory_)->session);
    }
};

class Factory final : public AddonFactory {
    AddonInstance *create(AddonManager *manager) override {
        auto *data = prelude_load_user(PRELUDE_DATA_DIR, nullptr);
        if (!data) {
            FCITX_ERROR() << "Cannot load Prelude resources in " << PRELUDE_DATA_DIR;
            return nullptr;
        }
        return new Engine(manager->instance(), data);
    }
};
} // namespace

#ifdef PRELUDE_EMBEDDED
FCITX_ADDON_FACTORY_V2(prelude, Factory)
#else
FCITX_ADDON_FACTORY(Factory)
#endif
