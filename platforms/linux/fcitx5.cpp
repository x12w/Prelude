#include <fcitx-utils/utf8.h>
#include <fcitx-utils/trackableobject.h>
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
#define XK(name) FcitxKey_##name
#include "keys.h"

namespace {
using namespace fcitx;

struct State final : InputContextProperty {
    explicit State(PreludeResources *data) : session(prelude_create(data, 0)) {}
    ~State() override { prelude_destroy(session); }
    PreludeSession *session;
    LinuxKeys keys;
    EnglishAnchor english;
    int privacy = PRE_NORMAL;
};

int privacyOf(InputContext *ic) {
    const auto flags = ic->capabilityFlags();
    if (flags.testAny(CapabilityFlags(CapabilityFlag::Password) | CapabilityFlag::Disable |
                      CapabilityFlag::Digit | CapabilityFlag::Number | CapabilityFlag::Dialable))
        return PRE_SECURE;
    return flags.test(CapabilityFlag::Sensitive) ? PRE_PRIVATE : PRE_NORMAL;
}

Surrounding readSurrounding(InputContext *ic, State *state) {
    if (state->privacy != PRE_NORMAL ||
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

void render(InputContext *ic, State *state, bool deliver);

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
            ic->property("preludeSession") != state_ || !ic->hasFocus() || privacyOf(ic) != state_->privacy) return;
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
        if (keepAlive.get() == this && ic->hasFocus() && privacyOf(ic) == state_->privacy && prelude_view(state_->session, &v)
            && v.revision == revision_ && prelude_key(state_->session, key, 0))
            render(ic, state_, false);
    }
public:
    Page(InputContext *ic, State *state, const PreludeView &v)
        : ic_(ic->watch()), state_(state), revision_(v.revision), page_(v.page),
          pages_((v.total + PRE_PAGE_SIZE - 1) / PRE_PAGE_SIZE) {
        setPageSize(PRE_PAGE_SIZE);
        if (v.mode == PRE_ENGLISH_PREDICT)
            setLabels(std::vector<std::string>(PRE_PAGE_SIZE, ""));
        else
            setLabels({"1. ", "2. ", "3. ", "4. ", "5. ", "6. ", "7. ", "8. ", "9. "});
        setLayoutHint(CandidateLayoutHint::Horizontal);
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

void render(InputContext *ic, State *state, bool deliver) {
    PreludeView v{};
    if (!prelude_view(state->session, &v)) return;
    auto &panel = ic->inputPanel();
    panel.reset();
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
    }
    if (v.composing) {
        Text preedit(v.preedit, TextFormatFlags(TextFormatFlag::Underline) | TextFormatFlag::DontCommit);
        preedit.setCursor(utf8::ncharByteLength(v.preedit, v.cursor));
        if (ic->capabilityFlags().test(CapabilityFlag::Preedit)) panel.setClientPreedit(preedit);
        else panel.setPreedit(preedit);
    }
    if (v.count) {
        panel.setCandidateList(std::make_unique<Page>(ic, state, v));
        if (v.total > PRE_PAGE_SIZE)
            panel.setAuxDown(Text(std::to_string(v.page + 1) + "/" +
                                   std::to_string((v.total + PRE_PAGE_SIZE - 1) / PRE_PAGE_SIZE)));
    }
    ic->updatePreedit();
    ic->updateUserInterface(UserInterfaceComponent::InputPanel);
}

class Engine final : public InputMethodEngine {
    Instance *instance_;
    std::unique_ptr<PreludeResources, decltype(&prelude_unload)> data_;
    FactoryFor<State> factory_;
    std::unique_ptr<HandlerTableEntry<EventHandler>> capabilities_;

    void checkPrivacy(InputContext *ic, State *state) {
        const int privacy = privacyOf(ic);
        if (privacy != state->privacy) {
            state->privacy = privacy;
            state->keys = {};
            prelude_privacy(state->session, privacy);
            render(ic, state, false);
        }
    }
public:
    Engine(Instance *instance, PreludeResources *data)
        : instance_(instance), data_(data, prelude_unload),
          factory_([this](InputContext &) { return new State(data_.get()); }) {
        instance_->inputContextManager().registerProperty("preludeSession", &factory_);
        capabilities_ = instance_->watchEvent(EventType::InputContextCapabilityChanged, EventWatcherPhase::Default,
            [this](Event &event) {
                auto *ic = static_cast<InputContextEvent &>(event).inputContext();
                if (ic->hasFocus() && instance_->inputMethod(ic) == "prelude")
                    checkPrivacy(ic, ic->propertyFor(&factory_));
            });
    }
    void keyEvent(const InputMethodEntry &, KeyEvent &event) override {
        auto *ic = event.inputContext();
        auto *state = ic->propertyFor(&factory_);
        checkPrivacy(ic, state);
        if (state->privacy == PRE_SECURE) return;
        const auto raw = event.rawKey();
        PreludeView before{};
        prelude_view(state->session, &before);
        bool typing = prelude_english_edit(state->session, nullptr) == PRE_EN_TYPING;
        if (needsContext(before, typing, raw.sym(), raw.states().toInteger(), event.isRelease())) {
            auto text = readSurrounding(ic, state);
            if (text.available) prelude_context(state->session, text.before.c_str());
            if (before.mode == PRE_ENGLISH_PREDICT && raw.sym() != ';') state->english.start(state->session, text);
        }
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
        } else if (!event.isRelease() && (before.count || typing) && !before.composing && !raw.isModifier()) {
            resetState(ic);
        }
    }
    void resetState(InputContext *ic) {
        auto *state = ic->propertyFor(&factory_);
        state->keys = {};
        prelude_reset(state->session);
        render(ic, state, false);
    }
    void reset(const InputMethodEntry &, InputContextEvent &event) override { resetState(event.inputContext()); }
    void deactivate(const InputMethodEntry &, InputContextEvent &event) override {
        auto *ic = event.inputContext();
        auto *state = ic->propertyFor(&factory_);
        if (event.type() == EventType::InputContextSwitchInputMethod && ic->hasFocus() &&
            state->privacy == PRE_NORMAL && privacyOf(ic) == PRE_NORMAL) {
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
        resetState(ic);
    }
    std::string subMode(const InputMethodEntry &, InputContext &ic) override {
        PreludeView v{};
        prelude_view(ic.propertyFor(&factory_)->session, &v);
        return modeName(v);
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

FCITX_ADDON_FACTORY(Factory)
