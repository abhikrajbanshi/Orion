// Compatibility shim for PulseAudio 17.0.0 binaries built against newer Android API levels:
// provides backtrace/backtrace_symbols (added in Android 13 / API 33) and memfd_create (API 30)
// so PulseAudio daemon, pactl, pasink, and pulse_tap run cleanly down to minSdk 28 (Android 9).
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <unwind.h>

#define EXPORT __attribute__((visibility("default")))

struct bt_state {
    void **curr;
    void **end;
};

static _Unwind_Reason_Code bt_unwind_cb(struct _Unwind_Context *ctx, void *arg) {
    struct bt_state *st = (struct bt_state *) arg;
    uintptr_t pc = _Unwind_GetIP(ctx);
    if (pc != 0) {
        if (st->curr >= st->end) return _URC_END_OF_STACK;
        *st->curr++ = (void *) pc;
    }
    return _URC_NO_REASON;
}

EXPORT int backtrace(void **buffer, int size) {
    if (!buffer || size <= 0) return 0;
    struct bt_state st = { buffer, buffer + size };
    _Unwind_Backtrace(bt_unwind_cb, &st);
    return (int) (st.curr - buffer);
}

static size_t format_frame(char *dst, size_t cap, const void *addr) {
    Dl_info info;
    memset(&info, 0, sizeof(info));
    if (dladdr(addr, &info) && info.dli_fname) {
        if (info.dli_sname) {
            uintptr_t off = (uintptr_t) addr - (uintptr_t) info.dli_saddr;
            return (size_t) snprintf(dst, cap, "%s(%s+0x%lx) [%p]",
                                     info.dli_fname, info.dli_sname, (unsigned long) off, addr);
        }
        uintptr_t off = (uintptr_t) addr - (uintptr_t) info.dli_fbase;
        return (size_t) snprintf(dst, cap, "%s(+0x%lx) [%p]",
                                 info.dli_fname, (unsigned long) off, addr);
    }
    return (size_t) snprintf(dst, cap, "[%p]", addr);
}

EXPORT char **backtrace_symbols(void *const *buffer, int size) {
    if (!buffer || size <= 0) return NULL;
    size_t str_bytes = 0;
    for (int i = 0; i < size; i++) {
        str_bytes += format_frame(NULL, 0, buffer[i]) + 1;
    }
    size_t ptr_bytes = (size_t) size * sizeof(char *);
    char **out = (char **) malloc(ptr_bytes + str_bytes);
    if (!out) return NULL;
    char *cursor = ((char *) out) + ptr_bytes;
    size_t remain = str_bytes;
    for (int i = 0; i < size; i++) {
        out[i] = cursor;
        size_t len = format_frame(cursor, remain, buffer[i]) + 1;
        if (len > remain) len = remain;
        cursor += len;
        remain -= len;
    }
    return out;
}

EXPORT void backtrace_symbols_fd(void *const *buffer, int size, int fd) {
    if (!buffer || size <= 0 || fd < 0) return;
    char line[512];
    for (int i = 0; i < size; i++) {
        size_t n = format_frame(line, sizeof(line) - 1, buffer[i]);
        if (n >= sizeof(line) - 1) n = sizeof(line) - 2;
        line[n++] = '\n';
        ssize_t ignored = write(fd, line, n);
        (void) ignored;
    }
}

EXPORT int memfd_create(const char *name, unsigned int flags) {
#ifdef __NR_memfd_create
    return (int) syscall(__NR_memfd_create, name, flags);
#else
    (void) name;
    (void) flags;
    errno = ENOSYS;
    return -1;
#endif
}
