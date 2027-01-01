#include <initguid.h>
#include "win.h"
#include <iterator>

namespace prelude {
HINSTANCE module;
std::atomic<long> locks{0};

std::wstring path() {
    std::wstring result(32768, 0);
    DWORD len = GetModuleFileNameW(module, result.data(), DWORD(result.size()));
    if (!len || len >= result.size()) return {};
    result.resize(len);
    return result;
}

std::wstring folder() {
    auto dll = path();
    const auto sep = dll.rfind(L'\\');
    return sep == std::wstring::npos ? std::wstring{} : dll.substr(0, sep);
}

#ifdef PRELUDE_TSF_SERVICE
// Not declared by every version of MinGW-w64. Only the thin client can run
// inside a sandbox, where the user's settings and words are out of reach.
static constexpr GUID Immersive = {0x13a016df, 0x560b, 0x46cd, {0x94, 0x7a, 0x4c, 0x3a, 0xf1, 0xe0, 0xe3, 0x5d}};
#endif

class Factory final : public IClassFactory, public Object {
public:
    HRESULT STDMETHODCALLTYPE QueryInterface(REFIID iid, void **out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (iid != IID_IUnknown && iid != IID_IClassFactory) return E_NOINTERFACE;
        *out = static_cast<IClassFactory *>(this);
        AddRef();
        return S_OK;
    }
    ULONG STDMETHODCALLTYPE AddRef() override { return ++refs; }
    ULONG STDMETHODCALLTYPE Release() override {
        ULONG left = --refs;
        if (!left) delete this;
        return left;
    }
    HRESULT STDMETHODCALLTYPE CreateInstance(IUnknown *outer, REFIID iid, void **out) override {
        if (!out) return E_POINTER;
        *out = nullptr;
        if (outer) return CLASS_E_NOAGGREGATION;
        return createService(iid, out);
    }
    HRESULT STDMETHODCALLTYPE LockServer(BOOL lock) override {
        locks += lock ? 1 : -1;
        return S_OK;
    }
};

static std::wstring keyPath() {
    wchar_t id[40]{};
    StringFromGUID2(ServiceID, id, int(std::size(id)));
    return std::wstring(L"Software\\Classes\\CLSID\\") + id;
}

static HRESULT install(const std::wstring &key, const std::wstring &dll) {
    if (dll.empty()) return E_FAIL;
    HKEY cls = nullptr, server = nullptr;
    LSTATUS err = RegCreateKeyExW(HKEY_LOCAL_MACHINE, key.c_str(), 0, nullptr, 0, KEY_WRITE, nullptr, &cls, nullptr);
    if (!err) {
        err = RegSetKeyValueW(cls, nullptr, nullptr, REG_SZ, Name, sizeof Name);
        if (!err) err = RegCreateKeyExW(cls, L"InprocServer32", 0, nullptr, 0, KEY_WRITE, nullptr, &server, nullptr);
        if (!err) {
            err = RegSetKeyValueW(server, nullptr, nullptr, REG_SZ, dll.c_str(), DWORD((dll.size() + 1) * sizeof(wchar_t)));
            if (!err) err = RegSetKeyValueW(server, nullptr, L"ThreadingModel", REG_SZ, L"Apartment", sizeof L"Apartment");
            RegCloseKey(server);
        }
        RegCloseKey(cls);
    }
    return HRESULT_FROM_WIN32(err);
}

static HRESULT registration(bool add) {
    const auto key = keyPath(), dll = path();
    ComPtr<ITfInputProcessorProfiles> profiles;
    ComPtr<ITfCategoryMgr> categories;
    HRESULT hr = CoCreateInstance(CLSID_TF_InputProcessorProfiles, nullptr, CLSCTX_INPROC_SERVER,
                                  IID_ITfInputProcessorProfiles, &profiles);
    if (FAILED(hr)) return hr;
    hr = CoCreateInstance(CLSID_TF_CategoryMgr, nullptr, CLSCTX_INPROC_SERVER, IID_ITfCategoryMgr, &categories);
    if (FAILED(hr)) return hr;
    if (add) {
        hr = install(key, dll);
        if (FAILED(hr)) return hr;
        hr = profiles->Register(ServiceID);
        if (SUCCEEDED(hr)) {
            hr = profiles->AddLanguageProfile(ServiceID, Language, ProfileID, Name,
                                              ULONG(std::size(Name) - 1), dll.c_str(), ULONG(dll.size()), 0);
        }
        if (SUCCEEDED(hr)) hr = categories->RegisterCategory(ServiceID, GUID_TFCAT_TIP_KEYBOARD, ServiceID);
#ifdef PRELUDE_TSF_SERVICE
        if (SUCCEEDED(hr)) hr = categories->RegisterCategory(ServiceID, Immersive, ServiceID);
#endif
        if (SUCCEEDED(hr)) return S_OK;
    }
    // Also roll back a partially installed profile.
#ifdef PRELUDE_TSF_SERVICE
    categories->UnregisterCategory(ServiceID, Immersive, ServiceID);
#endif
    categories->UnregisterCategory(ServiceID, GUID_TFCAT_TIP_KEYBOARD, ServiceID);
    profiles->RemoveLanguageProfile(ServiceID, Language, ProfileID);
    HRESULT removed = profiles->Unregister(ServiceID);
    LSTATUS err = RegDeleteTreeW(HKEY_LOCAL_MACHINE, key.c_str());
    if (FAILED(hr)) return hr;
    if (err && err != ERROR_FILE_NOT_FOUND) return HRESULT_FROM_WIN32(err);
    return removed;
}

static HRESULT setup(bool add) {
    HRESULT started = CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    if (FAILED(started) && started != RPC_E_CHANGED_MODE) return started;
    HRESULT hr;
    try { hr = registration(add); }
    catch (...) { hr = E_OUTOFMEMORY; }
    if (SUCCEEDED(started)) CoUninitialize();
    return hr;
}
} // namespace prelude

extern "C" BOOL WINAPI DllMain(HINSTANCE dll, DWORD reason, void *) {
    if (reason == DLL_PROCESS_ATTACH) prelude::module = dll;
    return TRUE;
}

STDAPI DllGetClassObject(REFCLSID cls, REFIID iid, void **out) {
    if (!out) return E_POINTER;
    *out = nullptr;
    if (cls != prelude::ServiceID) return CLASS_E_CLASSNOTAVAILABLE;
    auto *factory = new (std::nothrow) prelude::Factory;
    if (!factory) return E_OUTOFMEMORY;
    HRESULT hr = factory->QueryInterface(iid, out);
    factory->Release();
    return hr;
}
STDAPI DllCanUnloadNow() { return prelude::locks ? S_FALSE : S_OK; }
STDAPI DllRegisterServer() { return prelude::setup(true); }
STDAPI DllUnregisterServer() { return prelude::setup(false); }
