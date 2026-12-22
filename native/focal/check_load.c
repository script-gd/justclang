// SPDX-License-Identifier: LGPL-3.0-only
#include <dlfcn.h>
#include <stdio.h>

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    if (!dlopen(argv[1], RTLD_NOW | RTLD_LOCAL)) {
        fprintf(stderr, "Ubuntu 20.04 dlopen failed: %s\n", dlerror());
        return 1;
    }
    return 0;
}
