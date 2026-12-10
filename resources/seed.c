/*
 * Keep runtime startup, libc, libm, TLS and platform imports in the seed link.
 * This file is compiled by both Zig (discovery) and stock Clang (replay).
 */
#if defined(__linux__)
#  define _DEFAULT_SOURCE 1
#elif defined(__APPLE__)
#  define _DARWIN_C_SOURCE 1
#endif

#include <math.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>

#ifdef _WIN32
#  include <windows.h>
#  define PROBE_EXPORT __declspec(dllexport)
#else
#  include <sys/mman.h>
#  include <unistd.h>
#  define PROBE_EXPORT __attribute__((visibility("default")))
#endif

static double (*volatile call_sin)(double) = sin;
static _Thread_local volatile int thread_value;
static atomic_uint call_count;

PROBE_EXPORT int justclang_resource_probe(int value) {
    char *text = malloc(64);
    if (!text) return 0;
    snprintf(text, 64, "%d", value);
    int result = atoi(text);
    free(text);
    thread_value = result;
    atomic_fetch_add_explicit(&call_count, 1, memory_order_relaxed);
#ifdef _WIN32
    void *page = VirtualAlloc(NULL, 4096, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE);
    if (!page || !VirtualFree(page, 0, MEM_RELEASE)) return 0;
#else
    void *page = mmap(NULL, 4096, PROT_READ | PROT_WRITE,
                     MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (page == MAP_FAILED || munmap(page, 4096) != 0) return 0;
#endif
    return call_sin(0.0) == 0.0 ? thread_value : 0;
}

#ifdef JUSTCLANG_EXECUTABLE
int main(void) {
    return justclang_resource_probe(7) == 7 ? 0 : 1;
}
#endif
