// Workaround for konan cinterop's macOS system-header exclusion (#502).
//
// `_NSGetExecutablePath` lives in <mach-o/dyld.h>, but konan's prebuilt
// macOS platform klibs do not export it (verified by dumping every
// macos_arm64 platform module's metadata — no GetExecutablePath binding),
// and importing the SDK header directly yields an empty klib (#478). Declare
// the prototype inline so cinterop emits it as a user binding; the symbol
// resolves from libSystem at link time. Apple's signature is stable:
//   int _NSGetExecutablePath(char *buf, uint32_t *bufsize);
//
// Linux has no equivalent (readSelfExe reads /proc/self/exe there), so off
// Apple the header declares nothing and the klib binds nothing.
#ifdef __APPLE__
#include <stdint.h>
int _NSGetExecutablePath(char *buf, uint32_t *bufsize);
#endif
