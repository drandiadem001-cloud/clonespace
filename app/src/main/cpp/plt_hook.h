#ifndef CLONESPACE_PLT_HOOK_H
#define CLONESPACE_PLT_HOOK_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef struct {
    const char* symbol_name;
    void* replacement;
    void** original_out;
} CsPltHookEntry;

/**
 * Registers a symbol hook table and applies GOT/PLT hooks across currently loaded
 * non-system ELF shared libraries (and libjavacore/libopenjdk/libandroid_runtime).
 * Returns the number of GOT slots patched so far.
 */
int cs_plt_hook_register(const CsPltHookEntry* entries, size_t count);

/**
 * Scans newly loaded shared objects (for example after dlopen) and applies registered hooks.
 * Returns total cumulative patched GOT slots.
 */
int cs_plt_hook_refresh(void);

int cs_plt_hook_get_patched_count(void);

#ifdef __cplusplus
}
#endif

#endif // CLONESPACE_PLT_HOOK_H
