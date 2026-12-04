// Workaround for konan cinterop's macOS system-header exclusion (#478).
//
// On macOS, `<sys/un.h>` sits inside the SDK sysroot and cinterop tags its
// declarations as system; sockaddr_un is excluded regardless of -I,
// -isysroot, or headerFilter (empirically: every combination produced a klib
// that declared only `package un` with no struct binding). Sidestep that by
// declaring the struct inline — cinterop sees it as a user-defined type and
// emits it. The macOS sockaddr_un layout is stable (sun_len + sun_family +
// sun_path[104]) per Apple's xnu headers.
//
// On Linux, fall through to <sys/un.h>; the def's explicit -I/usr/include
// puts the header on a user include path so cinterop processes it normally,
// preserving the previous behaviour (sun_family + sun_path[108]).
#ifdef __APPLE__
struct sockaddr_un {
    unsigned char   sun_len;
    unsigned char   sun_family;
    char            sun_path[104];
};
#elif defined(_WIN32)
// Mirrors Winsock's <afunix.h> layout so cinterop emits the binding (#529).
struct sockaddr_un {
    unsigned short  sun_family;
    char            sun_path[108];
};

// Returns 0 on success, else the Winsock error code. Reading
// WSAGetLastError() from Kotlin after connect() can return 0: the K/N runtime
// runs Win32 calls in between that reset the thread's last error (#603).
// Block-scope declarations keep winsock2.h, and a second binding of its
// types, out of this klib.
static inline int kolt_connect_unix(unsigned long long socket, const void* addr, int addrLen) {
    extern int __stdcall connect(unsigned long long, const void*, int);
    extern int __stdcall WSAGetLastError(void);
    return connect(socket, addr, addrLen) == 0 ? 0 : WSAGetLastError();
}
#else
#include <sys/un.h>
#endif
