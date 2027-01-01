// The input service of one user. It has no window, and is started by the text
// service of the first application that needs it.
#include <windows.h>
#include "engine.h"

int WINAPI wWinMain(HINSTANCE, HINSTANCE, PWSTR, int) {
    // Without a message loop, Windows shows the busy cursor for a while.
    MSG message;
    PostThreadMessageW(GetCurrentThreadId(), WM_NULL, 0, 0);
    GetMessageW(&message, nullptr, 0, 0);
    SetErrorMode(SEM_FAILCRITICALERRORS | SEM_NOGPFAULTERRORBOX);
    return prelude_server_main();
}
