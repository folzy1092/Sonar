// Копирование в Проводник. Список путей формирует только локальный индекс Sonar.
#include <windows.h>
#include <shlobj.h>
#include <shobjidl.h>
#include <wrl/client.h>

namespace {
struct Items {
    PIDLIST_ABSOLUTE owned[256]{};
    PCIDLIST_ABSOLUTE paths[256]{};
    ~Items() {
        for (auto item : owned) if (item) CoTaskMemFree(item);
    }
};
struct Apartment {
    const HRESULT status = OleInitialize(nullptr);
    ~Apartment() { if (SUCCEEDED(status)) OleUninitialize(); }
};
}

// Вызов синхронный, в потоке окна. После возврата указатели на пути больше не нужны.
extern "C" int sonar_queue_drag(HWND window, const wchar_t* const* names, unsigned count) noexcept {
    if (!count || count > 256 || !window) return -1;
    Apartment ole;
    if (FAILED(ole.status)) return -1;
    Items items;
    for (unsigned i = 0; i < count; ++i) {
        if (FAILED(SHParseDisplayName(names[i], nullptr, &items.owned[i], 0, nullptr))) return -1;
        items.paths[i] = items.owned[i];
    }
    Microsoft::WRL::ComPtr<IShellItemArray> array;
    if (FAILED(SHCreateShellItemArrayFromIDLists(count, items.paths, array.GetAddressOf()))) return -1;
    Microsoft::WRL::ComPtr<IDataObject> data;
    if (FAILED(array->BindToHandler(nullptr, BHID_DataObject, IID_PPV_ARGS(data.GetAddressOf())))) return -1;
    if (GetForegroundWindow() != window || !(GetAsyncKeyState(VK_LBUTTON) & 0x8000)) return 0;
    DWORD effect = DROPEFFECT_NONE;
    const auto result = SHDoDragDrop(window, data.Get(), nullptr, DROPEFFECT_COPY, &effect);
    return FAILED(result) ? -1 : (effect == DROPEFFECT_COPY ? 1 : 0);
}
