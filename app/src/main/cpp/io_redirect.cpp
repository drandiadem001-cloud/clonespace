#include "io_redirect.h"
#include "plt_hook.h"
#include "fault_monitor.h"

#include <android/dlext.h>
#include <android/log.h>
#include <dirent.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define LOG_TAG "CloneSpaceNativeIO"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

#ifndef O_TMPFILE
#define O_TMPFILE (__O_TMPFILE | O_DIRECTORY)
#endif

static constexpr size_t MAX_RULES = 128;
static constexpr size_t MAX_PATH_LEN = 512;

struct RedirectRule {
    char src[MAX_PATH_LEN];
    size_t src_len;
    char dst[MAX_PATH_LEN];
    size_t dst_len;
};

static pthread_rwlock_t g_rules_lock = PTHREAD_RWLOCK_INITIALIZER;
static RedirectRule g_rules[MAX_RULES];
static size_t g_rule_count = 0;

static char g_native_lib_dir[MAX_PATH_LEN] = {0};
static char g_host_pkg[192] = {0};
static char g_clone_pkg[192] = {0};
static int g_api_level = 31;
static volatile int g_redirect_enabled = 0;
static volatile int g_root_enabled = 0;

static __thread int t_dlopen_depth = 0;

static size_t trim_trailing_slashes(const char* in, char* out, size_t cap) {
    if (!in || cap == 0) return 0;
    size_t len = strnlen(in, cap - 1);
    while (len > 1 && in[len - 1] == '/') {
        len--;
    }
    memcpy(out, in, len);
    out[len] = '\0';
    return len;
}

static bool is_known_su_path(const char* path) {
    if (!path || path[0] == '\0') return false;
    return strcmp(path, "/system/bin/su") == 0
            || strcmp(path, "/system/xbin/su") == 0
            || strcmp(path, "/sbin/su") == 0
            || strcmp(path, "/vendor/bin/su") == 0
            || strcmp(path, "/su/bin/su") == 0
            || strcmp(path, "/data/local/su") == 0
            || strcmp(path, "/data/local/bin/su") == 0
            || strcmp(path, "/data/local/xbin/su") == 0
            || strcmp(path, "su") == 0;
}

static bool should_hide_su_path(const char* path) {
    return g_redirect_enabled && !g_root_enabled && is_known_su_path(path);
}

static const char* relocate_exec_path(const char* path, char* buf, size_t buf_cap) {
    if (!path) return nullptr;
    if (g_redirect_enabled && g_root_enabled && strcmp(path, "su") == 0) {
        return cs_io_relocate_path("/system/xbin/su", buf, buf_cap);
    }
    return cs_io_relocate_path(path, buf, buf_cap);
}

extern "C" void cs_io_init(int api_level, const char* host_pkg, const char* clone_pkg) {
    g_api_level = api_level;
    pthread_rwlock_wrlock(&g_rules_lock);
    if (host_pkg) {
        snprintf(g_host_pkg, sizeof(g_host_pkg), "%s", host_pkg);
    } else {
        g_host_pkg[0] = '\0';
    }
    if (clone_pkg) {
        snprintf(g_clone_pkg, sizeof(g_clone_pkg), "%s", clone_pkg);
    } else {
        g_clone_pkg[0] = '\0';
    }
    pthread_rwlock_unlock(&g_rules_lock);
    LOGI("Initialized native IO engine api=%d host=%s clone=%s", api_level, g_host_pkg, g_clone_pkg);
}

extern "C" void cs_io_set_native_lib_dir(const char* native_lib_dir) {
    pthread_rwlock_wrlock(&g_rules_lock);
    if (native_lib_dir && native_lib_dir[0] != '\0') {
        trim_trailing_slashes(native_lib_dir, g_native_lib_dir, sizeof(g_native_lib_dir));
    } else {
        g_native_lib_dir[0] = '\0';
    }
    pthread_rwlock_unlock(&g_rules_lock);
}

extern "C" void cs_io_set_root_enabled(int enabled) {
    g_root_enabled = enabled ? 1 : 0;
}

extern "C" void cs_io_clear_rules(void) {
    pthread_rwlock_wrlock(&g_rules_lock);
    g_rule_count = 0;
    pthread_rwlock_unlock(&g_rules_lock);
}

extern "C" void cs_io_add_redirect_rule(const char* src_prefix, const char* dst_prefix) {
    if (!src_prefix || !dst_prefix || src_prefix[0] == '\0' || dst_prefix[0] == '\0') return;
    char clean_src[MAX_PATH_LEN];
    char clean_dst[MAX_PATH_LEN];
    size_t slen = trim_trailing_slashes(src_prefix, clean_src, sizeof(clean_src));
    size_t dlen = trim_trailing_slashes(dst_prefix, clean_dst, sizeof(clean_dst));
    if (slen == 0 || dlen == 0 || strcmp(clean_src, clean_dst) == 0) return;

    pthread_rwlock_wrlock(&g_rules_lock);
    for (size_t i = 0; i < g_rule_count; i++) {
        if (strcmp(g_rules[i].src, clean_src) == 0) {
            memcpy(g_rules[i].dst, clean_dst, dlen + 1);
            g_rules[i].dst_len = dlen;
            pthread_rwlock_unlock(&g_rules_lock);
            return;
        }
    }
    if (g_rule_count < MAX_RULES) {
        RedirectRule& r = g_rules[g_rule_count++];
        memcpy(r.src, clean_src, slen + 1);
        r.src_len = slen;
        memcpy(r.dst, clean_dst, dlen + 1);
        r.dst_len = dlen;
        // Keep longest src prefix first so specific paths (e.g. .../files) match before parent rules
        for (size_t i = g_rule_count - 1; i > 0; i--) {
            if (g_rules[i].src_len > g_rules[i - 1].src_len) {
                RedirectRule tmp = g_rules[i - 1];
                g_rules[i - 1] = g_rules[i];
                g_rules[i] = tmp;
            } else {
                break;
            }
        }
    }
    pthread_rwlock_unlock(&g_rules_lock);
}

extern "C" int cs_io_get_rule_count(void) {
    pthread_rwlock_rdlock(&g_rules_lock);
    int n = static_cast<int>(g_rule_count);
    pthread_rwlock_unlock(&g_rules_lock);
    return n;
}

static inline bool is_redirect_candidate_path(const char* path) {
    if (!path || !g_redirect_enabled || path[0] != '/') {
        return false;
    }
    return strncmp(path, "/data/", 6) == 0
            || strncmp(path, "/storage/", 9) == 0
            || strncmp(path, "/sdcard", 7) == 0
            || strncmp(path, "/mnt/", 5) == 0
            || strncmp(path, "/system/", 8) == 0
            || strncmp(path, "/sbin/", 6) == 0
            || strncmp(path, "/su/", 4) == 0
            || strncmp(path, "/vendor/", 8) == 0;
}

static bool should_skip_plt_refresh_for_path(const char* path) {
    if (!path || path[0] != '/') return false;
    if (strncmp(path, "/system/", 8) == 0
            || strncmp(path, "/apex/", 6) == 0
            || strncmp(path, "/vendor/", 8) == 0
            || strncmp(path, "/product/", 9) == 0
            || strncmp(path, "/system_ext/", 12) == 0) {
        const char* slash = strrchr(path, '/');
        const char* base = slash ? (slash + 1) : path;
        if (strcmp(base, "libsqlite.so") == 0
                || strcmp(base, "libandroid_runtime.so") == 0
                || strcmp(base, "libjavacore.so") == 0
                || strcmp(base, "libopenjdk.so") == 0) {
            return false;
        }
        return true;
    }
    return false;
}

extern "C" const char* cs_io_relocate_path(const char* path, char* buf, size_t buf_cap) {
    if (!is_redirect_candidate_path(path)) {
        return path;
    }

    pthread_rwlock_rdlock(&g_rules_lock);
    for (size_t i = 0; i < g_rule_count; i++) {
        const RedirectRule& r = g_rules[i];
        if (strncmp(path, r.src, r.src_len) == 0) {
            char boundary = path[r.src_len];
            if (boundary == '\0' || boundary == '/') {
                const char* tail = path + r.src_len;
                size_t tail_len = strlen(tail);
                if (r.dst_len + tail_len < buf_cap) {
                    memcpy(buf, r.dst, r.dst_len);
                    memcpy(buf + r.dst_len, tail, tail_len + 1);
                    pthread_rwlock_unlock(&g_rules_lock);
                    return buf;
                }
            }
        }
    }
    pthread_rwlock_unlock(&g_rules_lock);
    return path;
}

static const char* relocate_so_path(const char* filename, char* buf, size_t buf_cap) {
    if (!filename || filename[0] == '\0') return filename;
    if (filename[0] == '/') {
        return cs_io_relocate_path(filename, buf, buf_cap);
    }
    // Resolve bare shared library name inside clone nativeLibDir if present
    if (!strchr(filename, '/')) {
        pthread_rwlock_rdlock(&g_rules_lock);
        if (g_native_lib_dir[0] != '\0') {
            int n = snprintf(buf, buf_cap, "%s/%s", g_native_lib_dir, filename);
            pthread_rwlock_unlock(&g_rules_lock);
            if (n > 0 && static_cast<size_t>(n) < buf_cap && access(buf, F_OK) == 0) {
                return buf;
            }
            return filename;
        }
        pthread_rwlock_unlock(&g_rules_lock);
    }
    return filename;
}

// ==================== Hook Replacements ====================

__attribute__((noinline))
static int open_redirect_slow(const char* pathname, int flags, bool has_mode, mode_t mode) {
    char buf[PATH_MAX];
    const char* target = cs_io_relocate_path(pathname, buf, sizeof(buf));
    int fd = has_mode ? open(target, flags, mode) : open(target, flags);
    if (fd < 0) {
        cs_fault_record_io_error("open", target, errno);
    }
    return fd;
}

static int hook_open(const char* pathname, int flags, ...) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    bool has_mode = (flags & (O_CREAT | O_TMPFILE)) != 0;
    mode_t mode = 0;
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (!is_redirect_candidate_path(pathname)) {
        return has_mode ? open(pathname, flags, mode) : open(pathname, flags);
    }
    return open_redirect_slow(pathname, flags, has_mode, mode);
}

static int hook_open64(const char* pathname, int flags, ...) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    bool has_mode = (flags & (O_CREAT | O_TMPFILE)) != 0;
    mode_t mode = 0;
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (!is_redirect_candidate_path(pathname)) {
        return has_mode ? open(pathname, flags, mode) : open(pathname, flags);
    }
    return open_redirect_slow(pathname, flags, has_mode, mode);
}

__attribute__((noinline))
static int open_2_redirect_slow(const char* pathname, int flags) {
    char buf[PATH_MAX];
    return __open_2(cs_io_relocate_path(pathname, buf, sizeof(buf)), flags);
}

static int hook___open_2(const char* pathname, int flags) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return __open_2(pathname, flags);
    }
    return open_2_redirect_slow(pathname, flags);
}

__attribute__((noinline))
static int openat_redirect_slow(int dirfd, const char* pathname, int flags, bool has_mode, mode_t mode) {
    char buf[PATH_MAX];
    const char* target = cs_io_relocate_path(pathname, buf, sizeof(buf));
    int fd = has_mode ? openat(dirfd, target, flags, mode) : openat(dirfd, target, flags);
    if (fd < 0) {
        cs_fault_record_io_error("openat", target, errno);
    }
    return fd;
}

static int hook_openat(int dirfd, const char* pathname, int flags, ...) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    bool has_mode = (flags & (O_CREAT | O_TMPFILE)) != 0;
    mode_t mode = 0;
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (!is_redirect_candidate_path(pathname)) {
        return has_mode ? openat(dirfd, pathname, flags, mode) : openat(dirfd, pathname, flags);
    }
    return openat_redirect_slow(dirfd, pathname, flags, has_mode, mode);
}

static int hook_openat64(int dirfd, const char* pathname, int flags, ...) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    bool has_mode = (flags & (O_CREAT | O_TMPFILE)) != 0;
    mode_t mode = 0;
    if (has_mode) {
        va_list ap;
        va_start(ap, flags);
        mode = static_cast<mode_t>(va_arg(ap, int));
        va_end(ap);
    }
    if (!is_redirect_candidate_path(pathname)) {
        return has_mode ? openat(dirfd, pathname, flags, mode) : openat(dirfd, pathname, flags);
    }
    return openat_redirect_slow(dirfd, pathname, flags, has_mode, mode);
}

__attribute__((noinline))
static int openat_2_redirect_slow(int dirfd, const char* pathname, int flags) {
    char buf[PATH_MAX];
    return __openat_2(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), flags);
}

static int hook___openat_2(int dirfd, const char* pathname, int flags) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return __openat_2(dirfd, pathname, flags);
    }
    return openat_2_redirect_slow(dirfd, pathname, flags);
}

__attribute__((noinline))
static int access_redirect_slow(const char* pathname, int mode) {
    char buf[PATH_MAX];
    return access(cs_io_relocate_path(pathname, buf, sizeof(buf)), mode);
}

static int hook_access(const char* pathname, int mode) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return access(pathname, mode);
    }
    return access_redirect_slow(pathname, mode);
}

__attribute__((noinline))
static int faccessat_redirect_slow(int dirfd, const char* pathname, int mode, int flags) {
    char buf[PATH_MAX];
    return faccessat(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), mode, flags);
}

static int hook_faccessat(int dirfd, const char* pathname, int mode, int flags) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return faccessat(dirfd, pathname, mode, flags);
    }
    return faccessat_redirect_slow(dirfd, pathname, mode, flags);
}

typedef int (*faccessat2_fn)(int, const char*, int, int);

static int hook_faccessat2(int dirfd, const char* pathname, int mode, int flags) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    static faccessat2_fn real_fn = reinterpret_cast<faccessat2_fn>(dlsym(RTLD_NEXT, "faccessat2"));
    if (!real_fn) {
        return hook_faccessat(dirfd, pathname, mode, flags);
    }
    if (!is_redirect_candidate_path(pathname)) {
        return real_fn(dirfd, pathname, mode, flags);
    }
    char buf[PATH_MAX];
    return real_fn(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), mode, flags);
}

__attribute__((noinline))
static int stat_redirect_slow(const char* pathname, struct stat* statbuf) {
    char buf[PATH_MAX];
    return stat(cs_io_relocate_path(pathname, buf, sizeof(buf)), statbuf);
}

static int hook_stat(const char* pathname, struct stat* statbuf) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return stat(pathname, statbuf);
    }
    return stat_redirect_slow(pathname, statbuf);
}

__attribute__((noinline))
static int stat64_redirect_slow(const char* pathname, struct stat64* statbuf) {
    char buf[PATH_MAX];
    return stat64(cs_io_relocate_path(pathname, buf, sizeof(buf)), statbuf);
}

static int hook_stat64(const char* pathname, struct stat64* statbuf) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return stat64(pathname, statbuf);
    }
    return stat64_redirect_slow(pathname, statbuf);
}

__attribute__((noinline))
static int lstat_redirect_slow(const char* pathname, struct stat* statbuf) {
    char buf[PATH_MAX];
    return lstat(cs_io_relocate_path(pathname, buf, sizeof(buf)), statbuf);
}

static int hook_lstat(const char* pathname, struct stat* statbuf) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return lstat(pathname, statbuf);
    }
    return lstat_redirect_slow(pathname, statbuf);
}

__attribute__((noinline))
static int lstat64_redirect_slow(const char* pathname, struct stat64* statbuf) {
    char buf[PATH_MAX];
    return lstat64(cs_io_relocate_path(pathname, buf, sizeof(buf)), statbuf);
}

static int hook_lstat64(const char* pathname, struct stat64* statbuf) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return lstat64(pathname, statbuf);
    }
    return lstat64_redirect_slow(pathname, statbuf);
}

__attribute__((noinline))
static int fstatat_redirect_slow(int dirfd, const char* pathname, struct stat* statbuf, int flags) {
    char buf[PATH_MAX];
    return fstatat(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), statbuf, flags);
}

static int hook_fstatat(int dirfd, const char* pathname, struct stat* statbuf, int flags) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return fstatat(dirfd, pathname, statbuf, flags);
    }
    return fstatat_redirect_slow(dirfd, pathname, statbuf, flags);
}

__attribute__((noinline))
static int fstatat64_redirect_slow(int dirfd, const char* pathname, struct stat64* statbuf, int flags) {
    char buf[PATH_MAX];
    return fstatat64(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), statbuf, flags);
}

static int hook_fstatat64(int dirfd, const char* pathname, struct stat64* statbuf, int flags) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    if (!is_redirect_candidate_path(pathname)) {
        return fstatat64(dirfd, pathname, statbuf, flags);
    }
    return fstatat64_redirect_slow(dirfd, pathname, statbuf, flags);
}

typedef int (*statx_fn)(int, const char*, int, unsigned int, void*);

static int hook_statx(int dirfd, const char* pathname, int flags, unsigned int mask, void* statxbuf) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    static statx_fn real_fn = reinterpret_cast<statx_fn>(dlsym(RTLD_NEXT, "statx"));
    if (!real_fn) {
        errno = ENOSYS;
        return -1;
    }
    if (!is_redirect_candidate_path(pathname)) {
        return real_fn(dirfd, pathname, flags, mask, statxbuf);
    }
    char buf[PATH_MAX];
    return real_fn(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), flags, mask, statxbuf);
}

__attribute__((noinline))
static int mkdir_redirect_slow(const char* pathname, mode_t mode) {
    char buf[PATH_MAX];
    return mkdir(cs_io_relocate_path(pathname, buf, sizeof(buf)), mode);
}

static int hook_mkdir(const char* pathname, mode_t mode) {
    if (!is_redirect_candidate_path(pathname)) return mkdir(pathname, mode);
    return mkdir_redirect_slow(pathname, mode);
}

__attribute__((noinline))
static int mkdirat_redirect_slow(int dirfd, const char* pathname, mode_t mode) {
    char buf[PATH_MAX];
    return mkdirat(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), mode);
}

static int hook_mkdirat(int dirfd, const char* pathname, mode_t mode) {
    if (!is_redirect_candidate_path(pathname)) return mkdirat(dirfd, pathname, mode);
    return mkdirat_redirect_slow(dirfd, pathname, mode);
}

__attribute__((noinline))
static int rmdir_redirect_slow(const char* pathname) {
    char buf[PATH_MAX];
    return rmdir(cs_io_relocate_path(pathname, buf, sizeof(buf)));
}

static int hook_rmdir(const char* pathname) {
    if (!is_redirect_candidate_path(pathname)) return rmdir(pathname);
    return rmdir_redirect_slow(pathname);
}

__attribute__((noinline))
static int unlink_redirect_slow(const char* pathname) {
    char buf[PATH_MAX];
    return unlink(cs_io_relocate_path(pathname, buf, sizeof(buf)));
}

static int hook_unlink(const char* pathname) {
    if (!is_redirect_candidate_path(pathname)) return unlink(pathname);
    return unlink_redirect_slow(pathname);
}

__attribute__((noinline))
static int unlinkat_redirect_slow(int dirfd, const char* pathname, int flags) {
    char buf[PATH_MAX];
    return unlinkat(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), flags);
}

static int hook_unlinkat(int dirfd, const char* pathname, int flags) {
    if (!is_redirect_candidate_path(pathname)) return unlinkat(dirfd, pathname, flags);
    return unlinkat_redirect_slow(dirfd, pathname, flags);
}

__attribute__((noinline))
static int remove_redirect_slow(const char* pathname) {
    char buf[PATH_MAX];
    return remove(cs_io_relocate_path(pathname, buf, sizeof(buf)));
}

static int hook_remove(const char* pathname) {
    if (!is_redirect_candidate_path(pathname)) return remove(pathname);
    return remove_redirect_slow(pathname);
}

__attribute__((noinline))
static int rename_redirect_slow(const char* oldpath, const char* newpath) {
    char old_buf[PATH_MAX];
    char new_buf[PATH_MAX];
    return rename(cs_io_relocate_path(oldpath, old_buf, sizeof(old_buf)),
                  cs_io_relocate_path(newpath, new_buf, sizeof(new_buf)));
}

static int hook_rename(const char* oldpath, const char* newpath) {
    if (!is_redirect_candidate_path(oldpath) && !is_redirect_candidate_path(newpath)) {
        return rename(oldpath, newpath);
    }
    return rename_redirect_slow(oldpath, newpath);
}

__attribute__((noinline))
static int renameat_redirect_slow(int olddirfd, const char* oldpath, int newdirfd, const char* newpath) {
    char old_buf[PATH_MAX];
    char new_buf[PATH_MAX];
    return renameat(olddirfd, cs_io_relocate_path(oldpath, old_buf, sizeof(old_buf)),
                    newdirfd, cs_io_relocate_path(newpath, new_buf, sizeof(new_buf)));
}

static int hook_renameat(int olddirfd, const char* oldpath, int newdirfd, const char* newpath) {
    if (!is_redirect_candidate_path(oldpath) && !is_redirect_candidate_path(newpath)) {
        return renameat(olddirfd, oldpath, newdirfd, newpath);
    }
    return renameat_redirect_slow(olddirfd, oldpath, newdirfd, newpath);
}

__attribute__((noinline))
static int chmod_redirect_slow(const char* pathname, mode_t mode) {
    char buf[PATH_MAX];
    return chmod(cs_io_relocate_path(pathname, buf, sizeof(buf)), mode);
}

static int hook_chmod(const char* pathname, mode_t mode) {
    if (!is_redirect_candidate_path(pathname)) return chmod(pathname, mode);
    return chmod_redirect_slow(pathname, mode);
}

__attribute__((noinline))
static int fchmodat_redirect_slow(int dirfd, const char* pathname, mode_t mode, int flags) {
    char buf[PATH_MAX];
    return fchmodat(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), mode, flags);
}

static int hook_fchmodat(int dirfd, const char* pathname, mode_t mode, int flags) {
    if (!is_redirect_candidate_path(pathname)) return fchmodat(dirfd, pathname, mode, flags);
    return fchmodat_redirect_slow(dirfd, pathname, mode, flags);
}

__attribute__((noinline))
static int chown_redirect_slow(const char* pathname, uid_t owner, gid_t group) {
    char buf[PATH_MAX];
    return chown(cs_io_relocate_path(pathname, buf, sizeof(buf)), owner, group);
}

static int hook_chown(const char* pathname, uid_t owner, gid_t group) {
    if (!is_redirect_candidate_path(pathname)) return chown(pathname, owner, group);
    return chown_redirect_slow(pathname, owner, group);
}

__attribute__((noinline))
static int truncate_redirect_slow(const char* path, off_t length) {
    char buf[PATH_MAX];
    return truncate(cs_io_relocate_path(path, buf, sizeof(buf)), length);
}

static int hook_truncate(const char* path, off_t length) {
    if (!is_redirect_candidate_path(path)) return truncate(path, length);
    return truncate_redirect_slow(path, length);
}

__attribute__((noinline))
static ssize_t readlink_redirect_slow(const char* pathname, char* out, size_t bufsiz) {
    char buf[PATH_MAX];
    return readlink(cs_io_relocate_path(pathname, buf, sizeof(buf)), out, bufsiz);
}

static ssize_t hook_readlink(const char* pathname, char* out, size_t bufsiz) {
    if (!is_redirect_candidate_path(pathname)) return readlink(pathname, out, bufsiz);
    return readlink_redirect_slow(pathname, out, bufsiz);
}

__attribute__((noinline))
static ssize_t readlinkat_redirect_slow(int dirfd, const char* pathname, char* out, size_t bufsiz) {
    char buf[PATH_MAX];
    return readlinkat(dirfd, cs_io_relocate_path(pathname, buf, sizeof(buf)), out, bufsiz);
}

static ssize_t hook_readlinkat(int dirfd, const char* pathname, char* out, size_t bufsiz) {
    if (!is_redirect_candidate_path(pathname)) return readlinkat(dirfd, pathname, out, bufsiz);
    return readlinkat_redirect_slow(dirfd, pathname, out, bufsiz);
}

__attribute__((noinline))
static char* realpath_redirect_slow(const char* path, char* resolved_path) {
    char buf[PATH_MAX];
    return realpath(cs_io_relocate_path(path, buf, sizeof(buf)), resolved_path);
}

static char* hook_realpath(const char* path, char* resolved_path) {
    if (should_hide_su_path(path)) { errno = ENOENT; return nullptr; }
    if (!is_redirect_candidate_path(path)) return realpath(path, resolved_path);
    return realpath_redirect_slow(path, resolved_path);
}

__attribute__((noinline))
static DIR* opendir_redirect_slow(const char* name) {
    char buf[PATH_MAX];
    return opendir(cs_io_relocate_path(name, buf, sizeof(buf)));
}

static DIR* hook_opendir(const char* name) {
    if (!is_redirect_candidate_path(name)) return opendir(name);
    return opendir_redirect_slow(name);
}

typedef int (*scandir_fn)(const char*, struct dirent***, int (*)(const struct dirent*),
                          int (*)(const struct dirent**, const struct dirent**));

static int hook_scandir(const char* dirp, struct dirent*** namelist,
                        int (*filter)(const struct dirent*),
                        int (*compar)(const struct dirent**, const struct dirent**)) {
    static scandir_fn real_fn = reinterpret_cast<scandir_fn>(dlsym(RTLD_NEXT, "scandir"));
    if (!real_fn) {
        errno = ENOSYS;
        return -1;
    }
    if (!is_redirect_candidate_path(dirp)) {
        return real_fn(dirp, namelist, filter, compar);
    }
    char buf[PATH_MAX];
    return real_fn(cs_io_relocate_path(dirp, buf, sizeof(buf)), namelist, filter, compar);
}

typedef int (*scandir64_fn)(const char*, void*, void*, void*);

static int hook_scandir64(const char* dirp, void* namelist, void* filter, void* compar) {
    static scandir64_fn real_fn = reinterpret_cast<scandir64_fn>(dlsym(RTLD_NEXT, "scandir64"));
    if (!real_fn) {
        errno = ENOSYS;
        return -1;
    }
    if (!is_redirect_candidate_path(dirp)) {
        return real_fn(dirp, namelist, filter, compar);
    }
    char buf[PATH_MAX];
    return real_fn(cs_io_relocate_path(dirp, buf, sizeof(buf)), namelist, filter, compar);
}

__attribute__((noinline))
static FILE* fopen_redirect_slow(const char* pathname, const char* mode) {
    char buf[PATH_MAX];
    const char* target = cs_io_relocate_path(pathname, buf, sizeof(buf));
    FILE* fp = fopen(target, mode);
    if (!fp) {
        cs_fault_record_io_error("fopen", target, errno);
    }
    return fp;
}

static FILE* hook_fopen(const char* pathname, const char* mode) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return nullptr; }
    if (!is_redirect_candidate_path(pathname)) return fopen(pathname, mode);
    return fopen_redirect_slow(pathname, mode);
}

typedef FILE* (*fopen64_fn)(const char*, const char*);

static FILE* hook_fopen64(const char* pathname, const char* mode) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return nullptr; }
    static fopen64_fn real_fn = reinterpret_cast<fopen64_fn>(dlsym(RTLD_NEXT, "fopen64"));
    if (!real_fn) {
        return hook_fopen(pathname, mode);
    }
    if (!is_redirect_candidate_path(pathname)) {
        return real_fn(pathname, mode);
    }
    char buf[PATH_MAX];
    const char* target = cs_io_relocate_path(pathname, buf, sizeof(buf));
    FILE* fp = real_fn(target, mode);
    if (!fp) {
        cs_fault_record_io_error("fopen64", target, errno);
    }
    return fp;
}

__attribute__((noinline))
static FILE* freopen_redirect_slow(const char* pathname, const char* mode, FILE* stream) {
    char buf[PATH_MAX];
    return freopen(cs_io_relocate_path(pathname, buf, sizeof(buf)), mode, stream);
}

static FILE* hook_freopen(const char* pathname, const char* mode, FILE* stream) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return nullptr; }
    if (!is_redirect_candidate_path(pathname)) return freopen(pathname, mode, stream);
    return freopen_redirect_slow(pathname, mode, stream);
}

typedef FILE* (*freopen64_fn)(const char*, const char*, FILE*);

static FILE* hook_freopen64(const char* pathname, const char* mode, FILE* stream) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return nullptr; }
    static freopen64_fn real_fn = reinterpret_cast<freopen64_fn>(dlsym(RTLD_NEXT, "freopen64"));
    if (!real_fn) {
        return hook_freopen(pathname, mode, stream);
    }
    if (!is_redirect_candidate_path(pathname)) {
        return real_fn(pathname, mode, stream);
    }
    char buf[PATH_MAX];
    return real_fn(cs_io_relocate_path(pathname, buf, sizeof(buf)), mode, stream);
}

static int hook_execve(const char* pathname, char* const argv[], char* const envp[]) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    char buf[PATH_MAX];
    return execve(relocate_exec_path(pathname, buf, sizeof(buf)), argv, envp);
}

static int hook_execv(const char* pathname, char* const argv[]) {
    if (should_hide_su_path(pathname)) { errno = ENOENT; return -1; }
    char buf[PATH_MAX];
    return execv(relocate_exec_path(pathname, buf, sizeof(buf)), argv);
}

static int hook_execvp(const char* file, char* const argv[]) {
    if (should_hide_su_path(file)) { errno = ENOENT; return -1; }
    char buf[PATH_MAX];
    return execvp(relocate_exec_path(file, buf, sizeof(buf)), argv);
}

typedef int (*posix_spawn_fn)(pid_t*, const char*, const void*, const void*, char* const[], char* const[]);

static int hook_posix_spawn(
        pid_t* pid,
        const char* path,
        const void* file_actions,
        const void* attrp,
        char* const argv[],
        char* const envp[]) {
    if (should_hide_su_path(path)) {
        return ENOENT;
    }
    static posix_spawn_fn real_fn = reinterpret_cast<posix_spawn_fn>(dlsym(RTLD_NEXT, "posix_spawn"));
    if (!real_fn) {
        return ENOSYS;
    }
    char buf[PATH_MAX];
    return real_fn(pid, relocate_exec_path(path, buf, sizeof(buf)), file_actions, attrp, argv, envp);
}

static int hook_posix_spawnp(
        pid_t* pid,
        const char* file,
        const void* file_actions,
        const void* attrp,
        char* const argv[],
        char* const envp[]) {
    if (should_hide_su_path(file)) {
        return ENOENT;
    }
    static posix_spawn_fn real_fn = reinterpret_cast<posix_spawn_fn>(dlsym(RTLD_NEXT, "posix_spawnp"));
    if (!real_fn) {
        return ENOSYS;
    }
    char buf[PATH_MAX];
    return real_fn(pid, relocate_exec_path(file, buf, sizeof(buf)), file_actions, attrp, argv, envp);
}

static void* hook_dlopen(const char* filename, int flags) {
    char buf[PATH_MAX];
    const char* target = relocate_so_path(filename, buf, sizeof(buf));
    t_dlopen_depth++;
    void* handle = dlopen(target, flags);
    t_dlopen_depth--;
    if (handle != nullptr && t_dlopen_depth == 0 && !should_skip_plt_refresh_for_path(target)) {
        cs_plt_hook_refresh();
    } else if (handle == nullptr && t_dlopen_depth == 0 && target != nullptr
            && ((g_native_lib_dir[0] != '\0' && strncmp(target, g_native_lib_dir, strlen(g_native_lib_dir)) == 0)
                || is_redirect_candidate_path(target))) {
        cs_fault_record_io_error("dlopen", target, errno != 0 ? errno : ENOEXEC);
    }
    return handle;
}

static void* hook_android_dlopen_ext(const char* filename, int flags, const android_dlextinfo* extinfo) {
    char buf[PATH_MAX];
    const char* target = relocate_so_path(filename, buf, sizeof(buf));
    t_dlopen_depth++;
    void* handle = android_dlopen_ext(target, flags, extinfo);
    t_dlopen_depth--;
    if (handle != nullptr && t_dlopen_depth == 0 && !should_skip_plt_refresh_for_path(target)) {
        cs_plt_hook_refresh();
    } else if (handle == nullptr && t_dlopen_depth == 0 && target != nullptr
            && ((g_native_lib_dir[0] != '\0' && strncmp(target, g_native_lib_dir, strlen(g_native_lib_dir)) == 0)
                || is_redirect_candidate_path(target))) {
        cs_fault_record_io_error("dlopen_ext", target, errno != 0 ? errno : ENOEXEC);
    }
    return handle;
}

extern "C" int cs_io_enable_redirect(int hook_loaded_libs) {
    g_redirect_enabled = 1;
    if (!hook_loaded_libs) {
        return cs_plt_hook_get_patched_count();
    }

    static const CsPltHookEntry kIoHooks[] = {
        {"open", reinterpret_cast<void*>(hook_open), nullptr},
        {"open64", reinterpret_cast<void*>(hook_open64), nullptr},
        {"__open_2", reinterpret_cast<void*>(hook___open_2), nullptr},
        {"openat", reinterpret_cast<void*>(hook_openat), nullptr},
        {"openat64", reinterpret_cast<void*>(hook_openat64), nullptr},
        {"__openat_2", reinterpret_cast<void*>(hook___openat_2), nullptr},
        {"access", reinterpret_cast<void*>(hook_access), nullptr},
        {"faccessat", reinterpret_cast<void*>(hook_faccessat), nullptr},
        {"faccessat2", reinterpret_cast<void*>(hook_faccessat2), nullptr},
        {"stat", reinterpret_cast<void*>(hook_stat), nullptr},
        {"stat64", reinterpret_cast<void*>(hook_stat64), nullptr},
        {"statx", reinterpret_cast<void*>(hook_statx), nullptr},
        {"lstat", reinterpret_cast<void*>(hook_lstat), nullptr},
        {"lstat64", reinterpret_cast<void*>(hook_lstat64), nullptr},
        {"fstatat", reinterpret_cast<void*>(hook_fstatat), nullptr},
        {"fstatat64", reinterpret_cast<void*>(hook_fstatat64), nullptr},
        {"mkdir", reinterpret_cast<void*>(hook_mkdir), nullptr},
        {"mkdirat", reinterpret_cast<void*>(hook_mkdirat), nullptr},
        {"rmdir", reinterpret_cast<void*>(hook_rmdir), nullptr},
        {"unlink", reinterpret_cast<void*>(hook_unlink), nullptr},
        {"unlinkat", reinterpret_cast<void*>(hook_unlinkat), nullptr},
        {"remove", reinterpret_cast<void*>(hook_remove), nullptr},
        {"rename", reinterpret_cast<void*>(hook_rename), nullptr},
        {"renameat", reinterpret_cast<void*>(hook_renameat), nullptr},
        {"chmod", reinterpret_cast<void*>(hook_chmod), nullptr},
        {"fchmodat", reinterpret_cast<void*>(hook_fchmodat), nullptr},
        {"chown", reinterpret_cast<void*>(hook_chown), nullptr},
        {"truncate", reinterpret_cast<void*>(hook_truncate), nullptr},
        {"readlink", reinterpret_cast<void*>(hook_readlink), nullptr},
        {"readlinkat", reinterpret_cast<void*>(hook_readlinkat), nullptr},
        {"realpath", reinterpret_cast<void*>(hook_realpath), nullptr},
        {"opendir", reinterpret_cast<void*>(hook_opendir), nullptr},
        {"scandir", reinterpret_cast<void*>(hook_scandir), nullptr},
        {"scandir64", reinterpret_cast<void*>(hook_scandir64), nullptr},
        {"fopen", reinterpret_cast<void*>(hook_fopen), nullptr},
        {"fopen64", reinterpret_cast<void*>(hook_fopen64), nullptr},
        {"freopen", reinterpret_cast<void*>(hook_freopen), nullptr},
        {"freopen64", reinterpret_cast<void*>(hook_freopen64), nullptr},
        {"execve", reinterpret_cast<void*>(hook_execve), nullptr},
        {"execv", reinterpret_cast<void*>(hook_execv), nullptr},
        {"execvp", reinterpret_cast<void*>(hook_execvp), nullptr},
        {"posix_spawn", reinterpret_cast<void*>(hook_posix_spawn), nullptr},
        {"posix_spawnp", reinterpret_cast<void*>(hook_posix_spawnp), nullptr},
        {"dlopen", reinterpret_cast<void*>(hook_dlopen), nullptr},
        {"android_dlopen_ext", reinterpret_cast<void*>(hook_android_dlopen_ext), nullptr},
    };
    return cs_plt_hook_register(kIoHooks, sizeof(kIoHooks) / sizeof(kIoHooks[0]));
}
