// SPDX-License-Identifier: LGPL-3.0-only
#define WIN32_LEAN_AND_MEAN
#include <stdint.h>
#include <windows.h>

// Clang lowers llvm.clear_cache to this libcall on Windows AArch64.
void __clear_cache(void *begin, void *end) {
    uintptr_t start = (uintptr_t)begin;
    uintptr_t limit = (uintptr_t)end;
    if (limit > start)
        FlushInstructionCache(GetCurrentProcess(), begin, limit - start);
}
