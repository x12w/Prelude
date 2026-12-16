#include "input.h"
#include <mutex>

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

struct Transaction;

class Service final : public ITfTextInputProcessor, public ITfKeyEventSink,
                      public ITfThreadMgrEventSink, public ITfTextEditSink,
                      public PanelHost, public Object {
    ComPtr<ITfKeystrokeMgr> keyboard;
    ComPtr<ITfSource> events, edits;
    ComPtr<ITfContext> context;
    DWORD eventCookie = TF_INVALID_COOKIE, editCookie = TF_INVALID_COOKIE;
    TfClientId client = 0;
    std::shared_ptr<PreludeResources> data;
    std::unique_ptr<PreludeSession, decltype(&prelude_destroy)> session{nullptr, prelude_destroy};
    bool shift = false, ownEdit = false;
    Panel panel{*this};

    void cancel() {
        shift = ownEdit = false;
        panel.hide();
        prelude_reset(session.get());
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
            key = {translate(vk, lp, mods), mods};
        }
        if (!key.code) return S_OK;
        try {
            if (!session) {
                data = resources();
                session.reset(prelude_create(data.get(), 0));
            }
            if (prelude_test(session.get(), key.code, key.modifiers))
                *eaten = test || process(key);
        } catch (...) { cancel(); }
        return S_OK;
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
        prelude_privacy(s, level);
        PreludeView before{}, after{};
        prelude_view(s, &before);
        if (key.revision && key.revision != before.revision) return S_FALSE;
        if (!before.composing && !before.count && level == PRE_NORMAL && before.mode != PRE_ENGLISH &&
            key.code <= '~') {
            auto text = preceding(ec, range.Get());
            if (context.Get() != ctx || s != session.get()) return S_FALSE;
            prelude_context(s, text.c_str());
        }
        auto point = caret(ctx, ec, range.Get());
        if (context.Get() != ctx || s != session.get()) return S_FALSE;
        bool accepted = key.pick >= 0 ? prelude_choose(s, key.revision, key.pick)
                                      : prelude_key(s, key.code, key.modifiers);
        if (!accepted || !prelude_view(s, &after)) return S_FALSE;
        // Keep composition out of the document until confirmation. No raw
        // pinyin is left behind in the application on cancel or focus loss.
        bool committing = *after.commit;
        if (committing) {
            auto text = wide(after.commit);
            ComPtr<ITfInsertAtSelection> insert;
            hr = ctx->QueryInterface(IID_ITfInsertAtSelection, &insert);
            if (SUCCEEDED(hr)) {
                ownEdit = true;
                hr = insert->InsertTextAtSelection(ec, TF_IAS_NOQUERY, text.data(), LONG(text.size()), nullptr);
            }
            if (FAILED(hr)) {
                cancel();
                return S_FALSE;
            }
            auto revision = after.revision;
            if (ctx != context.Get() || !prelude_view(session.get(), &after) || after.revision != revision)
                return S_OK;
        }
        if (!panel.show(after, point, before.mode != after.mode || before.punctuation != after.punctuation)) {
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
    HRESULT STDMETHODCALLTYPE OnEndEdit(ITfContext *c, TfEditCookie, ITfEditRecord *record) override {
        BOOL moved = FALSE;
        if (c == context.Get() && !ownEdit && record && SUCCEEDED(record->GetSelectionStatus(&moved)) && moved)
            cancel();
        ownEdit = false;
        return S_OK;
    }
    void clicked(Key key) override { process(key, true); }
};

struct Transaction final : ITfEditSession, Object {
    ComPtr<Service> owner;
    ComPtr<ITfContext> ctx;
    Key key;
    Transaction(Service *s, ITfContext *c, Key k) : owner(s), ctx(c), key(k) {}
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
        try { return owner->edit(ctx.Get(), ec, key); }
        catch (...) { owner->cancel(); return E_OUTOFMEMORY; }
    }
};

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
