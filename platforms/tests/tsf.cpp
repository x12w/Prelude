// Drive the real in-process TSF DLL without installing it or changing the
// machine's input profile. The small test host can also deny an edit lock.
#include <initguid.h>
#include "win.h"
#include <sddl.h>
#include <bit>
#include <filesystem>
#include <fstream>
#include <cstdio>
#include <cstdlib>
using namespace prelude;
#define CHECK(x) do { if (!(x)) { std::fprintf(stderr, "Failed line %d: %s\n", __LINE__, #x); std::exit(1); } } while (0)

struct Host final : ITfThreadMgr, ITfKeystrokeMgr, ITfContext, ITfInsertAtSelection,
                    ITfContextComposition, ITfComposition,
                    ITfRange, ITfSource, ITfInputScope, ITfReadOnlyProperty, ITfEditRecord {
    ULONG refs = 1;
    ComPtr<ITfKeyEventSink> keys;
    ComPtr<IUnknown> threadSink, editSink;
    ComPtr<ITfEditSession> pending;
    ComPtr<ITfCompositionSink> composing;
    size_t draftStart = 0;
    bool reject = false, defer = false;
    std::wstring text;
    size_t rangeStart = 0;
    bool selection = false;
    bool locked = false, readonly = false;
    InputScope scope = IS_DEFAULT;
    int reads = 0, writes = 0;

    ULONG STDMETHODCALLTYPE AddRef() override { return ++refs; }
    ULONG STDMETHODCALLTYPE Release() override { return --refs; }
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **out) override {
        *out = nullptr;
        if (iid == IID_ITfThreadMgr || iid == IID_IUnknown) *out = static_cast<ITfThreadMgr *>(this);
        else if (iid == IID_ITfKeystrokeMgr) *out = static_cast<ITfKeystrokeMgr *>(this);
        else if (iid == IID_ITfInsertAtSelection) *out = static_cast<ITfInsertAtSelection *>(this);
        else if (iid == IID_ITfContextComposition) *out = static_cast<ITfContextComposition *>(this);
        else if (iid == IID_ITfComposition) *out = static_cast<ITfComposition *>(this);
        else if (iid == IID_ITfInputScope) *out = static_cast<ITfInputScope *>(this);
        else if (iid == IID_ITfSource) *out = static_cast<ITfSource *>(this);
        else return E_NOINTERFACE;
        AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE AdviseSink(REFIID iid, IUnknown *sink, DWORD *cookie) override {
        *cookie = iid == IID_ITfThreadMgrEventSink ? 1 : 2;
        (*cookie == 1 ? threadSink : editSink) = sink;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE UnadviseSink(DWORD cookie) override {
        (cookie == 1 ? threadSink : editSink).Reset();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE AdviseKeyEventSink(TfClientId, ITfKeyEventSink *sink, BOOL) override {
        keys = sink;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE UnadviseKeyEventSink(TfClientId) override { keys.Reset(); return S_OK; }
    HRESULT STDMETHODCALLTYPE RequestEditSession(TfClientId, ITfEditSession *e, DWORD flags, HRESULT *out) override {
        if (locked) return E_ACCESSDENIED;
        if ((flags & TF_ES_ASYNC) || (defer && !(flags & TF_ES_SYNC))) {
            pending = e;
            *out = S_FALSE;
        } else *out = e->DoEditSession(42);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE StartComposition(TfEditCookie ec, ITfRange *r, ITfCompositionSink *sink,
                                               ITfComposition **out) override {
        CHECK(ec == 42 && !composing && !selection && r == this && scope == IS_DEFAULT);
        *out = nullptr;
        if (!reject) {
            composing = sink;
            draftStart = text.size();
            *out = this;
            AddRef();
        }
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetRange(ITfRange **out) override {
        CHECK(composing);
        rangeStart = std::min(draftStart, text.size());
        *out = this;
        AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE EndComposition(TfEditCookie ec) override {
        CHECK(ec == 42 && composing);
        composing.Reset();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetSelection(TfEditCookie ec, ULONG, ULONG, TF_SELECTION *s, ULONG *n) override {
        CHECK(ec == 42);
        s->range = this;
        AddRef();
        *n = 1;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetStatus(TF_STATUS *status) override {
        status->dwDynamicFlags = readonly ? TF_SD_READONLY : 0;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetSelectionStatus(BOOL *moved) override {
        *moved = TRUE;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetTextAndPropertyUpdates(DWORD,const GUID **,ULONG,IEnumTfRanges **) override {
        return E_NOTIMPL;
    }
    void endEdit() {
        ComPtr<ITfTextEditSink> sink;
        CHECK(editSink && SUCCEEDED(editSink->QueryInterface(IID_ITfTextEditSink, &sink)));
        CHECK(sink->OnEndEdit(this, 42, this) == S_OK);
    }
    HRESULT STDMETHODCALLTYPE GetAppProperty(REFGUID id, ITfReadOnlyProperty **prop) override {
        CHECK(id == GUID_PROP_INPUTSCOPE);
        *prop = this;
        AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetValue(TfEditCookie, ITfRange *, VARIANT *v) override {
        v->vt = VT_UNKNOWN;
        v->punkVal = static_cast<ITfInputScope *>(this);
        AddRef();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetInputScopes(InputScope **list, UINT *n) override {
        *list = static_cast<InputScope *>(CoTaskMemAlloc(sizeof(InputScope)));
        **list = scope;
        *n = 1;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE Clone(ITfRange **r) override { *r = this; AddRef(); return S_OK; }
    HRESULT STDMETHODCALLTYPE Collapse(TfEditCookie, TfAnchor anchor) override {
        if (!composing || anchor == TF_ANCHOR_END) rangeStart = text.size();
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE IsEmpty(TfEditCookie, BOOL *value) override {
        *value = !selection;
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE ShiftStart(TfEditCookie, LONG count, LONG *n, const TF_HALTCOND *) override {
        if (composing && count >= 0) {
            *n = std::min(count, LONG(text.size() - rangeStart));
            rangeStart += *n;
            return S_OK;
        }
        *n = std::max(count, -LONG(text.size()));
        rangeStart = size_t(LONG(text.size()) + *n);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE GetText(TfEditCookie, DWORD, WCHAR *p, ULONG size, ULONG *n) override {
        CHECK(scope == IS_DEFAULT);
        ++reads;
        *n = ULONG(text.copy(p, size, rangeStart));
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetText(TfEditCookie ec, DWORD flags, const WCHAR *s, LONG n) override {
        CHECK(ec == 42 && flags == 0 && scope == IS_DEFAULT && !selection);
        ++writes;
        text.replace(rangeStart, std::wstring::npos, s, n);
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE SetSelection(TfEditCookie ec, ULONG n, const TF_SELECTION *value) override {
        CHECK(ec == 42 && n == 1 && value->range == this && (composing || rangeStart == text.size()));
        return S_OK;
    }
    HRESULT STDMETHODCALLTYPE InsertTextAtSelection(TfEditCookie ec, DWORD flags, const WCHAR *s, LONG n, ITfRange **) override {
        CHECK(ec == 42 && flags == TF_IAS_NOQUERY);
        ++writes;
        text.append(s, n);
        return S_OK;
    }

    bool key(WPARAM k) {
        BOOL eaten = FALSE;
        auto before = writes;
        for (int i = 0; i < 2; ++i) CHECK(keys->OnTestKeyDown(this, k, 0, &eaten) == S_OK);
        CHECK(writes == before);
        if (eaten) CHECK(keys->OnKeyDown(this, k, 0, &eaten) == S_OK);
        return eaten;
    }
    void chord(WPARAM k) {
        BYTE state[256]{};
        state[VK_CONTROL] = state[VK_SHIFT] = 0x80;
        CHECK(SetKeyboardState(state));
        CHECK(key(k));
        state[VK_CONTROL] = state[VK_SHIFT] = 0;
        CHECK(SetKeyboardState(state));
    }
    void predictEnglish() { chord('E'); }
    void shift() {
        CHECK(!key(VK_SHIFT));
        BOOL eaten = FALSE;
        CHECK(keys->OnTestKeyUp(this, VK_SHIFT, 0, &eaten) == S_OK && eaten);
        CHECK(keys->OnKeyUp(this, VK_SHIFT, 0, &eaten) == S_OK && eaten);
    }
    static HWND shown() {
        HWND panel = nullptr;
        do {
            panel = FindWindowExW(nullptr, panel, L"Static", L"");
        } while (panel && (GetWindowThreadProcessId(panel, nullptr) != GetCurrentThreadId() || !IsWindowVisible(panel)));
        return panel;
    }
    void click() {
        HWND panel = shown();
        CHECK(panel && IsWindowVisible(panel) && (GetWindowLongPtrW(panel, GWL_EXSTYLE) & WS_EX_NOACTIVATE));
        RECT r{};
        GetClientRect(panel, &r);
        SendMessageW(panel, WM_LBUTTONDOWN, 0, MAKELPARAM(MulDiv(24, GetDpiForWindow(panel), 96), MulDiv(52, GetDpiForWindow(panel), 96)));
        CHECK(pending);
    }

#define STUB(name, args) HRESULT STDMETHODCALLTYPE name args override { return E_NOTIMPL; }
    STUB(Activate, (TfClientId *))
    STUB(Deactivate, ())
    STUB(CreateDocumentMgr, (ITfDocumentMgr **))
    STUB(EnumDocumentMgrs, (IEnumTfDocumentMgrs **))
    STUB(GetFocus, (ITfDocumentMgr **))
    STUB(SetFocus, (ITfDocumentMgr *))
    STUB(AssociateFocus, (HWND, ITfDocumentMgr *, ITfDocumentMgr **))
    STUB(IsThreadFocus, (BOOL *))
    STUB(GetFunctionProvider, (REFCLSID, ITfFunctionProvider **))
    STUB(EnumFunctionProviders, (IEnumTfFunctionProviders **))
    STUB(GetGlobalCompartment, (ITfCompartmentMgr **))
    STUB(GetForeground, (CLSID *))
    STUB(TestKeyDown, (WPARAM, LPARAM, BOOL *))
    STUB(TestKeyUp, (WPARAM, LPARAM, BOOL *))
    STUB(KeyDown, (WPARAM, LPARAM, BOOL *))
    STUB(KeyUp, (WPARAM, LPARAM, BOOL *))
    STUB(GetPreservedKey, (ITfContext *, const TF_PRESERVEDKEY *, GUID *))
    STUB(IsPreservedKey, (REFGUID, const TF_PRESERVEDKEY *, BOOL *))
    STUB(PreserveKey, (TfClientId, REFGUID, const TF_PRESERVEDKEY *, const WCHAR *, ULONG))
    STUB(UnpreserveKey, (REFGUID, const TF_PRESERVEDKEY *))
    STUB(SetPreservedKeyDescription, (REFGUID, const WCHAR *, ULONG))
    STUB(GetPreservedKeyDescription, (REFGUID, BSTR *))
    STUB(SimulatePreservedKey, (ITfContext *, REFGUID, BOOL *))
    STUB(InWriteSession, (TfClientId, BOOL *))
    STUB(GetStart, (TfEditCookie, ITfRange **))
    STUB(GetEnd, (TfEditCookie, ITfRange **))
    STUB(GetActiveView, (ITfContextView **))
    STUB(EnumViews, (IEnumTfContextViews **))
    STUB(GetProperty, (REFGUID, ITfProperty **))
    STUB(TrackProperties, (const GUID **, ULONG, const GUID **, ULONG, ITfReadOnlyProperty **))
    STUB(EnumProperties, (IEnumTfProperties **))
    STUB(GetDocumentMgr, (ITfDocumentMgr **))
    STUB(CreateRangeBackup, (TfEditCookie, ITfRange *, ITfRangeBackup **))
    STUB(InsertEmbeddedAtSelection, (TfEditCookie, DWORD, IDataObject *, ITfRange **))
    STUB(GetFormattedText, (TfEditCookie, IDataObject **))
    STUB(GetEmbedded, (TfEditCookie, REFGUID, REFIID, IUnknown **))
    STUB(InsertEmbedded, (TfEditCookie, DWORD, IDataObject *))
    STUB(ShiftEnd, (TfEditCookie, LONG, LONG *, const TF_HALTCOND *))
    STUB(ShiftStartToRange, (TfEditCookie, ITfRange *, TfAnchor))
    STUB(ShiftEndToRange, (TfEditCookie, ITfRange *, TfAnchor))
    STUB(ShiftStartRegion, (TfEditCookie, TfShiftDir, BOOL *))
    STUB(ShiftEndRegion, (TfEditCookie, TfShiftDir, BOOL *))
    STUB(IsEqualStart, (TfEditCookie, ITfRange *, TfAnchor, BOOL *))
    STUB(IsEqualEnd, (TfEditCookie, ITfRange *, TfAnchor, BOOL *))
    STUB(CompareStart, (TfEditCookie, ITfRange *, TfAnchor, LONG *))
    STUB(CompareEnd, (TfEditCookie, ITfRange *, TfAnchor, LONG *))
    STUB(AdjustForInsert, (TfEditCookie, ULONG, BOOL *))
    STUB(GetGravity, (TfGravity *, TfGravity *))
    STUB(SetGravity, (TfEditCookie, TfGravity, TfGravity))
    STUB(GetContext, (ITfContext **))
    STUB(GetPhrase, (BSTR **, UINT *))
    STUB(GetRegularExpression, (BSTR *))
    STUB(GetSRGS, (BSTR *))
    STUB(GetXML, (BSTR *))
    STUB(ShiftStart, (TfEditCookie, ITfRange *))
    STUB(ShiftEnd, (TfEditCookie, ITfRange *))
    STUB(EnumCompositions, (IEnumITfCompositionView **))
    STUB(FindComposition, (TfEditCookie, ITfRange *, IEnumITfCompositionView **))
    STUB(TakeOwnership, (TfEditCookie, ITfCompositionView *, ITfCompositionSink *, ITfComposition **))
    STUB(GetType, (GUID *))
    STUB(EnumRanges, (TfEditCookie, IEnumTfRanges **, ITfRange *))
#undef STUB
};

// The shared service of a separate engine process. It has to run from the
// folder of the DLL, with the private profile of this test.
struct Server {
    std::filesystem::path program;
    PROCESS_INFORMATION process{};
    static std::wstring pipe() {
        HANDLE token = nullptr;
        alignas(TOKEN_USER) BYTE data[256];
        DWORD size = 0, id = 0;
        wchar_t *sid = nullptr;
        CHECK(OpenProcessToken(GetCurrentProcess(), TOKEN_QUERY, &token));
        CHECK(GetTokenInformation(token, TokenUser, data, sizeof data, &size));
        CHECK(ConvertSidToStringSidW(reinterpret_cast<TOKEN_USER *>(data)->User.Sid, &sid));
        CHECK(ProcessIdToSessionId(GetCurrentProcessId(), &id));
        auto name = L"\\\\.\\pipe\\prelude-input-v1-" + std::to_wstring(id) + L"-" + sid;
        LocalFree(sid);
        CloseHandle(token);
        return name;
    }
    void start() {
        STARTUPINFOW info{};
        info.cb = sizeof info;
        CHECK(!WaitNamedPipeW(pipe().c_str(), 1)); // quit an installed service first
        CHECK(CreateProcessW(program.c_str(), nullptr, nullptr, nullptr, FALSE, 0, nullptr, nullptr, &info, &process));
        for (int i = 0; !WaitNamedPipeW(pipe().c_str(), 1); ++i) {
            CHECK(i < 2000 && WaitForSingleObject(process.hProcess, 10) == WAIT_TIMEOUT);
        }
    }
    void stop() {
        if (!process.hProcess) return;
        TerminateProcess(process.hProcess, 0);
        WaitForSingleObject(process.hProcess, INFINITE);
        CloseHandle(process.hProcess);
        CloseHandle(process.hThread);
        process = {};
    }
};

int main(int argc, char **argv) {
    namespace fs = std::filesystem;
    // Tests must never consult or mutate the installed user's profile.
    const auto dir = fs::temp_directory_path() /
        (L"Prelude-test-" + std::to_wstring(GetCurrentProcessId()) + L"-" + std::to_wstring(GetTickCount64()));
    CHECK(fs::create_directory(dir));
    CHECK(SetEnvironmentVariableW(L"LOCALAPPDATA", dir.c_str()));
    CHECK(SUCCEEDED(CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED)));
    HMODULE dll = LoadLibraryW(sizeof(void *) == 4 ? L"Prelude32.dll" : L"Prelude.dll");
    CHECK(dll);
    wchar_t self[MAX_PATH]{};
    CHECK(GetModuleFileNameW(dll, self, MAX_PATH));
    static Server server;
    server.program = fs::path(self).replace_filename(sizeof(void *) == 4 ? L"PreludeServer32.exe" : L"PreludeServer.exe");
    const bool shared = fs::exists(server.program);
    if (shared) {
        std::atexit([] { server.stop(); });
        server.start();
    }
    CHECK(FindResourceW(dll, MAKEINTRESOURCEW(1), RT_GROUP_ICON));
    auto factoryFor = std::bit_cast<decltype(&DllGetClassObject)>(GetProcAddress(dll, "DllGetClassObject"));
    auto idle = std::bit_cast<decltype(&DllCanUnloadNow)>(GetProcAddress(dll, "DllCanUnloadNow"));
    CHECK(factoryFor && idle && idle() == S_OK);
    ComPtr<IClassFactory> factory;
    CHECK(factoryFor(GUID{}, IID_IClassFactory, &factory) == CLASS_E_CLASSNOTAVAILABLE);
    CHECK(factoryFor(ServiceID, IID_IClassFactory, &factory) == S_OK && idle() == S_FALSE);
    ComPtr<ITfTextInputProcessor> service;
    CHECK(factory->CreateInstance(nullptr, IID_ITfTextInputProcessor, &service) == S_OK);
    factory.Reset();
    Host host;
    CHECK(service->Activate(&host, 17) == S_OK && host.keys);
    CHECK(!host.key(VK_SPACE));
    CHECK(host.key('N') && host.key('H') && host.writes == 0);
    CHECK(!host.key(VK_F9));
    host.chord(VK_F9);
    CHECK(host.key(VK_RIGHT) && host.key(VK_ESCAPE) && host.writes == 0);
    CHECK(host.key(VK_SPACE) && host.text == L"你好" && host.writes == 1);
    CHECK(host.key('P') && host.key(VK_ESCAPE) && !host.key(VK_SPACE));
    CHECK(host.key('P') && host.key(VK_RETURN) && host.text == L"你好p");
    host.shift();
    CHECK(!host.key('X'));
    host.shift();
    CHECK(host.key('N') && host.key('H'));
    host.click();
    CHECK(host.pending->DoEditSession(42) == S_OK && host.text == L"你好p你好");
    host.pending.Reset();
    CHECK(host.key('N') && host.key('H'));
    host.click();
    host.keys->OnSetFocus(FALSE);
    CHECK(host.pending->DoEditSession(42) == S_FALSE && host.writes == 3);
    host.pending.Reset();
    CHECK(!host.key(VK_SPACE));
    int reads = host.reads;
    host.scope = IS_PASSWORD;
    CHECK(!host.key('N'));
    host.scope = IS_PRIVATE;
    CHECK(host.key('N') && host.key('H') && host.key(VK_SPACE) && host.writes == 4);
    CHECK(host.reads == reads);
    host.scope = IS_DEFAULT;
    host.text.clear();
    host.predictEnglish();
    CHECK(host.key('T') && host.text == L"t");
    CHECK(host.key('E') && host.text == L"te");
    CHECK(host.key('H') && host.text == L"teh");
    CHECK(host.key(VK_SPACE) && host.text == L"teh ");
    CHECK(host.key('T') && host.key('E') && host.key('H'));
    CHECK(host.key(VK_TAB) && host.text == L"teh the ");
    CHECK(host.key('H') && host.key('E') && host.key('L'));
    CHECK(host.text == L"teh the hel");
    host.shift();
    CHECK(!host.key('A') && host.text == L"teh the hel");
    host.shift();
    CHECK(host.key('T') && host.key('E') && host.key('H'));
    host.text = L"other teh";
    CHECK(host.key(VK_TAB) && host.text == L"other teh");
    CHECK(host.key('T') && host.key('E') && host.key('H'));
    host.selection = true;
    CHECK(host.key(VK_TAB) && host.text == L"other tehteh");
    host.selection = false;
    host.text = L"good ";
    CHECK(host.key('M') && host.key('O') && host.key('R') && host.key('X'));
    host.endEdit();
    CHECK(!host.key(VK_BACK) && host.text == L"good morx");
    host.text.pop_back();
    host.endEdit();
    CHECK(host.key(VK_TAB) && host.text == L"good morning ");
    CHECK(host.key('T') && host.key('E') && host.key('H'));
    host.endEdit();
    CHECK(!host.key(VK_BACK));
    host.text = L"different te";
    host.endEdit();
    CHECK(!host.key(VK_TAB) && host.text == L"different te");
    host.predictEnglish();
    host.text.clear();
    host.keys->OnSetFocus(FALSE);
    fs::create_directories(dir / "Prelude");
    const auto settings = dir / "Prelude" / "desktop-v1.json";
    std::ofstream(settings) << R"({"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","panelPreedit":0})";
    host.text = L"原文";
    CHECK(host.key('N') && host.composing && host.text == L"原文n");
    CHECK(host.key('H') && host.text == L"原文nh");
    CHECK(host.key(VK_LEFT) && host.rangeStart == 3);
    CHECK(host.key('I') && host.text == L"原文nih" && host.rangeStart == 4);
    CHECK(host.key(VK_RETURN) && !host.composing && host.text == L"原文nih");
    CHECK(host.key('N') && host.key('H') && host.composing);
    CHECK(host.key(VK_SPACE) && !host.composing && host.text == L"原文nih你好");
    host.text.clear();
    CHECK(host.key('N') && host.composing && host.key(VK_ESCAPE) && !host.composing && host.text.empty());
    CHECK(host.key('N') && host.key('H') && host.composing);
    host.click();
    CHECK(host.pending->DoEditSession(42) == S_OK && host.text == L"你好" && !host.composing);
    host.pending.Reset();
    CHECK(host.key('H') && host.composing);
    host.keys->OnSetFocus(FALSE);
    CHECK(!host.composing && host.text == L"你好");
    CHECK(host.key('N') && host.composing);
    host.defer = true;
    host.keys->OnSetFocus(FALSE);
    host.text = L"编辑器已替换";
    CHECK(host.pending->DoEditSession(42) == S_FALSE && !host.composing && host.text == L"编辑器已替换");
    host.pending.Reset();
    host.defer = false;
    host.text.clear();
    CHECK(host.key('N') && host.composing);
    CHECK(host.composing->OnCompositionTerminated(42, &host) == S_OK && host.text.empty());
    host.composing.Reset();
    CHECK(!host.key(VK_RETURN));
    host.reject = true;
    CHECK(host.key('N') && host.key('H') && !host.composing && host.text.empty());
    CHECK(host.key(VK_SPACE) && host.text == L"你好");
    host.reject = false;
    host.selection = true;
    CHECK(host.key('N') && !host.composing && host.key(VK_ESCAPE) && host.text == L"你好");
    host.selection = false;
    CHECK(host.key('N') && host.composing && host.text == L"你好n");
    std::ofstream(settings) << R"({"version":1,"modes":["pinyin","en","wubi"],"default":"pinyin","panelPreedit":1,"theme":1})";
    CHECK(host.key('H') && !host.composing && host.text == L"你好");
    CHECK(host.key(VK_RETURN) && host.text == L"你好nh");
    host.keys->OnSetFocus(FALSE);
    host.text.clear();
    std::ofstream(settings) << R"({"version":1,"modes":["pinyin","wubi"],"default":"pinyin",)"
        R"("learn":1,"context":0,"look":4,"theme":2,"pageSize":4,"vertical":1})";
    reads = host.reads;
    host.chord('G');
    host.chord(VK_F9);
    CHECK(host.key('1') && host.text.empty());
    host.chord(VK_F9);
    CHECK(host.key('2') && host.text.empty());
    for (char key : std::string("WQ")) CHECK(host.key(key));
    CHECK(host.key(VK_SPACE) && host.text == L"你");
    CHECK(host.reads == reads);
    const auto history = dir / "Prelude" / "selections-v1.tsv";
    std::ifstream file(history, std::ios::binary);
    std::string saved;
    CHECK(std::getline(file, saved) && saved.starts_with("wubi\twq\t你\t1\t"));
    file.close();
    auto bytes = fs::file_size(history);
    host.chord('G');
    host.scope = IS_PRIVATE;
    CHECK(host.key('N') && host.key('H') && host.key(VK_SPACE));
    CHECK(fs::file_size(history) == bytes && host.reads == reads);
    host.scope = IS_DEFAULT;
    host.text.clear();
    host.keys->OnSetFocus(FALSE);
    CHECK(host.key('V') && host.key('1') && host.key('2') && host.key(VK_OEM_MINUS));
    CHECK(host.key('3') && host.key(VK_SPACE) && host.text == L"9");
    {
        // The panel belongs to the editor's window and goes away with it.
        host.keys->OnSetFocus(FALSE);
        HWND editor = CreateWindowExW(0, L"Edit", L"", WS_OVERLAPPED | WS_VISIBLE, 0, 0, 200, 80,
                                      nullptr, nullptr, nullptr, nullptr);
        CHECK(editor && (::SetFocus(editor), ::GetFocus() == editor));
        CHECK(host.key('N'));
        HWND panel = host.shown();
        CHECK(panel && GetWindow(panel, GW_OWNER) == editor);
        DestroyWindow(editor);
        CHECK(!IsWindow(panel) && host.key('H') && host.key(VK_ESCAPE));
    }
    if (shared) {
        // Losing the service drops the draft and the key meant for it. The
        // next service continues with the same document.
        host.text.clear();
        CHECK(host.key('N') && host.key('H'));
        server.stop();
        const int before = host.writes;
        CHECK(host.key(VK_RETURN) && host.text.empty() && host.writes == before);
        server.start();
        CHECK(!host.key(VK_RETURN));
        CHECK(host.key('N') && host.key('H') && host.key(VK_SPACE) && host.text == L"你好");
        // An idle connection may have ended unnoticed.
        server.stop();
        server.start();
        CHECK(host.key('N') && host.key('H') && host.key(VK_SPACE) && host.text == L"你好你好");
    }
    host.readonly = true;
    CHECK(!host.key('C'));
    host.readonly = false;
    host.locked = true;
    CHECK(!host.key('A'));
    CHECK(service->Deactivate() == S_OK && !host.keys && !host.editSink && !host.threadSink);
    service.Reset();
    CHECK(idle() == S_OK && host.refs == 1);
    if (argc == 2 && std::string(argv[1]) == "--registered") {
        CHECK(CoCreateInstance(ServiceID, nullptr, CLSCTX_INPROC_SERVER,
                               IID_ITfTextInputProcessor, &service) == S_OK);
        CHECK(idle() == S_FALSE);
        service.Reset();
        CHECK(idle() == S_OK);
    }
    FreeLibrary(dll);
    CoUninitialize();
    server.stop();
    fs::remove_all(dir);
    puts("Windows TSF service, edit locks, delayed clicks, privacy and unload OK");
}
