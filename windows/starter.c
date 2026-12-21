/*
 * ClipSync - the ClipSync.exe at the top of the program folder.
 *
 * The real program is app\ClipSync.exe, a Nuitka build that needs its Python runtime beside it, and
 * that runtime is dozens of DLL and PYD files. Windows looks for an executable's DLLs in its own
 * folder, so they cannot move away from it; this small program is what lets the folder a user opens
 * show only ClipSync.exe, install.ps1 and uninstall.ps1. It starts app\ClipSync.exe with the same
 * arguments and exits.
 *
 * No C runtime: the entry point is start(), and everything used comes from kernel32 and user32, so
 * the file is a few kilobytes and has no dependency to ship.
 */
#include <windows.h>

#define PATH_CHARS 32768

static WCHAR target[PATH_CHARS];
static WCHAR folder[PATH_CHARS];
static WCHAR command[PATH_CHARS];
static WCHAR message[PATH_CHARS];

static int append(WCHAR *to, int at, const WCHAR *text)
{
    while (*text && at < PATH_CHARS - 1)
        to[at++] = *text++;
    to[at] = 0;
    return at;
}

static void fail(DWORD error)
{
    /* The path that could not be started and the system's own words for why, with nothing of this
       program's to translate. */
    int at = append(message, 0, target);
    at = append(message, at, L"\r\n\r\n");
    FormatMessageW(FORMAT_MESSAGE_FROM_SYSTEM | FORMAT_MESSAGE_IGNORE_INSERTS, NULL, error, 0,
                   message + at, PATH_CHARS - at, NULL);
    MessageBoxW(NULL, message, L"ClipSync", MB_ICONERROR | MB_OK);
    ExitProcess(1);
}

void start(void)
{
    DWORD n = GetModuleFileNameW(NULL, folder, PATH_CHARS);
    if (n == 0 || n >= PATH_CHARS)
        fail(GetLastError());
    while (n > 0 && folder[n - 1] != L'\\')
        n--;
    int at = append(folder, (int)n, L"app");
    append(target, append(target, 0, folder), L"\\ClipSync.exe");

    /* The arguments are whatever follows this program's own name on its command line, which is
       quoted when the path has spaces and bare otherwise. */
    const WCHAR *args = GetCommandLineW();
    if (*args == L'"') {
        args++;
        while (*args && *args != L'"')
            args++;
        if (*args)
            args++;
    } else {
        while (*args && *args != L' ' && *args != L'\t')
            args++;
    }
    at = append(command, 0, L"\"");
    at = append(command, at, target);
    at = append(command, at, L"\"");
    append(command, at, args);

    STARTUPINFOW si;
    PROCESS_INFORMATION pi;
    RtlSecureZeroMemory(&si, sizeof si);
    si.cb = sizeof si;
    if (!CreateProcessW(target, command, NULL, NULL, FALSE, 0, NULL, folder, &si, &pi))
        fail(GetLastError());
    CloseHandle(pi.hThread);
    CloseHandle(pi.hProcess);
    ExitProcess(0);
}
