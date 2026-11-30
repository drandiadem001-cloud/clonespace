#include "fault_monitor.h"

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>
#include <time.h>
#include <ucontext.h>
#include <unistd.h>

namespace {

constexpr int kMonitoredSignals[] = {
    SIGSEGV,
    SIGABRT,
    SIGBUS,
    SIGILL,
    SIGFPE
};
constexpr size_t kNumSignals = sizeof(kMonitoredSignals) / sizeof(kMonitoredSignals[0]);
constexpr size_t kAltStackSize = 32768;
constexpr size_t kRingSize = 24;

struct NativeFaultEvent {
    long long ts_ms;
    int err_no;
    char op[32];
    char path[384];
};

static struct sigaction g_old_actions[kNumSignals];
static uint8_t g_alt_stack_mem[kAltStackSize];
static char g_crash_log_path[512] = {0};
static char g_proc_label[64] = "host";
static char g_clone_pkg[192] = "-";
static volatile int g_signals_installed = 0;
static volatile sig_atomic_t g_in_signal = 0;

static pthread_mutex_t g_ring_lock = PTHREAD_MUTEX_INITIALIZER;
static NativeFaultEvent g_ring[kRingSize];
static size_t g_ring_head = 0;
static size_t g_ring_count = 0;

static const char* signal_name(int sig) {
    switch (sig) {
        case SIGSEGV: return "SIGSEGV";
        case SIGABRT: return "SIGABRT";
        case SIGBUS:  return "SIGBUS";
        case SIGILL:  return "SIGILL";
        case SIGFPE:  return "SIGFPE";
        default:      return "SIGNATIVE";
    }
}

class AsyncBuf {
public:
    AsyncBuf(char* buf, size_t cap) : buf_(buf), cap_(cap), pos_(0) {
        if (cap_ > 0) buf_[0] = '\0';
    }

    void appendStr(const char* s) {
        if (!s || pos_ + 1 >= cap_) return;
        while (*s && pos_ + 1 < cap_) {
            buf_[pos_++] = *s++;
        }
        buf_[pos_] = '\0';
    }

    void appendChar(char c) {
        if (pos_ + 1 < cap_) {
            buf_[pos_++] = c;
            buf_[pos_] = '\0';
        }
    }

    void appendU64(unsigned long long v) {
        char tmp[32];
        int idx = 0;
        if (v == 0) {
            appendChar('0');
            return;
        }
        while (v > 0 && idx < 32) {
            tmp[idx++] = static_cast<char>('0' + (v % 10ULL));
            v /= 10ULL;
        }
        while (idx > 0) {
            appendChar(tmp[--idx]);
        }
    }

    void appendI64(long long v) {
        if (v < 0) {
            appendChar('-');
            unsigned long long uv = static_cast<unsigned long long>(-(v + 1)) + 1ULL;
            appendU64(uv);
        } else {
            appendU64(static_cast<unsigned long long>(v));
        }
    }

    void appendHex(uintptr_t v) {
        static const char kHex[] = "0123456789abcdef";
        appendStr("0x");
        if (v == 0) {
            appendChar('0');
            return;
        }
        char tmp[sizeof(uintptr_t) * 2];
        int idx = 0;
        while (v > 0 && idx < static_cast<int>(sizeof(tmp))) {
            tmp[idx++] = kHex[v & 0xF];
            v >>= 4;
        }
        while (idx > 0) {
            appendChar(tmp[--idx]);
        }
    }

    size_t length() const { return pos_; }
    const char* data() const { return buf_; }

private:
    char* buf_;
    size_t cap_;
    size_t pos_;
};

static long long now_epoch_ms() {
    struct timespec ts;
    if (clock_gettime(CLOCK_REALTIME, &ts) == 0) {
        return static_cast<long long>(ts.tv_sec) * 1000LL + static_cast<long long>(ts.tv_nsec / 1000000LL);
    }
    return 0LL;
}

static uintptr_t extract_pc_from_ucontext(void* uctx) {
    if (!uctx) return 0;
#if defined(__aarch64__)
    const ucontext_t* uc = static_cast<const ucontext_t*>(uctx);
    return static_cast<uintptr_t>(uc->uc_mcontext.pc);
#elif defined(__arm__)
    const ucontext_t* uc = static_cast<const ucontext_t*>(uctx);
    return static_cast<uintptr_t>(uc->uc_mcontext.arm_pc);
#elif defined(__x86_64__)
    const ucontext_t* uc = static_cast<const ucontext_t*>(uctx);
    return static_cast<uintptr_t>(uc->uc_mcontext.gregs[REG_RIP]);
#elif defined(__i386__)
    const ucontext_t* uc = static_cast<const ucontext_t*>(uctx);
    return static_cast<uintptr_t>(uc->uc_mcontext.gregs[REG_EIP]);
#else
    (void)uctx;
    return 0;
#endif
}

static void write_all_async(int fd, const char* data, size_t len) {
    size_t written = 0;
    while (written < len) {
        ssize_t n = write(fd, data + written, len - written);
        if (n <= 0) {
            if (errno == EINTR) continue;
            break;
        }
        written += static_cast<size_t>(n);
    }
}

static void handle_fatal_signal(int sig, siginfo_t* info, void* ucontext) {
    int idx = -1;
    for (size_t i = 0; i < kNumSignals; ++i) {
        if (kMonitoredSignals[i] == sig) {
            idx = static_cast<int>(i);
            break;
        }
    }

    if (__atomic_exchange_n(&g_in_signal, 1, __ATOMIC_ACQ_REL) == 0 && g_crash_log_path[0] != '\0') {
        char raw[2048];
        AsyncBuf out(raw, sizeof(raw));
        long long ts = now_epoch_ms();
        uintptr_t fault_addr = info ? reinterpret_cast<uintptr_t>(info->si_addr) : 0;
        uintptr_t pc = extract_pc_from_ucontext(ucontext);

        out.appendStr("<<<CLONESPACE_ERROR_V1\n");
        out.appendStr("ts=");
        out.appendI64(ts);
        out.appendStr("\ntime=");
        out.appendI64(ts);
        out.appendStr("\nproc=");
        out.appendStr(g_proc_label[0] ? g_proc_label : "host");
        out.appendStr("\nclone=");
        out.appendStr(g_clone_pkg[0] ? g_clone_pkg : "-");
        out.appendStr("\nslot=");
        out.appendStr(g_proc_label[0] == ':' ? g_proc_label : "-");
        out.appendStr("\ncode=NATIVE_CRASH");
        out.appendStr("\nsev=CRITICAL");
        out.appendStr("\ncat=NATIVE_CRASH");
        out.appendStr("\ncnt=1");
        out.appendStr("\n---\n");
        out.appendStr("FATAL NATIVE SIGNAL ");
        out.appendStr(signal_name(sig));
        out.appendStr(" (sig=");
        out.appendI64(sig);
        out.appendStr(", si_code=");
        out.appendI64(info ? info->si_code : 0);
        out.appendStr(", addr=");
        out.appendHex(fault_addr);
        out.appendStr(", pc=");
        out.appendHex(pc);
        out.appendStr(", pid=");
        out.appendI64(static_cast<long long>(getpid()));
        out.appendStr(", tid=");
        out.appendI64(static_cast<long long>(gettid()));
        out.appendStr(")");

        if (pc != 0) {
            Dl_info dli;
            memset(&dli, 0, sizeof(dli));
            if (dladdr(reinterpret_cast<void*>(pc), &dli) != 0) {
                out.appendStr("\nPC module=");
                out.appendStr(dli.dli_fname ? dli.dli_fname : "<unknown>");
                if (dli.dli_fbase != nullptr) {
                    uintptr_t rel = pc - reinterpret_cast<uintptr_t>(dli.dli_fbase);
                    out.appendStr(" offset=");
                    out.appendHex(rel);
                }
                if (dli.dli_sname != nullptr) {
                    out.appendStr(" sym=");
                    out.appendStr(dli.dli_sname);
                }
            }
        }
        out.appendStr("\n>>>END_ERROR_V1\n");

        int fd = open(g_crash_log_path, O_WRONLY | O_CREAT | O_APPEND | O_CLOEXEC, 0600);
        if (fd >= 0) {
            write_all_async(fd, out.data(), out.length());
            fsync(fd);
            close(fd);
        }
    }

    if (idx >= 0) {
        struct sigaction prev = g_old_actions[idx];
        sigaction(sig, &prev, nullptr);
        if ((prev.sa_flags & SA_SIGINFO) != 0 && prev.sa_sigaction != nullptr) {
            prev.sa_sigaction(sig, info, ucontext);
            return;
        }
        if (prev.sa_handler != SIG_DFL && prev.sa_handler != SIG_IGN && prev.sa_handler != nullptr) {
            prev.sa_handler(sig);
            return;
        }
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

static bool same_str(const char* a, const char* b) {
    if (!a || !b) return false;
    return strcmp(a, b) == 0;
}

static void safe_copy(char* dst, size_t cap, const char* src) {
    if (!dst || cap == 0) return;
    if (!src) {
        dst[0] = '\0';
        return;
    }
    size_t i = 0;
    while (i + 1 < cap && src[i] != '\0') {
        char c = src[i];
        if (c == '\n' || c == '\r' || c == '|') c = ' ';
        dst[i] = c;
        ++i;
    }
    dst[i] = '\0';
}

} // namespace

extern "C" void cs_fault_init(const char* crash_log_path, const char* proc_label, const char* clone_pkg) {
    if (crash_log_path && crash_log_path[0] != '\0') {
        safe_copy(g_crash_log_path, sizeof(g_crash_log_path), crash_log_path);
    }
    if (proc_label && proc_label[0] != '\0') {
        safe_copy(g_proc_label, sizeof(g_proc_label), proc_label);
    }
    if (clone_pkg && clone_pkg[0] != '\0') {
        safe_copy(g_clone_pkg, sizeof(g_clone_pkg), clone_pkg);
    }

    if (__atomic_exchange_n(&g_signals_installed, 1, __ATOMIC_ACQ_REL) == 0) {
        stack_t ss;
        memset(&ss, 0, sizeof(ss));
        ss.ss_sp = g_alt_stack_mem;
        ss.ss_size = kAltStackSize;
        ss.ss_flags = 0;
        sigaltstack(&ss, nullptr);

        for (size_t i = 0; i < kNumSignals; ++i) {
            struct sigaction act;
            memset(&act, 0, sizeof(act));
            act.sa_sigaction = handle_fatal_signal;
            sigemptyset(&act.sa_mask);
            act.sa_flags = SA_SIGINFO | SA_ONSTACK;
            sigaction(kMonitoredSignals[i], &act, &g_old_actions[i]);
        }
    }
}

extern "C" void cs_fault_set_clone(const char* clone_pkg) {
    if (clone_pkg && clone_pkg[0] != '\0') {
        safe_copy(g_clone_pkg, sizeof(g_clone_pkg), clone_pkg);
    } else {
        safe_copy(g_clone_pkg, sizeof(g_clone_pkg), "-");
    }
}

extern "C" void cs_fault_record_io_error(const char* op, const char* path, int err_no) {
    int saved_errno = errno;
    if (!op || !path || path[0] == '\0') {
        errno = saved_errno;
        return;
    }
    // Skip expected ART JIT profile EACCES noise inside app sandboxes
    if (strstr(path, "/data/misc/profiles/") != nullptr || strstr(path, "/primary.prof") != nullptr) {
        errno = saved_errno;
        return;
    }
    // Only capture actionable permission, security, read-only, executable, or FD exhaustion errors
    if (err_no != EACCES && err_no != EPERM && err_no != EROFS
            && err_no != ENOEXEC && err_no != EMFILE && err_no != ENFILE) {
        errno = saved_errno;
        return;
    }

    pthread_mutex_lock(&g_ring_lock);
    // Deduplicate against the 4 most recent buffered events
    size_t check = g_ring_count < 4 ? g_ring_count : 4;
    for (size_t i = 0; i < check; ++i) {
        size_t pos = (g_ring_head + kRingSize - 1 - i) % kRingSize;
        if (g_ring[pos].err_no == err_no
                && same_str(g_ring[pos].op, op)
                && same_str(g_ring[pos].path, path)) {
            pthread_mutex_unlock(&g_ring_lock);
            errno = saved_errno;
            return;
        }
    }

    NativeFaultEvent& slot = g_ring[g_ring_head];
    slot.ts_ms = now_epoch_ms();
    slot.err_no = err_no;
    safe_copy(slot.op, sizeof(slot.op), op);
    safe_copy(slot.path, sizeof(slot.path), path);

    g_ring_head = (g_ring_head + 1) % kRingSize;
    if (g_ring_count < kRingSize) {
        g_ring_count++;
    }
    pthread_mutex_unlock(&g_ring_lock);
    errno = saved_errno;
}

extern "C" size_t cs_fault_drain(char* out_buf, size_t cap) {
    if (!out_buf || cap == 0) return 0;
    out_buf[0] = '\0';

    pthread_mutex_lock(&g_ring_lock);
    if (g_ring_count == 0) {
        pthread_mutex_unlock(&g_ring_lock);
        return 0;
    }

    size_t start = (g_ring_head + kRingSize - g_ring_count) % kRingSize;
    AsyncBuf buf(out_buf, cap);
    for (size_t i = 0; i < g_ring_count; ++i) {
        const NativeFaultEvent& ev = g_ring[(start + i) % kRingSize];
        if (buf.length() + 440 >= cap) break;
        buf.appendI64(ev.ts_ms);
        buf.appendChar('|');
        buf.appendStr(ev.op);
        buf.appendChar('|');
        buf.appendI64(ev.err_no);
        buf.appendChar('|');
        buf.appendStr(ev.path);
        buf.appendChar('\n');
    }
    g_ring_count = 0;
    g_ring_head = 0;
    pthread_mutex_unlock(&g_ring_lock);
    return buf.length();
}
