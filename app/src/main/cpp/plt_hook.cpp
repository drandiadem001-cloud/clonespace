#include "plt_hook.h"

#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <inttypes.h>
#include <link.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#define LOG_TAG "CloneSpaceNativePLT"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

#if defined(__LP64__)
typedef Elf64_Ehdr ElfW_Ehdr;
typedef Elf64_Phdr ElfW_Phdr;
typedef Elf64_Dyn ElfW_Dyn;
typedef Elf64_Sym ElfW_Sym;
typedef Elf64_Rel ElfW_Rel;
typedef Elf64_Rela ElfW_Rela;
#define ELFW_R_SYM(i) ELF64_R_SYM(i)
#define ELFW_R_TYPE(i) ELF64_R_TYPE(i)
#if defined(__aarch64__)
#define R_JUMP_SLOT R_AARCH64_JUMP_SLOT
#define R_GLOB_DAT R_AARCH64_GLOB_DAT
#define R_ABS_SLOT R_AARCH64_ABS64
#else
#define R_JUMP_SLOT R_X86_64_JUMP_SLOT
#define R_GLOB_DAT R_X86_64_GLOB_DAT
#define R_ABS_SLOT R_X86_64_64
#endif
#else
typedef Elf32_Ehdr ElfW_Ehdr;
typedef Elf32_Phdr ElfW_Phdr;
typedef Elf32_Dyn ElfW_Dyn;
typedef Elf32_Sym ElfW_Sym;
typedef Elf32_Rel ElfW_Rel;
typedef Elf32_Rela ElfW_Rela;
#define ELFW_R_SYM(i) ELF32_R_SYM(i)
#define ELFW_R_TYPE(i) ELF32_R_TYPE(i)
#if defined(__arm__)
#define R_JUMP_SLOT R_ARM_JUMP_SLOT
#define R_GLOB_DAT R_ARM_GLOB_DAT
#define R_ABS_SLOT R_ARM_ABS32
#else
#define R_JUMP_SLOT R_386_JMP_SLOT
#define R_GLOB_DAT R_386_GLOB_DAT
#define R_ABS_SLOT R_386_32
#endif
#endif

static constexpr size_t MAX_HOOKS = 80;
static constexpr size_t MAX_TRACKED_LIBS = 2048;
static constexpr size_t INITIAL_MAP_RANGES = 2048;
static constexpr size_t MAX_MAP_RANGES = 65536;

struct MemRange {
    uintptr_t start;
    uintptr_t end;
    int prot;
};

static pthread_mutex_t g_plt_mutex = PTHREAD_MUTEX_INITIALIZER;
static CsPltHookEntry g_hooks[MAX_HOOKS];
static size_t g_hook_count = 0;

struct HookedLib {
    uintptr_t base;
    size_t hook_gen;
};
static HookedLib g_hooked_libs[MAX_TRACKED_LIBS];
static size_t g_hooked_lib_count = 0;
static int g_patched_slots = 0;

static bool ends_with(const char* str, const char* suffix) {
    if (!str || !suffix) return false;
    size_t slen = strlen(str);
    size_t tlen = strlen(suffix);
    if (slen < tlen) return false;
    return strcmp(str + slen - tlen, suffix) == 0;
}

static bool contains_str(const char* hay, const char* needle) {
    return hay && needle && strstr(hay, needle) != nullptr;
}

static bool should_hook_library(const char* dlpi_name) {
    if (!dlpi_name || dlpi_name[0] == '\0') return false;
    if (dlpi_name[0] == '[') return false; // [vdso], etc.

    // Never self-hook or touch core C runtime / linker /ART internals
    if (ends_with(dlpi_name, "/libclonespace.so") || strcmp(dlpi_name, "libclonespace.so") == 0) return false;
    if (ends_with(dlpi_name, "/libc.so") || ends_with(dlpi_name, "/libdl.so")
            || ends_with(dlpi_name, "/libm.so") || ends_with(dlpi_name, "/liblog.so")
            || ends_with(dlpi_name, "/libhiddenapibypass.so")) {
        return false;
    }
    if (contains_str(dlpi_name, "/linker") || ends_with(dlpi_name, "linker64")) return false;
    if (ends_with(dlpi_name, "/libart.so") || ends_with(dlpi_name, "/libartbase.so")
            || ends_with(dlpi_name, "/libartpalette.so")) {
        return false;
    }

    // Hook Java core & Android runtime File/Asset IO libs (so File("/data/data/<pkg>/...") works natively!)
    if (ends_with(dlpi_name, "/libjavacore.so")
            || ends_with(dlpi_name, "/libopenjdk.so")
            || ends_with(dlpi_name, "/libandroid_runtime.so")
            || ends_with(dlpi_name, "/libsqlite.so")) {
        return true;
    }

    // Skip all other ROM / APEX / vendor / system libs for maximum ROM stability
    if (strncmp(dlpi_name, "/system/", 8) == 0
            || strncmp(dlpi_name, "/apex/", 6) == 0
            || strncmp(dlpi_name, "/vendor/", 8) == 0
            || strncmp(dlpi_name, "/product/", 9) == 0
            || strncmp(dlpi_name, "/system_ext/", 12) == 0) {
        return false;
    }

    // Hook all app / clone / virtual sandbox shared objects (.so)
    return ends_with(dlpi_name, ".so");
}

static size_t read_readable_maps(MemRange** out_ranges) {
    FILE* fp = fopen("/proc/self/maps", "r");
    if (!fp) {
        *out_ranges = nullptr;
        return 0;
    }
    size_t cap = INITIAL_MAP_RANGES;
    MemRange* ranges = static_cast<MemRange*>(malloc(cap * sizeof(MemRange)));
    if (!ranges) {
        fclose(fp);
        *out_ranges = nullptr;
        return 0;
    }
    size_t count = 0;
    char line[512];
    while (fgets(line, sizeof(line), fp)) {
        unsigned long long s = 0, e = 0;
        char perms[8] = {0};
        if (sscanf(line, "%llx-%llx %4s", &s, &e, perms) == 3) {
            if (perms[0] == 'r' && perms[3] == 'p') {
                int prot = PROT_READ;
                if (perms[1] == 'w') prot |= PROT_WRITE;
                if (perms[2] == 'x') prot |= PROT_EXEC;
                uintptr_t start = static_cast<uintptr_t>(s);
                uintptr_t end = static_cast<uintptr_t>(e);
                if (count > 0 && ranges[count - 1].end == start && ranges[count - 1].prot == prot) {
                    ranges[count - 1].end = end;
                    continue;
                }
                if (count >= cap) {
                    if (cap >= MAX_MAP_RANGES) break;
                    size_t next_cap = cap * 2;
                    if (next_cap > MAX_MAP_RANGES) next_cap = MAX_MAP_RANGES;
                    MemRange* grown = static_cast<MemRange*>(realloc(ranges, next_cap * sizeof(MemRange)));
                    if (!grown) break;
                    ranges = grown;
                    cap = next_cap;
                }
                ranges[count++] = {start, end, prot};
            }
        }
    }
    fclose(fp);
    *out_ranges = ranges;
    return count;
}

static bool find_range_for_addr(const MemRange* ranges, size_t range_count, uintptr_t addr, MemRange* out) {
    for (size_t i = 0; i < range_count; i++) {
        if (addr >= ranges[i].start && addr < ranges[i].end) {
            if (out) *out = ranges[i];
            return true;
        }
    }
    return false;
}

static uintptr_t normalize_elf_ptr(uintptr_t raw, uintptr_t dlpi_addr, uintptr_t load_start, uintptr_t load_end,
                                   const MemRange* ranges, size_t range_count) {
    if (raw == 0) return 0;
    if (raw >= load_start && raw < load_end) {
        return raw;
    }
    uintptr_t relocated = dlpi_addr + raw;
    if (relocated >= load_start && relocated < load_end) {
        return relocated;
    }
    if (find_range_for_addr(ranges, range_count, raw, nullptr)) {
        return raw;
    }
    if (find_range_for_addr(ranges, range_count, relocated, nullptr)) {
        return relocated;
    }
    return 0;
}

static const CsPltHookEntry* match_hook(const char* name) {
    if (!name || name[0] == '\0') return nullptr;
    for (size_t i = 0; i < g_hook_count; i++) {
        if (strcmp(g_hooks[i].symbol_name, name) == 0) {
            return &g_hooks[i];
        }
    }
    return nullptr;
}

static void patch_got_slot(uintptr_t slot_addr, const CsPltHookEntry* hook,
                           const MemRange* ranges, size_t range_count, size_t page_size) {
    MemRange r{};
    if (!find_range_for_addr(ranges, range_count, slot_addr, &r)) {
        return;
    }
    // Never write into shared or non-readable mappings
    uintptr_t* slot = reinterpret_cast<uintptr_t*>(slot_addr);
    uintptr_t cur_val = *slot;
    if (cur_val == reinterpret_cast<uintptr_t>(hook->replacement)) {
        return;
    }
    if (cur_val == 0) {
        return;
    }

    uintptr_t page_start = slot_addr & ~(page_size - 1);
    bool made_writable = (r.prot & PROT_WRITE) != 0;
    if (!made_writable) {
        if (mprotect(reinterpret_cast<void*>(page_start), page_size, r.prot | PROT_WRITE) != 0) {
            return;
        }
    }

    if (hook->original_out && *hook->original_out == nullptr) {
        *hook->original_out = reinterpret_cast<void*>(cur_val);
    }
    *slot = reinterpret_cast<uintptr_t>(hook->replacement);
    __builtin___clear_cache(reinterpret_cast<char*>(slot_addr),
                            reinterpret_cast<char*>(slot_addr + sizeof(uintptr_t)));

    if (!made_writable) {
        mprotect(reinterpret_cast<void*>(page_start), page_size, r.prot);
    }
    g_patched_slots++;
}

struct IterateContext {
    const MemRange* ranges;
    size_t range_count;
    size_t page_size;
};

static bool is_lib_already_hooked_at_gen(uintptr_t base, size_t gen) {
    for (size_t i = 0; i < g_hooked_lib_count; i++) {
        if (g_hooked_libs[i].base == base) {
            return g_hooked_libs[i].hook_gen == gen;
        }
    }
    return false;
}

static void mark_lib_hooked_at_gen(uintptr_t base, size_t gen) {
    for (size_t i = 0; i < g_hooked_lib_count; i++) {
        if (g_hooked_libs[i].base == base) {
            g_hooked_libs[i].hook_gen = gen;
            return;
        }
    }
    if (g_hooked_lib_count < MAX_TRACKED_LIBS) {
        g_hooked_libs[g_hooked_lib_count++] = {base, gen};
    }
}

static int phdr_callback(struct dl_phdr_info* info, size_t size, void* data) {
    if (!info || !should_hook_library(info->dlpi_name)) {
        return 0;
    }
    if (is_lib_already_hooked_at_gen(static_cast<uintptr_t>(info->dlpi_addr), g_hook_count)) {
        return 0;
    }

    IterateContext* ctx = static_cast<IterateContext*>(data);
    uintptr_t dlpi_addr = static_cast<uintptr_t>(info->dlpi_addr);
    uintptr_t min_vaddr = UINTPTR_MAX;
    uintptr_t max_vaddr = 0;
    const ElfW_Phdr* dyn_phdr = nullptr;

    for (ElfW(Half) i = 0; i < info->dlpi_phnum; i++) {
        const ElfW_Phdr& ph = info->dlpi_phdr[i];
        if (ph.p_type == PT_LOAD) {
            uintptr_t seg_start = ph.p_vaddr;
            uintptr_t seg_end = ph.p_vaddr + ph.p_memsz;
            if (seg_start < min_vaddr) min_vaddr = seg_start;
            if (seg_end > max_vaddr) max_vaddr = seg_end;
        } else if (ph.p_type == PT_DYNAMIC) {
            dyn_phdr = &ph;
        }
    }

    if (!dyn_phdr || min_vaddr == UINTPTR_MAX) {
        return 0;
    }
    uintptr_t load_start = dlpi_addr + min_vaddr;
    uintptr_t load_end = dlpi_addr + max_vaddr;
    uintptr_t dyn_addr = dlpi_addr + dyn_phdr->p_vaddr;
    if (!find_range_for_addr(ctx->ranges, ctx->range_count, dyn_addr, nullptr)) {
        return 0;
    }

    const ElfW_Dyn* dyn = reinterpret_cast<const ElfW_Dyn*>(dyn_addr);
    uintptr_t raw_strtab = 0;
    uintptr_t raw_symtab = 0;
    uintptr_t strsz = 0;
    uintptr_t raw_jmprel = 0;
    size_t pltrelsz = 0;
    int pltrel_type = 0;
    uintptr_t raw_rela = 0;
    size_t relasz = 0;
    uintptr_t raw_rel = 0;
    size_t relsz = 0;

    size_t max_dyn_entries = dyn_phdr->p_memsz / sizeof(ElfW_Dyn);
    for (size_t i = 0; i < max_dyn_entries && dyn[i].d_tag != DT_NULL; i++) {
        switch (dyn[i].d_tag) {
            case DT_STRTAB: raw_strtab = dyn[i].d_un.d_ptr; break;
            case DT_STRSZ: strsz = dyn[i].d_un.d_val; break;
            case DT_SYMTAB: raw_symtab = dyn[i].d_un.d_ptr; break;
            case DT_JMPREL: raw_jmprel = dyn[i].d_un.d_ptr; break;
            case DT_PLTRELSZ: pltrelsz = dyn[i].d_un.d_val; break;
            case DT_PLTREL: pltrel_type = static_cast<int>(dyn[i].d_un.d_val); break;
            case DT_RELA: raw_rela = dyn[i].d_un.d_ptr; break;
            case DT_RELASZ: relasz = dyn[i].d_un.d_val; break;
            case DT_REL: raw_rel = dyn[i].d_un.d_ptr; break;
            case DT_RELSZ: relsz = dyn[i].d_un.d_val; break;
            default: break;
        }
    }

    uintptr_t strtab_addr = normalize_elf_ptr(raw_strtab, dlpi_addr, load_start, load_end, ctx->ranges, ctx->range_count);
    uintptr_t symtab_addr = normalize_elf_ptr(raw_symtab, dlpi_addr, load_start, load_end, ctx->ranges, ctx->range_count);
    if (!strtab_addr || !symtab_addr) {
        return 0;
    }

    const char* strtab = reinterpret_cast<const char*>(strtab_addr);
    const ElfW_Sym* symtab = reinterpret_cast<const ElfW_Sym*>(symtab_addr);

    auto process_rela = [&](uintptr_t table_raw, size_t byte_size) {
        uintptr_t addr = normalize_elf_ptr(table_raw, dlpi_addr, load_start, load_end, ctx->ranges, ctx->range_count);
        if (!addr || byte_size < sizeof(ElfW_Rela)) return;
        const ElfW_Rela* relas = reinterpret_cast<const ElfW_Rela*>(addr);
        size_t n = byte_size / sizeof(ElfW_Rela);
        for (size_t i = 0; i < n; i++) {
            uint64_t rtype = ELFW_R_TYPE(relas[i].r_info);
            if (rtype != R_JUMP_SLOT && rtype != R_GLOB_DAT && rtype != R_ABS_SLOT) continue;
            uint64_t sym_idx = ELFW_R_SYM(relas[i].r_info);
            uint32_t name_off = symtab[sym_idx].st_name;
            if (strsz > 0 && name_off >= strsz) continue;
            const char* sym_name = strtab + name_off;
            const CsPltHookEntry* hook = match_hook(sym_name);
            if (!hook) continue;
            uintptr_t slot = dlpi_addr + static_cast<uintptr_t>(relas[i].r_offset);
            patch_got_slot(slot, hook, ctx->ranges, ctx->range_count, ctx->page_size);
        }
    };

    auto process_rel = [&](uintptr_t table_raw, size_t byte_size) {
        uintptr_t addr = normalize_elf_ptr(table_raw, dlpi_addr, load_start, load_end, ctx->ranges, ctx->range_count);
        if (!addr || byte_size < sizeof(ElfW_Rel)) return;
        const ElfW_Rel* rels = reinterpret_cast<const ElfW_Rel*>(addr);
        size_t n = byte_size / sizeof(ElfW_Rel);
        for (size_t i = 0; i < n; i++) {
            uint64_t rtype = ELFW_R_TYPE(rels[i].r_info);
            if (rtype != R_JUMP_SLOT && rtype != R_GLOB_DAT && rtype != R_ABS_SLOT) continue;
            uint64_t sym_idx = ELFW_R_SYM(rels[i].r_info);
            uint32_t name_off = symtab[sym_idx].st_name;
            if (strsz > 0 && name_off >= strsz) continue;
            const char* sym_name = strtab + name_off;
            const CsPltHookEntry* hook = match_hook(sym_name);
            if (!hook) continue;
            uintptr_t slot = dlpi_addr + static_cast<uintptr_t>(rels[i].r_offset);
            patch_got_slot(slot, hook, ctx->ranges, ctx->range_count, ctx->page_size);
        }
    };

    if (raw_jmprel && pltrelsz > 0) {
        if (pltrel_type == DT_RELA) {
            process_rela(raw_jmprel, pltrelsz);
        } else if (pltrel_type == DT_REL) {
            process_rel(raw_jmprel, pltrelsz);
        }
    }
    if (raw_rela && relasz > 0) {
        process_rela(raw_rela, relasz);
    }
    if (raw_rel && relsz > 0) {
        process_rel(raw_rel, relsz);
    }
    mark_lib_hooked_at_gen(dlpi_addr, g_hook_count);
    return 0;
}

static int apply_hooks_locked() {
    if (g_hook_count == 0) return g_patched_slots;
    MemRange* ranges = nullptr;
    size_t range_count = read_readable_maps(&ranges);
    if (!ranges || range_count == 0) {
        free(ranges);
        return g_patched_slots;
    }
    long ps = sysconf(_SC_PAGESIZE);
    size_t page_size = ps > 0 ? static_cast<size_t>(ps) : 4096;

    IterateContext ctx{ranges, range_count, page_size};
    dl_iterate_phdr(phdr_callback, &ctx);

    free(ranges);
    return g_patched_slots;
}

extern "C" int cs_plt_hook_register(const CsPltHookEntry* entries, size_t count) {
    if (!entries || count == 0) return 0;
    pthread_mutex_lock(&g_plt_mutex);
    for (size_t i = 0; i < count && g_hook_count < MAX_HOOKS; i++) {
        if (!entries[i].symbol_name || !entries[i].replacement) continue;
        bool updated = false;
        for (size_t j = 0; j < g_hook_count; j++) {
            if (strcmp(g_hooks[j].symbol_name, entries[i].symbol_name) == 0) {
                g_hooks[j] = entries[i];
                updated = true;
                break;
            }
        }
        if (!updated) {
            g_hooks[g_hook_count++] = entries[i];
        }
    }
    int total = apply_hooks_locked();
    pthread_mutex_unlock(&g_plt_mutex);
    LOGI("PLT/GOT registered %zu symbols, total patched slots=%d", g_hook_count, total);
    return total;
}

extern "C" int cs_plt_hook_refresh(void) {
    pthread_mutex_lock(&g_plt_mutex);
    int total = apply_hooks_locked();
    pthread_mutex_unlock(&g_plt_mutex);
    return total;
}

extern "C" int cs_plt_hook_get_patched_count(void) {
    return g_patched_slots;
}
