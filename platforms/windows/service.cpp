#include "input.h"
#include "preedit.h"
#include <functional>
#include <shellapi.h>
#include <mutex>
#include <string_view>

namespace prelude {
// One immutable dictionary per process while any TSF thread needs it.
static std::shared_ptr<PreludeResources> resources() {
    static std::mutex mutex;
    static std::weak_ptr<PreludeResources> current;
    std::lock_guard guard(mutex);
    auto data = current.lock();
    if (!data) {
        auto dll = path();
        auto sep = dll.rfind(L'\\');
        if (sep == std::wstring::npos) return {};
        auto folder = utf8(dll.substr(0, sep) + L"\\data");
        data.reset(prelude_load_user(folder.c_str(),nullptr), prelude_unload);
        current = data;
    }
    return data;
}

namespace {
constexpr unsigned OpenSettings = 1001, PasteMenu = 1002;
bool openSettings() {
    const auto dll = path();
    const auto index = dll.rfind(L'\\');
    if (index == std::wstring::npos) return false;
    const auto program = dll.substr(0, index + 1) + L"PreludeSettings.exe";
    return reinterpret_cast<INT_PTR>(ShellExecuteW(nullptr, L"open", program.c_str(), nullptr, nullptr, SW_SHOWNORMAL)) > 32;
}

std::string clipboardText() {
    if (!OpenClipboard(nullptr)) return {};
    struct Close { ~Close() { CloseClipboard(); } } close;
    auto handle = GetClipboardData(CF_UNICODETEXT);
    if (!handle) return {};
    const auto limit = std::min<size_t>(16385, GlobalSize(handle) / sizeof(wchar_t));
    const auto *p = static_cast<const wchar_t *>(GlobalLock(handle));
    if (!p) return {};
    struct Unlock { HANDLE h; ~Unlock() { GlobalUnlock(h); } } unlock{handle};
    const auto *end = std::find(p, p + limit, L'\0');
    return end == p + limit ? std::string{} : utf8(std::wstring(p, end));
}
}
struct Transaction;

class Service final : public ITfTextInputProcessor, public ITfKeyEventSink,
                      public ITfThreadMgrEventSink, public ITfTextEditSink, public ITfCompositionSink,
                      public PanelHost, public Object {
    ComPtr<ITfKeystrokeMgr> keyboard;
    ComPtr<ITfSource> events, edits;
    ComPtr<ITfContext> context;
    DWORD eventCookie = TF_INVALID_COOKIE, editCookie = TF_INVALID_COOKIE;
    TfClientId client = 0;
    std::shared_ptr<PreludeResources> data;
    std::unique_ptr<PreludeSession, decltype(&prelude_destroy)> session{nullptr, prelude_destroy};
    bool shift = false, ownEdit = false;
    bool englishAnchored = false, pendingBackspace = false;
    size_t englishEdge = 0;
    Draft draft;
    Panel panel{*this};

    static size_t edge(std::string_view text) {
        return std::hash<std::string_view>{}(text.substr(text.size()>24 ? text.size()-24 : 0));
    }

    void withdraw();
    void cancel() {
        shift = ownEdit = englishAnchored = pendingBackspace = false;
        panel.hide();
        prelude_reset(session.get());
        if (draft.span) withdraw();
    }

    void focus(ITfContext *ctx) {
        if (ctx == context.Get()) return;
        cancel();
        if (edits && editCookie != TF_INVALID_COOKIE) edits->UnadviseSink(editCookie);
        editCookie = TF_INVALID_COOKIE;
        edits.Reset();
        context = ctx;
        if (ctx && SUCCEEDED(ctx->QueryInterface(IID_ITfSource, &edits)))
            edits->AdviseSink(IID_ITfTextEditSink, static_cast<ITfTextEditSink *>(this), &editCookie);
    }

    bool process(Key key, bool async = false);

    HRESULT keyboardEvent(ITfContext *ctx, WPARAM vk, LPARAM lp, BOOL *eaten, bool up, bool test) {
        if (!eaten) return E_POINTER;
        *eaten = FALSE;
        if (!keyboard || !ctx || disabled(ctx)) {
            focus(nullptr);
            return S_OK;
        }
        focus(ctx);
        unsigned mods = modifiers();
        Key key;
        if (up) {
            if (!shiftKey(vk) || !shift) return S_OK;
            if (!test || (mods & ~PRE_SHIFT)) shift = false;
            if (mods & ~PRE_SHIFT) return S_OK;
            key.code = PRE_TOGGLE;
        } else if (shiftKey(vk)) {
            // Leave Shift down visible to the application. Any intervening
            // keydown cancels the toggle, even if it is passed through.
            if (!(lp & (1L << 30))) shift = !(mods & ~PRE_SHIFT);
            return S_OK;
        } else {
            shift = false;
            if (mods == (PRE_CTRL | PRE_SHIFT) && (vk == VK_F10 || vk == VK_F11)) {
                if (lp & (1L << 30)) return S_OK;
                key.code = vk == VK_F10 ? OpenSettings : PasteMenu;
            } else key = {translate(vk, lp, mods), mods};
            // A test may be repeated or not followed by KeyDown. This
            // only requests verification at the next real editor change.
            pendingBackspace = englishAnchored && key.code == PRE_BACKSPACE && !(mods & ~PRE_CAPS);
        }
        if (!key.code) return S_OK;
        try {
            if (!session) {
                data = resources();
                session.reset(prelude_create(data.get(), 0));
            }
            if (!session) return S_OK;
            if (test) prelude_refresh(session.get());
            if (key.code == OpenSettings || (key.code == PasteMenu && prelude_can_paste(session.get())) ||
                prelude_test(session.get(), key.code, key.modifiers))
                *eaten = test || process(key);
        } catch (...) { cancel(); }
        return S_OK;
    }

    bool wordAtCaret(TfEditCookie ec, ITfRange *selection, std::string_view prefix) const {
        if (!prelude_can_context(session.get())) return false;
        BOOL empty = FALSE;
        if (FAILED(selection->IsEmpty(ec, &empty)) || !empty) return false;
        auto now = preceding(ec, selection);
        return now.ends_with(prefix) &&
               edge(std::string_view(now).substr(0,now.size()-prefix.size())) == englishEdge;
    }

    // The host handled Backspace. Only continue suggesting when the read
    // lock confirms exactly one letter was removed from the same word.
    bool afterBackspace(ITfContext *ctx, TfEditCookie ec) {
        auto *s = session.get();
        const char *raw = nullptr;
        if (prelude_english_edit(s, &raw) != PRE_EN_TYPING) return false;
        std::string prefix(raw);
        if (prefix.size() < 2 || prefix.size() > 32) return false;
        prefix.pop_back();
        TF_SELECTION current{};
        ULONG fetched = 0;
        if (FAILED(ctx->GetSelection(ec, TF_DEFAULT_SELECTION, 1, &current, &fetched)) ||
            fetched != 1 || !current.range) return false;
        ComPtr<ITfRange> range;
        range.Attach(current.range);
        if (privacy(ctx, ec, range.Get()) != PRE_NORMAL || s != session.get()) return false;
        prelude_privacy(s, PRE_NORMAL);
        if (!wordAtCaret(ec, range.Get(), prefix)) return false;
        auto point = caret(ctx, ec, range.Get());
        PreludeView after{};
        return context.Get() == ctx && s == session.get() && prelude_key(s, PRE_ENGLISH_ERASED, 0) &&
               prelude_view(s, &after) && panel.show(s, after, point, false);
    }

    friend struct Transaction;
    HRESULT edit(ITfContext *ctx, TfEditCookie ec, Key key) {
        if (!session || ctx != context.Get() || disabled(ctx)) return S_FALSE;
        TF_SELECTION selected{};
        ULONG fetched = 0;
        HRESULT hr = ctx->GetSelection(ec, TF_DEFAULT_SELECTION, 1, &selected, &fetched);
        if (FAILED(hr) || fetched != 1 || !selected.range) {
            cancel();
            return S_FALSE;
        }
        ComPtr<ITfRange> range;
        range.Attach(selected.range);
        int level = privacy(ctx, ec, range.Get());
        if (!session || ctx != context.Get()) return S_FALSE;
        if (level == PRE_SECURE) {
            cancel();
            return S_FALSE;
        }
        auto *s = session.get();
        if (key.code == OpenSettings) return openSettings() ? S_OK : S_FALSE;
        prelude_privacy(s, level);
        std::string clip;
        if (key.code == PasteMenu) {
            if (!prelude_can_paste(s)) return S_FALSE;
            clip = clipboardText();
            if (clip.empty() || s != session.get() || ctx != context.Get()) return S_FALSE;
        }
        PreludeView before{}, after{};
        prelude_view(s, &before);
        if (key.revision && key.revision != before.revision) return S_FALSE;
        bool typing = prelude_english_edit(s, nullptr) == PRE_EN_TYPING;
        bool start = !typing && before.mode == PRE_ENGLISH_PREDICT && key.pick < 0 &&
                     !(key.modifiers & PRE_CTRL) && ((key.code >= 'A' && key.code <= 'Z') ||
                                                   (key.code >= 'a' && key.code <= 'z'));
        if (start) englishAnchored = false;
        if (!before.composing && (!before.count || start) && !typing && prelude_can_context(s) &&
            before.mode != PRE_ENGLISH && key.pick < 0 && !(key.modifiers & PRE_CTRL) &&
            key.code > ' ' && key.code <= '~') {
            bool readable = false;
            auto text = preceding(ec, range.Get(), &readable);
            if (context.Get() != ctx || s != session.get()) return S_FALSE;
            prelude_context(s, text.c_str());
            if (start && readable) {
                englishEdge = edge(text);
                englishAnchored = true;
                prelude_english_anchor(s);
            }
        }
        auto point = caret(ctx, ec, range.Get());
        if (context.Get() != ctx || s != session.get()) return S_FALSE;
        bool accepted = key.code == PasteMenu ? prelude_clipboard(s, clip.c_str())
                                      : key.pick >= 0 ? prelude_choose(s, key.revision, key.pick)
                                      : prelude_key(s, key.code, key.modifiers);
        if (!accepted || !prelude_view(s, &after)) return S_FALSE;
        // English is already in the document. Only conversion methods may
        // request a temporary TSF mark, and only in normal editable fields.
        bool committing = *after.commit;
        const bool mark = level == PRE_NORMAL && inlineDraft(s, after);
        const auto expected = after.revision;
        auto current = [&] {
            return ctx == context.Get() && s == session.get() && prelude_view(s, &after) &&
                   after.revision == expected;
        };
        const bool replacing = draft.span && (committing || !mark);
        if (replacing) {
            ownEdit = true;
            if (!draft.finish(ctx, ec, wide(after.commit))) {
                cancel();
                return S_OK;
            }
            if (!current()) return S_OK;
            if (committing) prelude_acknowledge(s, expected);
        }
        if (committing && !replacing) {
            auto text = wide(after.commit);
            const char *raw = nullptr;
            int change = prelude_english_edit(s, &raw);
            std::string prefix(raw);
            auto revision = after.revision;
            if (change >= PRE_EN_APPEND && !prefix.empty() && englishAnchored) {
                if (!wordAtCaret(ec, range.Get(), prefix) ||
                    ctx != context.Get() || s != session.get()) {
                    cancel();
                    return S_OK;
                }
            }
            if (change == PRE_EN_REPLACE) {
                // Move a clone, never the user's selection. Verify the
                // exact bounded range under this TSF write lock.
                ComPtr<ITfRange> word;
                LONG moved = 0;
                WCHAR original[32]{};
                ULONG n = 0;
                if (!englishAnchored || prefix.empty() || prefix.size()>std::size(original) ||
                    FAILED(range->Clone(&word)) || !word ||
                    FAILED(word->ShiftStart(ec, -LONG(prefix.size()), &moved, nullptr)) ||
                    moved != -LONG(prefix.size()) ||
                    FAILED(word->GetText(ec, 0, original, ULONG(std::size(original)), &n)) ||
                    n != prefix.size() || std::wstring(original,n) != wide(prefix.c_str()) ||
                    ctx != context.Get() || s != session.get()) {
                    cancel();
                    return S_OK;
                }
                ownEdit = true;
                hr = word->SetText(ec, 0, text.data(), LONG(text.size()));
                if (SUCCEEDED(hr) && SUCCEEDED(word->Collapse(ec, TF_ANCHOR_END))) {
                    TF_SELECTION end{word.Get(), {TF_AE_END, FALSE}};
                    ctx->SetSelection(ec, 1, &end);
                }
            } else {
                ComPtr<ITfInsertAtSelection> insert;
                hr = ctx->QueryInterface(IID_ITfInsertAtSelection, &insert);
                if (SUCCEEDED(hr)) {
                    ownEdit = true;
                    hr = insert->InsertTextAtSelection(ec, TF_IAS_NOQUERY, text.data(), LONG(text.size()), nullptr);
                }
            }
            if (FAILED(hr)) {
                cancel();
                return S_FALSE;
            }
            if (ctx != context.Get() || !prelude_view(session.get(), &after) || after.revision != revision)
                return S_OK;
            prelude_acknowledge(s, revision);
        }
        if (mark) {
            // A Wubi boundary can commit one word and start another in a
            // single edit. Obtain the new insertion point in that case.
            if (committing) {
                TF_SELECTION next{};
                range.Reset();
                if (SUCCEEDED(ctx->GetSelection(ec, TF_DEFAULT_SELECTION, 1, &next, &fetched)) &&
                    fetched == 1) range.Attach(next.range);
            }
            if (range && (draft.span || draft.start(ctx, ec, range.Get(), this))) {
                if (!current()) return S_OK;
                ownEdit = true;
                if (!draft.write(ctx, ec, wide(after.preedit), after.cursor)) {
                    cancel();
                    return S_OK;
                }
                if (!current()) return S_OK;
            }
        }
        if (!panel.show(s, after, point, before.mode != after.mode || before.punctuation != after.punctuation)) {
            cancel();
            if (!committing) return S_FALSE;
        }
        return S_OK;
    }

public:
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid == IID_IUnknown || iid == IID_ITfTextInputProcessor)
            *out = static_cast<ITfTextInputProcessor *>(this);
        else if (iid == IID_ITfKeyEventSink) *out = static_cast<ITfKeyEventSink *>(this);
        else if (iid == IID_ITfThreadMgrEventSink) *out = static_cast<ITfThreadMgrEventSink *>(this);
        else if (iid == IID_ITfTextEditSink) *out = static_cast<ITfTextEditSink *>(this);
        else if (iid == IID_ITfCompositionSink) *out = static_cast<ITfCompositionSink *>(this);
        else return E_NOINTERFACE;
        AddRef();
        return S_OK;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++refs; }
    ULONG STDMETHODCALLTYPE Release() override {
        ULONG left = --refs;
        if (!left) delete this;
        return left;
    }
    HRESULT STDMETHODCALLTYPE Activate(ITfThreadMgr *manager, TfClientId id) override {
        if (!manager || keyboard) return E_INVALIDARG;
        client = id;
        HRESULT hr = manager->QueryInterface(IID_ITfSource, &events);
        if (SUCCEEDED(hr))
            hr = events->AdviseSink(IID_ITfThreadMgrEventSink, static_cast<ITfThreadMgrEventSink *>(this), &eventCookie);
        if (SUCCEEDED(hr)) hr = manager->QueryInterface(IID_ITfKeystrokeMgr, &keyboard);
        if (SUCCEEDED(hr)) {
            hr = keyboard->AdviseKeyEventSink(id, this, TRUE);
            if (FAILED(hr)) keyboard.Reset();
        }
        if (FAILED(hr)) Deactivate();
        return hr;
    }
    HRESULT STDMETHODCALLTYPE Deactivate() override {
        focus(nullptr);
        if (keyboard) keyboard->UnadviseKeyEventSink(client);
        if (events && eventCookie != TF_INVALID_COOKIE) events->UnadviseSink(eventCookie);
        keyboard.Reset();
        events.Reset();
        eventCookie = TF_INVALID_COOKIE;
        session.reset();
        data.reset();
        return S_OK;
    }

    HRESULT STDMETHODCALLTYPE OnTestKeyDown(ITfContext *c, WPARAM w, LPARAM l, BOOL *e) override {
        return keyboardEvent(c, w, l, e, false, true);
    }
    HRESULT STDMETHODCALLTYPE OnTestKeyUp(ITfContext *c, WPARAM w, LPARAM l, BOOL *e) override {
        return keyboardEvent(c, w, l, e, true, true);
    }
    HRESULT STDMETHODCALLTYPE OnKeyDown(ITfContext *c, WPARAM w, LPARAM l, BOOL *e) override {
        return keyboardEvent(c, w, l, e, false, false);
    }
    HRESULT STDMETHODCALLTYPE OnKeyUp(ITfContext *c, WPARAM w, LPARAM l, BOOL *e) override {
        return keyboardEvent(c, w, l, e, true, false);
    }
    HRESULT STDMETHODCALLTYPE OnPreservedKey(ITfContext *, REFGUID, BOOL *e) override {
        if (!e) return E_POINTER;
        *e = FALSE;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnSetFocus(BOOL foreground) override {
        if (!foreground) focus(nullptr);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnSetFocus(ITfDocumentMgr *, ITfDocumentMgr *) override {
        focus(nullptr);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnPushContext(ITfContext *) override { focus(nullptr); return S_OK; }
    HRESULT STDMETHODCALLTYPE OnPopContext(ITfContext *c) override {
        if (context.Get() == c) focus(nullptr);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnInitDocumentMgr(ITfDocumentMgr *) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE OnUninitDocumentMgr(ITfDocumentMgr *) override { return S_OK; }
    HRESULT STDMETHODCALLTYPE OnCompositionTerminated(TfEditCookie ec, ITfComposition *span) override {
        if (span && span == draft.span.Get()) {
            auto ended = std::exchange(draft, {});
            ended.write(nullptr, ec, {});
            cancel();
        }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE OnEndEdit(ITfContext *c, TfEditCookie ec, ITfEditRecord *record) override {
        BOOL moved = FALSE;
        if (c != context.Get()) return S_OK;
        bool verify = pendingBackspace, own = ownEdit;
        ownEdit = pendingBackspace = false;
        if (!own && record && SUCCEEDED(record->GetSelectionStatus(&moved)) && moved) {
            try {
                if (!verify || !afterBackspace(c, ec)) cancel();
            } catch (...) { cancel(); }
        }
        return S_OK;
    }
    void clicked(Key key) override { process(key, true); }
};

struct Transaction final : ITfEditSession, Object {
    ComPtr<Service> owner;
    ComPtr<ITfContext> ctx;
    Key key;
    Draft retired;
    Transaction(Service *s, ITfContext *c, Key k) : owner(s), ctx(c), key(k) {}
    explicit Transaction(Draft d) : retired(std::move(d)) {}
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid != IID_IUnknown && iid != IID_ITfEditSession) return E_NOINTERFACE;
        *out = static_cast<ITfEditSession *>(this);
        AddRef();
        return S_OK;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++refs; }
    ULONG STDMETHODCALLTYPE Release() override {
        ULONG left = --refs;
        if (!left) delete this;
        return left;
    }
    HRESULT STDMETHODCALLTYPE DoEditSession(TfEditCookie ec) override {
        if (!owner) return retired.span && retired.finish(nullptr, ec) ? S_OK : S_FALSE;
        try { return owner->edit(ctx.Get(), ec, key); }
        catch (...) { owner->cancel(); return E_OUTOFMEMORY; }
    }
};

void Service::withdraw() {
    // OnEndEdit is read-only. The cleanup may run later, so give it only
    // the old composition, never the next editor or its selection.
    auto old = std::exchange(draft, {});
    if (!context) return;
    auto *request = new (std::nothrow) Transaction(std::move(old));
    if (!request) return;
    HRESULT result = E_FAIL;
    context->RequestEditSession(client, request, TF_ES_READWRITE | TF_ES_ASYNCDONTCARE, &result);
    request->Release();
}

bool Service::process(Key key, bool async) {
    if (!context) return false;
    auto *request = new (std::nothrow) Transaction(this, context.Get(), key);
    if (!request) return false;
    HRESULT result = E_FAIL;
    auto hr = context->RequestEditSession(client, request, TF_ES_READWRITE | (async ? TF_ES_ASYNC : TF_ES_SYNC), &result);
    request->Release();
    if (!async && (FAILED(hr) || FAILED(result))) cancel();
    return SUCCEEDED(hr) && result == S_OK;
}

HRESULT createService(REFIID iid, void **out) {
    auto *service = new (std::nothrow) Service;
    if (!service) return E_OUTOFMEMORY;
    HRESULT hr = service->QueryInterface(iid, out);
    service->Release();
    return hr;
}
} // namespace prelude
