#define _GNU_SOURCE
#include "linx_path.h"

#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <grp.h>
#include <limits.h>
#include <signal.h>
#include <spawn.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/statfs.h>
#include <sys/statvfs.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <sys/types.h>
#include <sys/un.h>
#include <sys/xattr.h>
#include <ucontext.h>
#include <unistd.h>

static void linx_crash_handler(int sig, siginfo_t* info, void* uctx) {
    ucontext_t* uc = (ucontext_t*)uctx;
    unsigned long pc = 0, lr = 0, sp = 0, fp = 0, x0 = 0, x1 = 0, x2 = 0;
#if defined(__aarch64__)
    if (uc) {
        pc = (unsigned long)uc->uc_mcontext.pc;
        lr = (unsigned long)uc->uc_mcontext.regs[30];
        fp = (unsigned long)uc->uc_mcontext.regs[29];
        sp = (unsigned long)uc->uc_mcontext.sp;
        x0 = (unsigned long)uc->uc_mcontext.regs[0];
        x1 = (unsigned long)uc->uc_mcontext.regs[1];
        x2 = (unsigned long)uc->uc_mcontext.regs[2];
    }
#endif
    Dl_info dli;
    memset(&dli, 0, sizeof(dli));
    dladdr((void*)pc, &dli);
    Dl_info dli_lr;
    memset(&dli_lr, 0, sizeof(dli_lr));
    dladdr((void*)lr, &dli_lr);
    char msg[1536];
    int n = snprintf(
        msg, sizeof(msg),
        "\n[linx-crash] sig=%d code=%d addr=%p pc=0x%lx (%s:%s+0x%lx) lr=0x%lx (%s:%s+0x%lx) x0=0x%lx x1=0x%lx x2=0x%lx sp=0x%lx\n",
        sig, info ? info->si_code : 0, info ? info->si_addr : NULL,
        pc, dli.dli_fname ? dli.dli_fname : "?", dli.dli_sname ? dli.dli_sname : "?",
        dli.dli_fbase ? (pc - (unsigned long)dli.dli_fbase) : 0UL,
        lr, dli_lr.dli_fname ? dli_lr.dli_fname : "?", dli_lr.dli_sname ? dli_lr.dli_sname : "?",
        dli_lr.dli_fbase ? (lr - (unsigned long)dli_lr.dli_fbase) : 0UL,
        x0, x1, x2, sp);
    if (n > 0) {
        ssize_t ignored = write(2, msg, (size_t)n);
        (void)ignored;
    }
    // Walk up to 6 AArch64 frame-pointer frames for quick callstack
    unsigned long cur_fp = fp;
    for (int depth = 0; depth < 6 && cur_fp > sp && cur_fp < sp + 0x200000 && (cur_fp & 7UL) == 0; ++depth) {
        unsigned long* frame = (unsigned long*)cur_fp;
        unsigned long next_fp = frame[0];
        unsigned long ret_pc = frame[1];
        if (!ret_pc) break;
        Dl_info fdli;
        memset(&fdli, 0, sizeof(fdli));
        dladdr((void*)ret_pc, &fdli);
        int fn = snprintf(msg, sizeof(msg), "  #%d 0x%lx (%s:%s+0x%lx)\n",
                          depth, ret_pc,
                          fdli.dli_fname ? fdli.dli_fname : "?",
                          fdli.dli_sname ? fdli.dli_sname : "?",
                          fdli.dli_fbase ? (ret_pc - (unsigned long)fdli.dli_fbase) : 0UL);
        if (fn > 0) {
            ssize_t ignored = write(2, msg, (size_t)fn);
            (void)ignored;
        }
        if (next_fp <= cur_fp) break;
        cur_fp = next_fp;
    }
    signal(sig, SIG_DFL);
    raise(sig);
}

__attribute__((constructor))
static void linx_vfs_init_debug(void) {
    const char* dbg = getenv("LINX_DEBUG_CRASH");
    if (dbg && dbg[0] == '1') {
        struct sigaction sa;
        memset(&sa, 0, sizeof(sa));
        sa.sa_sigaction = linx_crash_handler;
        sa.sa_flags = SA_SIGINFO | SA_RESETHAND;
        sigaction(SIGSEGV, &sa, NULL);
        sigaction(SIGBUS, &sa, NULL);
        sigaction(SIGILL, &sa, NULL);
        sigaction(SIGABRT, &sa, NULL);
        sigaction(SIGSYS, &sa, NULL);
    }
}

#define RESOLVE_NEXT(ret_type, name, args)               \
    static ret_type (*real_##name) args = NULL;          \
    if (!real_##name) {                                  \
        real_##name = dlsym(RTLD_NEXT, #name);           \
    }

// Resolve any absolute Linux FHS symlink components (e.g. usr/share/X11/xkb -> /usr/share/xkeyboard-config-2)
// inside $LINX_ROOTFS. Only called on ENOENT fallback so normal paths have zero overhead.
static int linx_resolve_abs_symlinks(const char* path, char* out, size_t out_sz, int follow_final) {
    int saved_errno = errno;
    const char* rootfs = linx_get_rootfs();
    if (!rootfs || !path) return 0;
    size_t rlen = strlen(rootfs);
    if (strncmp(path, rootfs, rlen) != 0 || path[rlen] != '/') return 0;

    RESOLVE_NEXT(ssize_t, readlink, (const char*, char*, size_t));
    if (!real_readlink) {
        errno = saved_errno;
        return 0;
    }

    char cur[PATH_MAX];
    if (strlen(path) >= sizeof(cur)) {
        errno = saved_errno;
        return 0;
    }
    strcpy(cur, path);

    int changed = 0;
    for (int depth = 0; depth < 8; ++depth) {
        if (strncmp(cur, rootfs, rlen) != 0 || cur[rlen] != '/') break;
        int replaced = 0;
        const char* p = cur + rlen + 1;
        while (*p) {
            while (*p == '/') p++;
            if (!*p) break;
            const char* seg_end = strchr(p, '/');
            int is_final = (seg_end == NULL);
            if (is_final && !follow_final) break;

            size_t prefix_len = is_final ? strlen(cur) : (size_t)(seg_end - cur);
            if (prefix_len >= PATH_MAX) break;

            char prefix[PATH_MAX];
            memcpy(prefix, cur, prefix_len);
            prefix[prefix_len] = '\0';

            char target[PATH_MAX];
            ssize_t n = real_readlink(prefix, target, sizeof(target) - 1);
            if (n > 0 && target[0] == '/') {
                target[n] = '\0';
                char tbuf[PATH_MAX];
                const char* translated = linx_translate_path(target, tbuf, sizeof(tbuf));
                if (translated != target) {
                    const char* tail = is_final ? "" : seg_end;
                    char next[PATH_MAX];
                    int w = snprintf(next, sizeof(next), "%s%s", translated, tail);
                    if (w > 0 && (size_t)w < sizeof(next)) {
                        strcpy(cur, next);
                        changed = 1;
                        replaced = 1;
                        break;
                    }
                }
            }
            if (is_final) break;
            p = seg_end + 1;
        }
        if (!replaced) break;
    }

    errno = saved_errno;
    if (changed && strlen(cur) < out_sz) {
        strcpy(out, cur);
        return 1;
    }
    return 0;
}

// Convert absolute FHS symlink targets (e.g. /usr/lib/firefox/firefox) to relative paths
// when creating symlinks inside $LINX_ROOTFS so host/Java & kernel lookups work seamlessly.
static const char* linx_relativize_symlink_target(const char* target, const char* linkpath_translated,
                                                  char* out, size_t out_sz) {
    if (!target || target[0] != '/' || !linkpath_translated) return target;
    const char* rootfs = linx_get_rootfs();
    if (!rootfs) return target;

    // Only relativize virtualized FHS targets (never /dev/null, /proc/self/fd, etc.)
    char tcheck[PATH_MAX];
    if (linx_translate_path(target, tcheck, sizeof(tcheck)) == target) {
        return target;
    }

    size_t rlen = strlen(rootfs);
    if (strncmp(linkpath_translated, rootfs, rlen) != 0 || linkpath_translated[rlen] != '/') {
        return target;
    }

    // Extract virtual link directory components & target components
    char lcopy[PATH_MAX], tcopy[PATH_MAX];
    snprintf(lcopy, sizeof(lcopy), "%s", linkpath_translated + rlen + 1);
    snprintf(tcopy, sizeof(tcopy), "%s", target + 1);

    const char* lparts[128];
    const char* tparts[128];
    int lcount = 0, tcount = 0;

    char* save1 = NULL;
    for (char* tok = strtok_r(lcopy, "/", &save1); tok && lcount < 128; tok = strtok_r(NULL, "/", &save1)) {
        lparts[lcount++] = tok;
    }
    if (lcount > 0) lcount--;  // drop symlink's own filename -> parent directory

    char* save2 = NULL;
    for (char* tok = strtok_r(tcopy, "/", &save2); tok && tcount < 128; tok = strtok_r(NULL, "/", &save2)) {
        tparts[tcount++] = tok;
    }

    int common = 0;
    while (common < lcount && common < tcount && strcmp(lparts[common], tparts[common]) == 0) {
        common++;
    }

    size_t pos = 0;
    out[0] = '\0';
    for (int i = common; i < lcount; ++i) {
        int w = snprintf(out + pos, out_sz - pos, "%s..", pos ? "/" : "");
        if (w < 0 || pos + (size_t)w >= out_sz) return target;
        pos += (size_t)w;
    }
    for (int i = common; i < tcount; ++i) {
        int w = snprintf(out + pos, out_sz - pos, "%s%s", pos ? "/" : "", tparts[i]);
        if (w < 0 || pos + (size_t)w >= out_sz) return target;
        pos += (size_t)w;
    }
    return pos > 0 ? out : ".";
}

// Fallback for Android SELinux EACCES when reopening a sealed memfd via /proc/self/fd/<N>
// (used by Firefox SharedMap / SharedMemoryPlatform_posix::Freeze() to obtain an O_RDONLY fd).
static int linx_proc_fd_open_fallback(const char* pathname, int flags) {
    if (!pathname) return -1;
    const char* num_str = NULL;
    if (strncmp(pathname, "/proc/self/fd/", 14) == 0) {
        num_str = pathname + 14;
    } else if (strncmp(pathname, "/proc/", 6) == 0) {
        char prefix[48];
        int plen = snprintf(prefix, sizeof(prefix), "/proc/%d/fd/", (int)getpid());
        if (plen > 0 && strncmp(pathname, prefix, (size_t)plen) == 0) {
            num_str = pathname + plen;
        }
    }
    if (!num_str || !*num_str) return -1;

    char* endp = NULL;
    long fd_val = strtol(num_str, &endp, 10);
    if (!endp || *endp != '\0' || fd_val < 0 || fd_val > 1048576) return -1;
    int orig_fd = (int)fd_val;

    struct stat st;
    if (fstat(orig_fd, &st) != 0) return -1;

    // For read-only reopen of a regular/memfd file, materialize to an unlinked O_RDONLY fd in $LINX_ROOTFS/tmp
    // because Android Linux refuses mmap(MAP_SHARED, PROT_READ) on an O_RDWR dup of an F_SEAL_WRITE memfd.
    if ((flags & O_ACCMODE) == O_RDONLY && S_ISREG(st.st_mode)) {
        const char* rootfs = linx_get_rootfs();
        if (rootfs) {
            RESOLVE_NEXT(int, open, (const char*, int, ...));
            RESOLVE_NEXT(int, unlink, (const char*));
            static unsigned int seq = 0;
            unsigned int id = __sync_add_and_fetch(&seq, 1);
            char tmp_path[PATH_MAX];
            int w = snprintf(tmp_path, sizeof(tmp_path), "%s/tmp/.linx_ro_%d_%u",
                             rootfs, (int)getpid(), id);
            if (w > 0 && (size_t)w < sizeof(tmp_path)) {
                int wfd = real_open(tmp_path, O_RDWR | O_CREAT | O_EXCL | O_CLOEXEC, 0600);
                if (wfd >= 0) {
                    char copy_buf[16384];
                    off_t off = 0;
                    int ok = 1;
                    while (off < st.st_size) {
                        size_t want = sizeof(copy_buf);
                        if ((off_t)want > st.st_size - off) want = (size_t)(st.st_size - off);
                        ssize_t nr = pread(orig_fd, copy_buf, want, off);
                        if (nr <= 0) {
                            if (nr < 0 && errno == EINTR) continue;
                            ok = 0;
                            break;
                        }
                        ssize_t written = 0;
                        while (written < nr) {
                            ssize_t nw = write(wfd, copy_buf + written, (size_t)(nr - written));
                            if (nw < 0) {
                                if (errno == EINTR) continue;
                                ok = 0;
                                break;
                            }
                            written += nw;
                        }
                        if (!ok) break;
                        off += nr;
                    }
                    int ro_flags = O_RDONLY | (flags & O_CLOEXEC);
                    int ro_fd = ok ? real_open(tmp_path, ro_flags, 0) : -1;
                    real_unlink(tmp_path);
                    close(wfd);
                    if (ro_fd >= 0) {
                        return ro_fd;
                    }
                }
            }
        }
    }

    int dup_cmd = (flags & O_CLOEXEC) ? F_DUPFD_CLOEXEC : F_DUPFD;
    return fcntl(orig_fd, dup_cmd, 0);
}

// --- In-VFS fakeroot (LINX_FAKEROOT=1) for apt/dpkg/pacman on non-root Android ---

static int linx_fakeroot_enabled(void) {
    const char* v = getenv("LINX_FAKEROOT");
    return v && (v[0] == '1' || v[0] == 't' || v[0] == 'T' || v[0] == 'y' || v[0] == 'Y');
}

static uid_t linx_real_uid(void) {
    static uid_t cached = (uid_t)-1;
    if (cached == (uid_t)-1) {
        RESOLVE_NEXT(uid_t, getuid, (void));
        cached = real_getuid ? real_getuid() : 0;
    }
    return cached;
}

static gid_t linx_real_gid(void) {
    static gid_t cached = (gid_t)-1;
    if (cached == (gid_t)-1) {
        RESOLVE_NEXT(gid_t, getgid, (void));
        cached = real_getgid ? real_getgid() : 0;
    }
    return cached;
}

static void linx_fakeroot_fix_stat(struct stat* st) {
    if (!st || !linx_fakeroot_enabled()) return;
    if (st->st_uid == linx_real_uid()) st->st_uid = 0;
    if (st->st_gid == linx_real_gid()) st->st_gid = 0;
}

static void linx_fakeroot_fix_stat64(struct stat64* st) {
    if (!st || !linx_fakeroot_enabled()) return;
    if (st->st_uid == linx_real_uid()) st->st_uid = 0;
    if (st->st_gid == linx_real_gid()) st->st_gid = 0;
}

static void linx_fakeroot_fix_statx(struct statx* stx) {
    if (!stx || !linx_fakeroot_enabled()) return;
    if (stx->stx_uid == linx_real_uid()) stx->stx_uid = 0;
    if (stx->stx_gid == linx_real_gid()) stx->stx_gid = 0;
}

static const char* linx_resolve_self_exe(const char* pathname);

// --- open / open64 / openat / openat64 ---

int open(const char* pathname, int flags, ...) {
    RESOLVE_NEXT(int, open, (const char*, int, ...));
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int fd = real_open(p, flags, mode);
    if (fd < 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            fd = real_open(rbuf, flags, mode);
        }
    } else if (fd < 0 && (errno == EACCES || errno == EPERM)) {
        int saved = errno;
        int fb = linx_proc_fd_open_fallback(pathname, flags);
        if (fb >= 0) return fb;
        errno = saved;
    }
    return fd;
}

int open64(const char* pathname, int flags, ...) {
    RESOLVE_NEXT(int, open64, (const char*, int, ...));
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int fd = real_open64(p, flags, mode);
    if (fd < 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            fd = real_open64(rbuf, flags, mode);
        }
    } else if (fd < 0 && (errno == EACCES || errno == EPERM)) {
        int saved = errno;
        int fb = linx_proc_fd_open_fallback(pathname, flags);
        if (fb >= 0) return fb;
        errno = saved;
    }
    return fd;
}

int openat(int dirfd, const char* pathname, int flags, ...) {
    RESOLVE_NEXT(int, openat, (int, const char*, int, ...));
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int fd = real_openat(dirfd, p, flags, mode);
    if (fd < 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            fd = real_openat(dirfd, rbuf, flags, mode);
        }
    } else if (fd < 0 && (errno == EACCES || errno == EPERM)) {
        int saved = errno;
        int fb = linx_proc_fd_open_fallback(pathname, flags);
        if (fb >= 0) return fb;
        errno = saved;
    }
    return fd;
}

int openat64(int dirfd, const char* pathname, int flags, ...) {
    RESOLVE_NEXT(int, openat64, (int, const char*, int, ...));
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int fd = real_openat64(dirfd, p, flags, mode);
    if (fd < 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            fd = real_openat64(dirfd, rbuf, flags, mode);
        }
    } else if (fd < 0 && (errno == EACCES || errno == EPERM)) {
        int saved = errno;
        int fb = linx_proc_fd_open_fallback(pathname, flags);
        if (fb >= 0) return fb;
        errno = saved;
    }
    return fd;
}

int creat(const char* pathname, mode_t mode) {
    return open(pathname, O_CREAT | O_WRONLY | O_TRUNC, mode);
}

int creat64(const char* pathname, mode_t mode) {
    return open64(pathname, O_CREAT | O_WRONLY | O_TRUNC, mode);
}

int __open_2(const char* pathname, int flags) {
    return open(pathname, flags);
}

int __open64_2(const char* pathname, int flags) {
    return open64(pathname, flags);
}

int __openat_2(int dirfd, const char* pathname, int flags) {
    return openat(dirfd, pathname, flags);
}

int __openat64_2(int dirfd, const char* pathname, int flags) {
    return openat64(dirfd, pathname, flags);
}

FILE* fopen(const char* pathname, const char* mode) {
    RESOLVE_NEXT(FILE*, fopen, (const char*, const char*));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    FILE* f = real_fopen(p, mode);
    if (!f && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            f = real_fopen(rbuf, mode);
        }
    }
    return f;
}

FILE* fopen64(const char* pathname, const char* mode) {
    RESOLVE_NEXT(FILE*, fopen64, (const char*, const char*));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    FILE* f = real_fopen64(p, mode);
    if (!f && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            f = real_fopen64(rbuf, mode);
        }
    }
    return f;
}

FILE* freopen(const char* pathname, const char* mode, FILE* stream) {
    RESOLVE_NEXT(FILE*, freopen, (const char*, const char*, FILE*));
    char buf[PATH_MAX];
    const char* p = pathname ? linx_translate_path(pathname, buf, sizeof(buf)) : NULL;
    return real_freopen(p, mode, stream);
}

FILE* freopen64(const char* pathname, const char* mode, FILE* stream) {
    RESOLVE_NEXT(FILE*, freopen64, (const char*, const char*, FILE*));
    char buf[PATH_MAX];
    const char* p = pathname ? linx_translate_path(pathname, buf, sizeof(buf)) : NULL;
    return real_freopen64(p, mode, stream);
}

// --- stat / stat64 / lstat / lstat64 / fstat / fstat64 / fstatat / fstatat64 / statx / access ---

int stat(const char* pathname, struct stat* statbuf) {
    RESOLVE_NEXT(int, stat, (const char*, struct stat*));
    pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_stat(p, statbuf);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            rc = real_stat(rbuf, statbuf);
        }
    }
    if (rc == 0) linx_fakeroot_fix_stat(statbuf);
    return rc;
}

int stat64(const char* pathname, struct stat64* statbuf) {
    RESOLVE_NEXT(int, stat64, (const char*, struct stat64*));
    pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_stat64(p, statbuf);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            rc = real_stat64(rbuf, statbuf);
        }
    }
    if (rc == 0) linx_fakeroot_fix_stat64(statbuf);
    return rc;
}

int lstat(const char* pathname, struct stat* statbuf) {
    RESOLVE_NEXT(int, lstat, (const char*, struct stat*));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_lstat(p, statbuf);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 0)) {
            rc = real_lstat(rbuf, statbuf);
        }
    }
    if (rc == 0) linx_fakeroot_fix_stat(statbuf);
    return rc;
}

int lstat64(const char* pathname, struct stat64* statbuf) {
    RESOLVE_NEXT(int, lstat64, (const char*, struct stat64*));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_lstat64(p, statbuf);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 0)) {
            rc = real_lstat64(rbuf, statbuf);
        }
    }
    if (rc == 0) linx_fakeroot_fix_stat64(statbuf);
    return rc;
}

int fstat(int fd, struct stat* statbuf) {
    RESOLVE_NEXT(int, fstat, (int, struct stat*));
    int rc = real_fstat(fd, statbuf);
    if (rc == 0) linx_fakeroot_fix_stat(statbuf);
    return rc;
}

int fstat64(int fd, struct stat64* statbuf) {
    RESOLVE_NEXT(int, fstat64, (int, struct stat64*));
    int rc = real_fstat64(fd, statbuf);
    if (rc == 0) linx_fakeroot_fix_stat64(statbuf);
    return rc;
}

int fstatat(int dirfd, const char* pathname, struct stat* statbuf, int flags) {
    RESOLVE_NEXT(int, fstatat, (int, const char*, struct stat*, int));
    if (!(flags & AT_SYMLINK_NOFOLLOW)) pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_fstatat(dirfd, p, statbuf, flags);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        int follow = (flags & AT_SYMLINK_NOFOLLOW) ? 0 : 1;
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), follow)) {
            rc = real_fstatat(dirfd, rbuf, statbuf, flags);
        }
    }
    if (rc == 0) linx_fakeroot_fix_stat(statbuf);
    return rc;
}

int fstatat64(int dirfd, const char* pathname, struct stat64* statbuf, int flags) {
    RESOLVE_NEXT(int, fstatat64, (int, const char*, struct stat64*, int));
    if (!(flags & AT_SYMLINK_NOFOLLOW)) pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_fstatat64(dirfd, p, statbuf, flags);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        int follow = (flags & AT_SYMLINK_NOFOLLOW) ? 0 : 1;
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), follow)) {
            rc = real_fstatat64(dirfd, rbuf, statbuf, flags);
        }
    }
    if (rc == 0) linx_fakeroot_fix_stat64(statbuf);
    return rc;
}

int statx(int dirfd, const char* pathname, int flags, unsigned int mask, struct statx* statxbuf) {
    RESOLVE_NEXT(int, statx, (int, const char*, int, unsigned int, struct statx*));
    if (!(flags & AT_SYMLINK_NOFOLLOW)) pathname = linx_resolve_self_exe(pathname);
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_statx(dirfd, p, flags, mask, statxbuf);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        int follow = (flags & AT_SYMLINK_NOFOLLOW) ? 0 : 1;
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), follow)) {
            rc = real_statx(dirfd, rbuf, flags, mask, statxbuf);
        }
    }
    if (rc == 0) linx_fakeroot_fix_statx(statxbuf);
    return rc;
}

int access(const char* pathname, int mode) {
    RESOLVE_NEXT(int, access, (const char*, int));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_access(p, mode);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            rc = real_access(rbuf, mode);
        }
    }
    return rc;
}

int faccessat(int dirfd, const char* pathname, int mode, int flags) {
    RESOLVE_NEXT(int, faccessat, (int, const char*, int, int));
    char buf[PATH_MAX];
    return real_faccessat(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), mode, flags);
}

int eaccess(const char* pathname, int mode) {
    RESOLVE_NEXT(int, eaccess, (const char*, int));
    char buf[PATH_MAX];
    return real_eaccess(linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

int euidaccess(const char* pathname, int mode) {
    RESOLVE_NEXT(int, euidaccess, (const char*, int));
    char buf[PATH_MAX];
    return real_euidaccess(linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

int statfs(const char* path, struct statfs* buf_out) {
    RESOLVE_NEXT(int, statfs, (const char*, struct statfs*));
    char buf[PATH_MAX];
    int rc = real_statfs(linx_translate_path(path, buf, sizeof(buf)), buf_out);
    if (rc == 0 && path && strncmp(path, "/dev/shm", 8) == 0 && (path[8] == '\0' || path[8] == '/')) {
        buf_out->f_type = 0x01021994;  // TMPFS_MAGIC
    }
    return rc;
}

int statfs64(const char* path, struct statfs64* buf_out) {
    RESOLVE_NEXT(int, statfs64, (const char*, struct statfs64*));
    char buf[PATH_MAX];
    int rc = real_statfs64(linx_translate_path(path, buf, sizeof(buf)), buf_out);
    if (rc == 0 && path && strncmp(path, "/dev/shm", 8) == 0 && (path[8] == '\0' || path[8] == '/')) {
        buf_out->f_type = 0x01021994;  // TMPFS_MAGIC
    }
    return rc;
}

int fstatfs(int fd, struct statfs* buf_out) {
    RESOLVE_NEXT(int, fstatfs, (int, struct statfs*));
    int rc = real_fstatfs(fd, buf_out);
    if (rc == 0 && buf_out) {
        struct stat st;
        if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 0) {
            buf_out->f_type = 0x01021994;  // TMPFS_MAGIC for unlinked emulated memfds
        }
    }
    return rc;
}

int fstatfs64(int fd, struct statfs64* buf_out) {
    RESOLVE_NEXT(int, fstatfs64, (int, struct statfs64*));
    int rc = real_fstatfs64(fd, buf_out);
    if (rc == 0 && buf_out) {
        struct stat st;
        if (fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 0) {
            buf_out->f_type = 0x01021994;  // TMPFS_MAGIC for unlinked emulated memfds
        }
    }
    return rc;
}

int statvfs(const char* path, struct statvfs* buf_out) {
    RESOLVE_NEXT(int, statvfs, (const char*, struct statvfs*));
    char buf[PATH_MAX];
    return real_statvfs(linx_translate_path(path, buf, sizeof(buf)), buf_out);
}

int statvfs64(const char* path, struct statvfs64* buf_out) {
    RESOLVE_NEXT(int, statvfs64, (const char*, struct statvfs64*));
    char buf[PATH_MAX];
    return real_statvfs64(linx_translate_path(path, buf, sizeof(buf)), buf_out);
}

// --- dlopen() redirection (Vulkan ICDs, Mesa DRI/Zink, GTK3 modules, Firefox libxul) ---

void* dlopen(const char* filename, int flags) {
    RESOLVE_NEXT(void*, dlopen, (const char*, int));
    if (!filename || filename[0] != '/') {
        return real_dlopen(filename, flags);
    }
    char buf[PATH_MAX];
    const char* translated = linx_translate_path(filename, buf, sizeof(buf));
    void* handle = real_dlopen(translated, flags);
    if (!handle) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(translated, rbuf, sizeof(rbuf), 1)) {
            handle = real_dlopen(rbuf, flags);
        }
    }
    if (!handle && translated != filename) {
        return real_dlopen(filename, flags);
    }
    return handle;
}

// --- Directory & filesystem mutations ---

DIR* opendir(const char* name) {
    RESOLVE_NEXT(DIR*, opendir, (const char*));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(name, buf, sizeof(buf));
    DIR* d = real_opendir(p);
    if (!d && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            d = real_opendir(rbuf);
        }
    }
    return d;
}

int scandir(const char* dirp, struct dirent*** namelist,
            int (*filter)(const struct dirent*),
            int (*compar)(const struct dirent**, const struct dirent**)) {
    RESOLVE_NEXT(int, scandir,
                 (const char*, struct dirent***, int (*)(const struct dirent*),
                  int (*)(const struct dirent**, const struct dirent**)));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(dirp, buf, sizeof(buf));
    int rc = real_scandir(p, namelist, filter, compar);
    if (rc < 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            rc = real_scandir(rbuf, namelist, filter, compar);
        }
    }
    return rc;
}

int scandir64(const char* dirp, struct dirent64*** namelist,
              int (*filter)(const struct dirent64*),
              int (*compar)(const struct dirent64**, const struct dirent64**)) {
    RESOLVE_NEXT(int, scandir64,
                 (const char*, struct dirent64***, int (*)(const struct dirent64*),
                  int (*)(const struct dirent64**, const struct dirent64**)));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(dirp, buf, sizeof(buf));
    int rc = real_scandir64(p, namelist, filter, compar);
    if (rc < 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            rc = real_scandir64(rbuf, namelist, filter, compar);
        }
    }
    return rc;
}

static int is_proc_self_exe(const char* pathname);

char* realpath(const char* path, char* resolved_path) {
    RESOLVE_NEXT(char*, realpath, (const char*, char*));
    if (is_proc_self_exe(path)) {
        const char* self_exe = getenv("LINX_SELF_EXE");
        if (self_exe && self_exe[0] == '/') {
            path = self_exe;
        }
    }
    char buf[PATH_MAX];
    const char* p = linx_translate_path(path, buf, sizeof(buf));
    char* res = real_realpath(p, resolved_path);
    if (!res && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            res = real_realpath(rbuf, resolved_path);
        }
    }
    if (res) {
        linx_untranslate_path(res, PATH_MAX);
    }
    return res;
}

char* __realpath_chk(const char* path, char* resolved_path, size_t resolved_len) {
    (void)resolved_len;
    return realpath(path, resolved_path);
}

int chdir(const char* path) {
    RESOLVE_NEXT(int, chdir, (const char*));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(path, buf, sizeof(buf));
    int rc = real_chdir(p);
    if (rc != 0 && errno == ENOENT) {
        char rbuf[PATH_MAX];
        if (linx_resolve_abs_symlinks(p, rbuf, sizeof(rbuf), 1)) {
            rc = real_chdir(rbuf);
        }
    }
    return rc;
}

char* getcwd(char* buf, size_t size) {
    RESOLVE_NEXT(char*, getcwd, (char*, size_t));
    char* res = real_getcwd(buf, size);
    if (res) {
        const char* home = getenv("HOME");
        const char* rootfs = linx_get_rootfs();
        // When HOME already uses real host rootfs path (for unified Go/agy + glibc compatibility),
        // keep getcwd() in real path too so bash \w prompt still displays "~" cleanly!
        if (!(home && rootfs && strncmp(home, rootfs, strlen(rootfs)) == 0)) {
            linx_untranslate_path(res, size ? size : strlen(res) + 1);
        }
    }
    return res;
}

char* __getcwd_chk(char* buf, size_t len, size_t buflen) {
    (void)buflen;
    return getcwd(buf, len);
}

static int is_proc_self_exe(const char* pathname) {
    if (!pathname) return 0;
    if (strcmp(pathname, "/proc/self/exe") == 0 ||
        strcmp(pathname, "/proc/thread-self/exe") == 0) return 1;
    if (strncmp(pathname, "/proc/", 6) == 0) {
        char expected[64];
        snprintf(expected, sizeof(expected), "/proc/%d/exe", (int)getpid());
        if (strcmp(pathname, expected) == 0) return 1;
    }
    return 0;
}

ssize_t readlink(const char* pathname, char* out, size_t bufsiz) {
    if (is_proc_self_exe(pathname)) {
        const char* self_exe = getenv("LINX_SELF_EXE");
        if (self_exe && self_exe[0] == '/') {
            size_t len = strlen(self_exe);
            if (len > bufsiz) len = bufsiz;
            memcpy(out, self_exe, len);
            return (ssize_t)len;
        }
    }
    RESOLVE_NEXT(ssize_t, readlink, (const char*, char*, size_t));
    char buf[PATH_MAX];
    return real_readlink(linx_translate_path(pathname, buf, sizeof(buf)), out, bufsiz);
}

ssize_t readlinkat(int dirfd, const char* pathname, char* out, size_t bufsiz) {
    if (is_proc_self_exe(pathname)) {
        const char* self_exe = getenv("LINX_SELF_EXE");
        if (self_exe && self_exe[0] == '/') {
            size_t len = strlen(self_exe);
            if (len > bufsiz) len = bufsiz;
            memcpy(out, self_exe, len);
            return (ssize_t)len;
        }
    }
    RESOLVE_NEXT(ssize_t, readlinkat, (int, const char*, char*, size_t));
    char buf[PATH_MAX];
    return real_readlinkat(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), out, bufsiz);
}

ssize_t __readlink_chk(const char* pathname, char* out, size_t len, size_t buflen) {
    (void)buflen;
    return readlink(pathname, out, len);
}

ssize_t __readlinkat_chk(int dirfd, const char* pathname, char* out, size_t len, size_t buflen) {
    (void)buflen;
    return readlinkat(dirfd, pathname, out, len);
}

int mkdir(const char* pathname, mode_t mode) {
    RESOLVE_NEXT(int, mkdir, (const char*, mode_t));
    char buf[PATH_MAX];
    return real_mkdir(linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

int mkdirat(int dirfd, const char* pathname, mode_t mode) {
    RESOLVE_NEXT(int, mkdirat, (int, const char*, mode_t));
    char buf[PATH_MAX];
    return real_mkdirat(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

int unlink(const char* pathname) {
    RESOLVE_NEXT(int, unlink, (const char*));
    char buf[PATH_MAX];
    return real_unlink(linx_translate_path(pathname, buf, sizeof(buf)));
}

int unlinkat(int dirfd, const char* pathname, int flags) {
    RESOLVE_NEXT(int, unlinkat, (int, const char*, int));
    char buf[PATH_MAX];
    return real_unlinkat(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), flags);
}

int rmdir(const char* pathname) {
    RESOLVE_NEXT(int, rmdir, (const char*));
    char buf[PATH_MAX];
    return real_rmdir(linx_translate_path(pathname, buf, sizeof(buf)));
}

int rename(const char* oldpath, const char* newpath) {
    RESOLVE_NEXT(int, rename, (const char*, const char*));
    char obuf[PATH_MAX], nbuf[PATH_MAX];
    return real_rename(
        linx_translate_path(oldpath, obuf, sizeof(obuf)),
        linx_translate_path(newpath, nbuf, sizeof(nbuf)));
}

int renameat(int olddirfd, const char* oldpath, int newdirfd, const char* newpath) {
    RESOLVE_NEXT(int, renameat, (int, const char*, int, const char*));
    char obuf[PATH_MAX], nbuf[PATH_MAX];
    return real_renameat(
        olddirfd, linx_translate_path(oldpath, obuf, sizeof(obuf)),
        newdirfd, linx_translate_path(newpath, nbuf, sizeof(nbuf)));
}

int renameat2(int olddirfd, const char* oldpath, int newdirfd, const char* newpath, unsigned int flags) {
    RESOLVE_NEXT(int, renameat2, (int, const char*, int, const char*, unsigned int));
    char obuf[PATH_MAX], nbuf[PATH_MAX];
    return real_renameat2(
        olddirfd, linx_translate_path(oldpath, obuf, sizeof(obuf)),
        newdirfd, linx_translate_path(newpath, nbuf, sizeof(nbuf)),
        flags);
}

int remove(const char* pathname) {
    RESOLVE_NEXT(int, remove, (const char*));
    char buf[PATH_MAX];
    return real_remove(linx_translate_path(pathname, buf, sizeof(buf)));
}

int mkfifo(const char* pathname, mode_t mode) {
    RESOLVE_NEXT(int, mkfifo, (const char*, mode_t));
    char buf[PATH_MAX];
    return real_mkfifo(linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

int mkfifoat(int dirfd, const char* pathname, mode_t mode) {
    RESOLVE_NEXT(int, mkfifoat, (int, const char*, mode_t));
    char buf[PATH_MAX];
    return real_mkfifoat(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

int utimes(const char* filename, const struct timeval times[2]) {
    RESOLVE_NEXT(int, utimes, (const char*, const struct timeval[2]));
    char buf[PATH_MAX];
    return real_utimes(linx_translate_path(filename, buf, sizeof(buf)), times);
}

int lutimes(const char* filename, const struct timeval times[2]) {
    RESOLVE_NEXT(int, lutimes, (const char*, const struct timeval[2]));
    char buf[PATH_MAX];
    return real_lutimes(linx_translate_path(filename, buf, sizeof(buf)), times);
}

static int linx_mkostemps_common(char* tmpl, int suffixlen, int flags, int is64) {
    RESOLVE_NEXT(int, mkostemps, (char*, int, int));
    RESOLVE_NEXT(int, mkostemps64, (char*, int, int));
    int (*fn)(char*, int, int) = (is64 && real_mkostemps64) ? real_mkostemps64 : real_mkostemps;
    if (!tmpl || !fn) {
        errno = EINVAL;
        return -1;
    }
    char buf[PATH_MAX];
    const char* p = linx_translate_path(tmpl, buf, sizeof(buf));
    if (p == tmpl) {
        return fn(tmpl, suffixlen, flags);
    }
    char tbuf[PATH_MAX];
    snprintf(tbuf, sizeof(tbuf), "%s", p);
    int fd = fn(tbuf, suffixlen, flags);
    if (fd >= 0) {
        size_t olen = strlen(tmpl);
        size_t tlen = strlen(tbuf);
        size_t tail = (size_t)(suffixlen > 0 ? suffixlen : 0) + 6;
        if (olen >= tail && tlen >= tail) {
            memcpy(tmpl + olen - tail, tbuf + tlen - tail, 6);
        }
    }
    return fd;
}

int mkstemp(char* tmpl) { return linx_mkostemps_common(tmpl, 0, 0, 0); }
int mkstemp64(char* tmpl) { return linx_mkostemps_common(tmpl, 0, 0, 1); }
int mkostemp(char* tmpl, int flags) { return linx_mkostemps_common(tmpl, 0, flags, 0); }
int mkostemp64(char* tmpl, int flags) { return linx_mkostemps_common(tmpl, 0, flags, 1); }
int mkstemps(char* tmpl, int suffixlen) { return linx_mkostemps_common(tmpl, suffixlen, 0, 0); }
int mkstemps64(char* tmpl, int suffixlen) { return linx_mkostemps_common(tmpl, suffixlen, 0, 1); }
int mkostemps(char* tmpl, int suffixlen, int flags) { return linx_mkostemps_common(tmpl, suffixlen, flags, 0); }
int mkostemps64(char* tmpl, int suffixlen, int flags) { return linx_mkostemps_common(tmpl, suffixlen, flags, 1); }

char* mkdtemp(char* tmpl) {
    RESOLVE_NEXT(char*, mkdtemp, (char*));
    if (!tmpl || !real_mkdtemp) {
        errno = EINVAL;
        return NULL;
    }
    char buf[PATH_MAX];
    const char* p = linx_translate_path(tmpl, buf, sizeof(buf));
    if (p == tmpl) {
        return real_mkdtemp(tmpl);
    }
    char tbuf[PATH_MAX];
    snprintf(tbuf, sizeof(tbuf), "%s", p);
    char* res = real_mkdtemp(tbuf);
    if (!res) return NULL;
    size_t olen = strlen(tmpl);
    size_t tlen = strlen(tbuf);
    if (olen >= 6 && tlen >= 6) {
        memcpy(tmpl + olen - 6, tbuf + tlen - 6, 6);
    }
    return tmpl;
}

int chmod(const char* pathname, mode_t mode) {
    RESOLVE_NEXT(int, chmod, (const char*, mode_t));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_chmod(p, mode);
    if (rc != 0 && (errno == EPERM || errno == EINVAL) && (mode & ~0777U)) {
        rc = real_chmod(p, mode & 0777U);
    }
    if (rc != 0 && errno == EPERM && linx_fakeroot_enabled()) return 0;
    return rc;
}

int fchmod(int fd, mode_t mode) {
    RESOLVE_NEXT(int, fchmod, (int, mode_t));
    int rc = real_fchmod(fd, mode);
    if (rc != 0 && (errno == EPERM || errno == EINVAL) && (mode & ~0777U)) {
        rc = real_fchmod(fd, mode & 0777U);
    }
    if (rc != 0 && errno == EPERM && linx_fakeroot_enabled()) return 0;
    return rc;
}

int fchmodat(int dirfd, const char* pathname, mode_t mode, int flags) {
    RESOLVE_NEXT(int, fchmodat, (int, const char*, mode_t, int));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    int rc = real_fchmodat(dirfd, p, mode, flags);
    if (rc != 0 && (errno == EPERM || errno == EINVAL) && (mode & ~0777U)) {
        rc = real_fchmodat(dirfd, p, mode & 0777U, flags);
    }
    if (rc != 0 && errno == EPERM && linx_fakeroot_enabled()) return 0;
    return rc;
}

int chown(const char* pathname, uid_t owner, gid_t group) {
    RESOLVE_NEXT(int, chown, (const char*, uid_t, gid_t));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    if (linx_fakeroot_enabled()) {
        struct stat st;
        if (stat(p, &st) != 0) return -1;
        return 0;
    }
    return real_chown(p, owner, group);
}

int lchown(const char* pathname, uid_t owner, gid_t group) {
    RESOLVE_NEXT(int, lchown, (const char*, uid_t, gid_t));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    if (linx_fakeroot_enabled()) {
        struct stat st;
        if (lstat(p, &st) != 0) return -1;
        return 0;
    }
    return real_lchown(p, owner, group);
}

int fchown(int fd, uid_t owner, gid_t group) {
    RESOLVE_NEXT(int, fchown, (int, uid_t, gid_t));
    if (linx_fakeroot_enabled()) {
        struct stat st;
        if (fstat(fd, &st) != 0) return -1;
        return 0;
    }
    return real_fchown(fd, owner, group);
}

int fchownat(int dirfd, const char* pathname, uid_t owner, gid_t group, int flags) {
    RESOLVE_NEXT(int, fchownat, (int, const char*, uid_t, gid_t, int));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    if (linx_fakeroot_enabled()) {
        struct stat st;
        if (fstatat(dirfd, p, &st, flags) != 0) return -1;
        return 0;
    }
    return real_fchownat(dirfd, p, owner, group, flags);
}

int utimensat(int dirfd, const char* pathname, const struct timespec times[2], int flags) {
    RESOLVE_NEXT(int, utimensat, (int, const char*, const struct timespec[2], int));
    char buf[PATH_MAX];
    const char* p = pathname ? linx_translate_path(pathname, buf, sizeof(buf)) : NULL;
    return real_utimensat(dirfd, p, times, flags);
}

int truncate(const char* path, off_t length) {
    RESOLVE_NEXT(int, truncate, (const char*, off_t));
    char buf[PATH_MAX];
    return real_truncate(linx_translate_path(path, buf, sizeof(buf)), length);
}

int truncate64(const char* path, off64_t length) {
    RESOLVE_NEXT(int, truncate64, (const char*, off64_t));
    char buf[PATH_MAX];
    return real_truncate64(linx_translate_path(path, buf, sizeof(buf)), length);
}

int mknod(const char* pathname, mode_t mode, dev_t dev) {
    RESOLVE_NEXT(int, mknod, (const char*, mode_t, dev_t));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    if (S_ISFIFO(mode)) return mkfifo(p, mode & 0777U);
    int rc = real_mknod(p, mode, dev);
    if (rc != 0 && (errno == EPERM || errno == EACCES) && linx_fakeroot_enabled()) return 0;
    return rc;
}

int mknodat(int dirfd, const char* pathname, mode_t mode, dev_t dev) {
    RESOLVE_NEXT(int, mknodat, (int, const char*, mode_t, dev_t));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    if (S_ISFIFO(mode)) return mkfifoat(dirfd, p, mode & 0777U);
    int rc = real_mknodat(dirfd, p, mode, dev);
    if (rc != 0 && (errno == EPERM || errno == EACCES) && linx_fakeroot_enabled()) return 0;
    return rc;
}

int chroot(const char* path) {
    RESOLVE_NEXT(int, chroot, (const char*));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(path, buf, sizeof(buf));
    if (linx_fakeroot_enabled()) {
        return chdir(p);
    }
    return real_chroot(p);
}

int setxattr(const char* path, const char* name, const void* value, size_t size, int flags) {
    RESOLVE_NEXT(int, setxattr, (const char*, const char*, const void*, size_t, int));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(path, buf, sizeof(buf));
    int rc = real_setxattr(p, name, value, size, flags);
    if (rc != 0 && (errno == EPERM || errno == EOPNOTSUPP || errno == ENOTSUP) && linx_fakeroot_enabled()) {
        return 0;
    }
    return rc;
}

int lsetxattr(const char* path, const char* name, const void* value, size_t size, int flags) {
    RESOLVE_NEXT(int, lsetxattr, (const char*, const char*, const void*, size_t, int));
    char buf[PATH_MAX];
    const char* p = linx_translate_path(path, buf, sizeof(buf));
    int rc = real_lsetxattr(p, name, value, size, flags);
    if (rc != 0 && (errno == EPERM || errno == EOPNOTSUPP || errno == ENOTSUP) && linx_fakeroot_enabled()) {
        return 0;
    }
    return rc;
}

int fsetxattr(int fd, const char* name, const void* value, size_t size, int flags) {
    RESOLVE_NEXT(int, fsetxattr, (int, const char*, const void*, size_t, int));
    int rc = real_fsetxattr(fd, name, value, size, flags);
    if (rc != 0 && (errno == EPERM || errno == EOPNOTSUPP || errno == ENOTSUP) && linx_fakeroot_enabled()) {
        return 0;
    }
    return rc;
}

int symlink(const char* target, const char* linkpath) {
    RESOLVE_NEXT(int, symlink, (const char*, const char*));
    char lbuf[PATH_MAX], tbuf[PATH_MAX];
    const char* lp = linx_translate_path(linkpath, lbuf, sizeof(lbuf));
    const char* tp = linx_relativize_symlink_target(target, lp, tbuf, sizeof(tbuf));
    return real_symlink(tp, lp);
}

int symlinkat(const char* target, int newdirfd, const char* linkpath) {
    RESOLVE_NEXT(int, symlinkat, (const char*, int, const char*));
    char lbuf[PATH_MAX], tbuf[PATH_MAX];
    const char* lp = linx_translate_path(linkpath, lbuf, sizeof(lbuf));
    const char* tp = linx_relativize_symlink_target(target, lp, tbuf, sizeof(tbuf));
    return real_symlinkat(tp, newdirfd, lp);
}

static int fallback_copy_file(const char* src, const char* dst) {
    RESOLVE_NEXT(int, open, (const char*, int, ...));
    int in_fd = real_open(src, O_RDONLY);
    if (in_fd < 0) return -1;
    struct stat st;
    mode_t mode = 0644;
    if (fstat(in_fd, &st) == 0) mode = st.st_mode & 0777;
    int out_fd = real_open(dst, O_WRONLY | O_CREAT | O_EXCL, mode);
    if (out_fd < 0) {
        int saved = errno;
        close(in_fd);
        errno = saved;
        return -1;
    }
    char buf[8192];
    ssize_t n;
    while ((n = read(in_fd, buf, sizeof(buf))) > 0) {
        if (write(out_fd, buf, (size_t)n) != n) {
            close(in_fd);
            close(out_fd);
            unlink(dst);
            errno = EIO;
            return -1;
        }
    }
    close(in_fd);
    close(out_fd);
    return 0;
}

int link(const char* oldpath, const char* newpath) {
    RESOLVE_NEXT(int, link, (const char*, const char*));
    char obuf[PATH_MAX], nbuf[PATH_MAX];
    const char* o = linx_translate_path(oldpath, obuf, sizeof(obuf));
    const char* n = linx_translate_path(newpath, nbuf, sizeof(nbuf));
    int rc = real_link(o, n);
    if (rc != 0 && (errno == EACCES || errno == EPERM)) {
        return fallback_copy_file(o, n);
    }
    return rc;
}

int linkat(int olddirfd, const char* oldpath, int newdirfd, const char* newpath, int flags) {
    RESOLVE_NEXT(int, linkat, (int, const char*, int, const char*, int));
    char obuf[PATH_MAX], nbuf[PATH_MAX];
    const char* o = linx_translate_path(oldpath, obuf, sizeof(obuf));
    const char* n = linx_translate_path(newpath, nbuf, sizeof(nbuf));
    int rc = real_linkat(olddirfd, o, newdirfd, n, flags);
    if (rc != 0 && (errno == EACCES || errno == EPERM) &&
        olddirfd == AT_FDCWD && newdirfd == AT_FDCWD) {
        return fallback_copy_file(o, n);
    }
    return rc;
}

// --- AF_UNIX socket redirection (X11 / D-Bus / PulseAudio sockets in /tmp & /run) ---

static int translate_unix_sockaddr(const struct sockaddr* addr, socklen_t addrlen,
                                   struct sockaddr_un* out_un, socklen_t* out_len) {
    if (!addr || addr->sa_family != AF_UNIX || addrlen <= sizeof(sa_family_t)) return 0;
    const struct sockaddr_un* un = (const struct sockaddr_un*)addr;
    // Skip abstract namespace sockets (sun_path[0] == '\0')
    if (un->sun_path[0] != '/') return 0;

    char buf[PATH_MAX];
    const char* translated = linx_translate_path(un->sun_path, buf, sizeof(buf));
    if (translated == un->sun_path) return 0;

    size_t tlen = strlen(translated);
    if (tlen >= sizeof(out_un->sun_path)) return 0;

    memset(out_un, 0, sizeof(*out_un));
    out_un->sun_family = AF_UNIX;
    memcpy(out_un->sun_path, translated, tlen + 1);
    *out_len = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + tlen + 1);
    return 1;
}

int connect(int sockfd, const struct sockaddr* addr, socklen_t addrlen) {
    RESOLVE_NEXT(int, connect, (int, const struct sockaddr*, socklen_t));
    struct sockaddr_un un_buf;
    socklen_t un_len = 0;
    if (translate_unix_sockaddr(addr, addrlen, &un_buf, &un_len)) {
        return real_connect(sockfd, (const struct sockaddr*)&un_buf, un_len);
    }
    return real_connect(sockfd, addr, addrlen);
}

int bind(int sockfd, const struct sockaddr* addr, socklen_t addrlen) {
    RESOLVE_NEXT(int, bind, (int, const struct sockaddr*, socklen_t));
    struct sockaddr_un un_buf;
    socklen_t un_len = 0;
    if (translate_unix_sockaddr(addr, addrlen, &un_buf, &un_len)) {
        return real_bind(sockfd, (const struct sockaddr*)&un_buf, un_len);
    }
    return real_bind(sockfd, addr, addrlen);
}

// Android AArch64 seccomp blocks legacy accept() (#202) with SIGSYS and allows accept4() (#242)
int accept(int sockfd, struct sockaddr* addr, socklen_t* addrlen) {
    return accept4(sockfd, addr, addrlen, 0);
}

// --- Zero-PRoot ELF & Shebang execve() hook ---

// Returns: 0 = not AArch64 ELF or Bionic ELF, 1 = dynamic glibc ELF, 2 = static AArch64 ELF
static int linx_classify_elf(const char* path) {
    RESOLVE_NEXT(int, open, (const char*, int, ...));
    int fd = real_open(path, O_RDONLY);
    if (fd < 0) return 0;

    Elf64_Ehdr ehdr;
    ssize_t n = read(fd, &ehdr, sizeof(ehdr));
    if (n != (ssize_t)sizeof(ehdr) ||
        memcmp(ehdr.e_ident, ELFMAG, SELFMAG) != 0 ||
        ehdr.e_ident[EI_CLASS] != ELFCLASS64 ||
        ehdr.e_machine != EM_AARCH64) {
        close(fd);
        return 0;
    }

    int has_interp = 0;
    int needs_glibc_loader = 0;
    if (ehdr.e_phnum > 0 && ehdr.e_phnum < 64 && ehdr.e_phentsize == sizeof(Elf64_Phdr)) {
        if (lseek(fd, (off_t)ehdr.e_phoff, SEEK_SET) >= 0) {
            for (uint16_t i = 0; i < ehdr.e_phnum; ++i) {
                Elf64_Phdr phdr;
                if (read(fd, &phdr, sizeof(phdr)) != (ssize_t)sizeof(phdr)) break;
                if (phdr.p_type == PT_INTERP && phdr.p_filesz > 0 && phdr.p_filesz < 256) {
                    has_interp = 1;
                    char interp[256];
                    if (pread(fd, interp, phdr.p_filesz, (off_t)phdr.p_offset) == (ssize_t)phdr.p_filesz) {
                        interp[phdr.p_filesz - 1] = '\0';
                        if (strstr(interp, "ld-linux-aarch64.so") != NULL) {
                            needs_glibc_loader = 1;
                        }
                    }
                    break;
                }
            }
        }
    }
    close(fd);
    if (needs_glibc_loader) return 1;
    if (!has_interp && (ehdr.e_type == ET_EXEC || ehdr.e_type == ET_DYN)) return 2;
    return 0;
}

static void linx_find_loader(const char* rootfs, char* out, size_t out_sz) {
    RESOLVE_NEXT(int, access, (const char*, int));
    static const char* const CANDIDATES[] = {
        "/lib/ld-linux-aarch64.so.1",
        "/usr/lib/ld-linux-aarch64.so.1",
        "/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
        "/usr/lib/aarch64-linux-gnu/ld-linux-aarch64.so.1",
        NULL
    };
    for (int i = 0; CANDIDATES[i] != NULL; ++i) {
        char cand[PATH_MAX];
        int w = snprintf(cand, sizeof(cand), "%s%s", rootfs, CANDIDATES[i]);
        if (w <= 0 || (size_t)w >= sizeof(cand)) continue;
        if (real_access(cand, X_OK) == 0) {
            snprintf(out, out_sz, "%s", cand);
            return;
        }
        char sym[PATH_MAX];
        if (linx_resolve_abs_symlinks(cand, sym, sizeof(sym), 1) && real_access(sym, X_OK) == 0) {
            snprintf(out, out_sz, "%s", sym);
            return;
        }
    }
    snprintf(out, out_sz, "%s/lib/ld-linux-aarch64.so.1", rootfs);
}

static void linx_build_lib_path(const char* rootfs, char* const* src_env, char* out, size_t out_sz) {
    size_t pos = 0;
    out[0] = '\0';
    // Preserve caller's custom LD_LIBRARY_PATH (translated into rootfs when virtual)
    if (src_env) {
        for (int i = 0; src_env[i] != NULL; ++i) {
            if (strncmp(src_env[i], "LD_LIBRARY_PATH=", 16) == 0 && src_env[i][16] != '\0') {
                char copy[1024];
                snprintf(copy, sizeof(copy), "%s", src_env[i] + 16);
                char* saveptr = NULL;
                for (char* tok = strtok_r(copy, ":", &saveptr); tok != NULL; tok = strtok_r(NULL, ":", &saveptr)) {
                    if (!tok[0]) continue;
                    char tbuf[PATH_MAX];
                    const char* tp = linx_translate_path(tok, tbuf, sizeof(tbuf));
                    int w = snprintf(out + pos, out_sz - pos, "%s%s", pos ? ":" : "", tp);
                    if (w > 0 && (size_t)w < out_sz - pos) pos += (size_t)w;
                }
                break;
            }
        }
    }
    snprintf(out + pos, out_sz - pos,
             "%s%s/usr/lib/aarch64-linux-gnu:%s/lib/aarch64-linux-gnu:%s/usr/lib/firefox:%s/lib:%s/usr/lib",
             pos ? ":" : "", rootfs, rootfs, rootfs, rootfs, rootfs);
}

static void linx_build_preload_path(const char* rootfs, char* const* src_env, char* out, size_t out_sz) {
    RESOLVE_NEXT(int, access, (const char*, int));
    size_t pos = 0;
    out[0] = '\0';

    const char* explicit_preload = getenv("LINX_PRELOAD_LIBS");
    if (explicit_preload && explicit_preload[0]) {
        int w = snprintf(out, out_sz, "%s", explicit_preload);
        if (w > 0 && (size_t)w < out_sz) pos = (size_t)w;
    } else {
        const char* rt_lib = getenv("LINX_RUNTIME_LIB");
        char vfs_path[PATH_MAX];
        char shm_path[PATH_MAX];
        vfs_path[0] = '\0';
        shm_path[0] = '\0';
        if (rt_lib && rt_lib[0]) {
            snprintf(vfs_path, sizeof(vfs_path), "%s/liblinx_vfs.so", rt_lib);
            if (real_access(vfs_path, R_OK) != 0) vfs_path[0] = '\0';
            snprintf(shm_path, sizeof(shm_path), "%s/libandroid-shmem.so", rt_lib);
            if (real_access(shm_path, R_OK) != 0) shm_path[0] = '\0';
        }
        if (!vfs_path[0]) snprintf(vfs_path, sizeof(vfs_path), "%s/usr/lib/liblinx_vfs.so", rootfs);
        if (!shm_path[0]) {
            snprintf(shm_path, sizeof(shm_path), "%s/usr/lib/libandroid-shmem.so", rootfs);
            if (real_access(shm_path, R_OK) != 0) shm_path[0] = '\0';
        }
        if (shm_path[0]) {
            int w = snprintf(out, out_sz, "%s:%s", vfs_path, shm_path);
            if (w > 0 && (size_t)w < out_sz) pos = (size_t)w;
        } else {
            int w = snprintf(out, out_sz, "%s", vfs_path);
            if (w > 0 && (size_t)w < out_sz) pos = (size_t)w;
        }
    }

    // Preserve any additional user-supplied LD_PRELOAD entries
    if (src_env) {
        for (int i = 0; src_env[i] != NULL; ++i) {
            if (strncmp(src_env[i], "LD_PRELOAD=", 11) == 0 && src_env[i][11] != '\0') {
                char copy[512];
                snprintf(copy, sizeof(copy), "%s", src_env[i] + 11);
                char* saveptr = NULL;
                for (char* tok = strtok_r(copy, ": ", &saveptr); tok != NULL; tok = strtok_r(NULL, ": ", &saveptr)) {
                    if (!tok[0] || strstr(tok, "liblinx_vfs.so") || strstr(tok, "libandroid-shmem.so")) continue;
                    char tbuf[PATH_MAX];
                    const char* tp = linx_translate_path(tok, tbuf, sizeof(tbuf));
                    int w = snprintf(out + pos, out_sz - pos, "%s%s", pos ? ":" : "", tp);
                    if (w > 0 && (size_t)w < out_sz - pos) pos += (size_t)w;
                }
                break;
            }
        }
    }
}

static int parse_shebang(const char* path, char* interp_out, size_t interp_sz,
                         char* opt_arg_out, size_t opt_arg_sz) {
    RESOLVE_NEXT(int, open, (const char*, int, ...));
    int fd = real_open(path, O_RDONLY);
    if (fd < 0) return 0;

    char line[256];
    ssize_t n = read(fd, line, sizeof(line) - 1);
    close(fd);
    if (n < 3 || line[0] != '#' || line[1] != '!') return 0;
    line[n] = '\0';

    char* nl = strchr(line, '\n');
    if (nl) *nl = '\0';
    char* cr = strchr(line, '\r');
    if (cr) *cr = '\0';

    char* p = line + 2;
    while (*p == ' ' || *p == '\t') p++;
    if (*p == '\0') return 0;

    char* sp = p;
    while (*sp && *sp != ' ' && *sp != '\t') sp++;
    size_t ilen = (size_t)(sp - p);
    if (ilen == 0 || ilen >= interp_sz) return 0;
    memcpy(interp_out, p, ilen);
    interp_out[ilen] = '\0';

    opt_arg_out[0] = '\0';
    while (*sp == ' ' || *sp == '\t') sp++;
    if (*sp != '\0') {
        size_t alen = strlen(sp);
        if (alen < opt_arg_sz) {
            memcpy(opt_arg_out, sp, alen + 1);
        }
    }
    return 1;
}

// Strip glibc-specific LD_PRELOAD / LD_LIBRARY_PATH before calling Android Bionic binaries
// (/system/bin/sh, /system/bin/app_process for Shizuku rish, etc.) so Bionic linker64 never fails!
static int build_clean_bionic_envp(char* const* src_env, char** out_envp, int max_env) {
    int eidx = 0;
    if (!src_env) {
        out_envp[0] = NULL;
        return 0;
    }
    for (int i = 0; src_env[i] != NULL && eidx < max_env - 1; ++i) {
        if (strncmp(src_env[i], "LD_PRELOAD=", 11) == 0) continue;
        if (strncmp(src_env[i], "LD_LIBRARY_PATH=", 16) == 0) continue;
        if (strncmp(src_env[i], "LINX_SELF_EXE=", 14) == 0) continue;
        out_envp[eidx++] = src_env[i];
    }
    out_envp[eidx] = NULL;
    return eidx;
}

// Shortcut $LINX_HOME/bin/<tool> host-bouncer symlinks straight to $LINX_ROOTFS/usr/bin/<tool>
// when invoked from a glibc process (avoids an unnecessary /system/bin/sh hop).
static const char* maybe_shortcut_host_bouncer(const char* path, const char* rootfs, char* out, size_t out_sz) {
    if (!path || !rootfs) return path;
    const char* linx_bin = getenv("LINX_BIN");
    if (!linx_bin || !linx_bin[0]) return path;
    size_t blen = strlen(linx_bin);
    if (strncmp(path, linx_bin, blen) == 0 && path[blen] == '/') {
        const char* name = path + blen + 1;
        if (name[0] && name[0] != '.' && strchr(name, '/') == NULL && strcmp(name, "rish") != 0) {
            int w = snprintf(out, out_sz, "%s/usr/bin/%s", rootfs, name);
            if (w > 0 && (size_t)w < out_sz) {
                RESOLVE_NEXT(int, access, (const char*, int));
                if (real_access(out, X_OK) == 0) {
                    return out;
                }
            }
        }
    }
    return path;
}

static const char* linx_resolve_self_exe(const char* pathname) {
    if (is_proc_self_exe(pathname)) {
        const char* self_exe = getenv("LINX_SELF_EXE");
        if (self_exe && self_exe[0]) {
            return self_exe;
        }
    }
    return pathname;
}

int execve(const char* pathname, char* const argv[], char* const envp[]) {
    RESOLVE_NEXT(int, execve, (const char*, char* const[], char* const[]));

    pathname = linx_resolve_self_exe(pathname);
    char resolved_buf[PATH_MAX];
    const char* resolved = linx_translate_path(pathname, resolved_buf, sizeof(resolved_buf));
    char sym_buf[PATH_MAX];
    if (linx_resolve_abs_symlinks(resolved, sym_buf, sizeof(sym_buf), 1)) {
        resolved = sym_buf;
    }

    const char* rootfs = linx_get_rootfs();
    if (!rootfs) {
        return real_execve(resolved, argv, envp);
    }

    char shortcut_buf[PATH_MAX];
    resolved = maybe_shortcut_host_bouncer(resolved, rootfs, shortcut_buf, sizeof(shortcut_buf));

    // 1. Handle #! scripts (e.g. #!/usr/bin/env bash or #!/bin/sh or #!/system/bin/sh)
    char sb_interp[256];
    char sb_arg[256];
    if (parse_shebang(resolved, sb_interp, sizeof(sb_interp), sb_arg, sizeof(sb_arg))) {
        char interp_resolved[PATH_MAX];
        const char* ir = linx_translate_path(sb_interp, interp_resolved, sizeof(interp_resolved));

        int orig_argc = 0;
        if (argv) {
            while (argv[orig_argc] != NULL) orig_argc++;
        }

        char* new_argv[orig_argc + 5];
        int idx = 0;
        new_argv[idx++] = (char*)ir;
        if (sb_arg[0] != '\0') {
            new_argv[idx++] = sb_arg;
        }
        new_argv[idx++] = (char*)resolved;
        for (int i = 1; i < orig_argc; ++i) {
            new_argv[idx++] = argv[i];
        }
        new_argv[idx] = NULL;
        return execve(ir, new_argv, envp);
    }

    extern char** environ;
    char* const* src_env = envp ? envp : environ;

    // 2. Route ARM64 glibc ELFs through distro's ld-linux-aarch64.so.1 (Arch, Debian, Ubuntu, ...)
    // Pass --library-path and --preload ONLY via ld-linux args (NEVER pollute environ!)
    // so Go/raw-syscall binaries (agy) and Bionic tools (/system/bin/sh, rish) stay 100% clean.
    int elf_kind = linx_classify_elf(resolved);
    if (elf_kind == 1) {
        char ld_path[PATH_MAX];
        char lib_path[2560];
        char preload_path[1536];
        linx_find_loader(rootfs, ld_path, sizeof(ld_path));
        linx_build_lib_path(rootfs, src_env, lib_path, sizeof(lib_path));
        linx_build_preload_path(rootfs, src_env, preload_path, sizeof(preload_path));

        int orig_argc = 0;
        if (argv) {
            while (argv[orig_argc] != NULL) orig_argc++;
        }

        char* new_argv[orig_argc + 10];
        int idx = 0;
        new_argv[idx++] = ld_path;
        new_argv[idx++] = (char*)"--argv0";
        new_argv[idx++] = (orig_argc > 0 && argv[0]) ? argv[0] : (char*)pathname;
        new_argv[idx++] = (char*)"--library-path";
        new_argv[idx++] = lib_path;
        new_argv[idx++] = (char*)"--preload";
        new_argv[idx++] = preload_path;
        new_argv[idx++] = (char*)resolved;
        for (int i = 1; i < orig_argc; ++i) {
            new_argv[idx++] = argv[i];
        }
        new_argv[idx] = NULL;

        char virtual_exe[512];
        snprintf(virtual_exe, sizeof(virtual_exe), "%s", resolved);
        linx_untranslate_path(virtual_exe, sizeof(virtual_exe));

        int envc = 0;
        int has_rootfs = 0, has_tunables = 0;
        if (src_env) {
            while (src_env[envc] != NULL) {
                if (strncmp(src_env[envc], "LINX_ROOTFS=", 12) == 0) has_rootfs = 1;
                else if (strncmp(src_env[envc], "GLIBC_TUNABLES=", 15) == 0) has_tunables = 1;
                envc++;
            }
        }
        char* new_envp[envc + 5];
        char ev_rootfs[544];
        char ev_selfexe[544];
        int eidx = 0;
        for (int i = 0; i < envc; ++i) {
            if (strncmp(src_env[i], "LINX_SELF_EXE=", 14) == 0) continue;
            if (strncmp(src_env[i], "LD_PRELOAD=", 11) == 0) continue;
            if (strncmp(src_env[i], "LD_LIBRARY_PATH=", 16) == 0) continue;
            new_envp[eidx++] = src_env[i];
        }
        snprintf(ev_selfexe, sizeof(ev_selfexe), "LINX_SELF_EXE=%s", virtual_exe);
        new_envp[eidx++] = ev_selfexe;
        if (!has_rootfs) {
            snprintf(ev_rootfs, sizeof(ev_rootfs), "LINX_ROOTFS=%s", rootfs);
            new_envp[eidx++] = ev_rootfs;
        }
        if (!has_tunables) {
            new_envp[eidx++] = (char*)"GLIBC_TUNABLES=glibc.pthread.rseq=0";
        }
        new_envp[eidx] = NULL;

        return real_execve(ld_path, new_argv, new_envp);
    }

    // 2b. Static AArch64 ELF inside rootfs (LD_PRELOAD cannot intercept static binaries):
    // Optionally delegate to hybrid proot fallback if LINX_STATIC_FALLBACK is set to a valid proot path.
    if (elf_kind == 2 && strncmp(resolved, rootfs, strlen(rootfs)) == 0) {
        const char* proot_bin = getenv("LINX_STATIC_FALLBACK");
        RESOLVE_NEXT(int, access, (const char*, int));
        if (proot_bin && proot_bin[0] == '/' && real_access(proot_bin, X_OK) == 0) {
            char virtual_exe[PATH_MAX];
            snprintf(virtual_exe, sizeof(virtual_exe), "%s", resolved);
            linx_untranslate_path(virtual_exe, sizeof(virtual_exe));

            int orig_argc = 0;
            if (argv) while (argv[orig_argc] != NULL) orig_argc++;
            char* proot_argv[orig_argc + 16];
            int idx = 0;
            proot_argv[idx++] = (char*)proot_bin;
            proot_argv[idx++] = (char*)"-r";
            proot_argv[idx++] = (char*)rootfs;
            if (linx_fakeroot_enabled()) proot_argv[idx++] = (char*)"-0";
            proot_argv[idx++] = (char*)"-b";
            proot_argv[idx++] = (char*)"/dev";
            proot_argv[idx++] = (char*)"-b";
            proot_argv[idx++] = (char*)"/proc";
            proot_argv[idx++] = (char*)"-b";
            proot_argv[idx++] = (char*)"/sys";
            proot_argv[idx++] = virtual_exe;
            for (int i = 1; i < orig_argc; ++i) proot_argv[idx++] = argv[i];
            proot_argv[idx] = NULL;

            int envc = 0;
            if (src_env) while (src_env[envc] != NULL) envc++;
            char* clean_envp[envc + 2];
            build_clean_bionic_envp(src_env, clean_envp, envc + 2);
            return real_execve(proot_bin, proot_argv, clean_envp);
        } else if (getenv("LINX_STATIC_WARN")) {
            fprintf(stderr, "[linx] warning: static ELF cannot use LD_PRELOAD VFS: %s\n", resolved);
        }
    }

    // 3. Android Bionic binary (/system/bin/sh, /system/bin/app_process, etc.): strip glibc LD_* vars!
    int envc = 0;
    if (src_env) {
        while (src_env[envc] != NULL) envc++;
    }
    char* bionic_envp[envc + 2];
    build_clean_bionic_envp(src_env, bionic_envp, envc + 2);
    return real_execve(resolved, argv, bionic_envp);
}

// Resolve a command name (without '/') against $PATH inside $LINX_ROOTFS
static int resolve_in_path(const char* file, char* out, size_t out_sz) {
    if (!file || !file[0]) return 0;
    if (strchr(file, '/') != NULL) {
        const char* t = linx_translate_path(file, out, out_sz);
        if (t != out) {
            snprintf(out, out_sz, "%s", t);
        }
        return 1;
    }
    const char* path_env = getenv("PATH");
    if (!path_env || !path_env[0]) path_env = "/usr/local/bin:/usr/bin:/bin";

    char copy[4096];
    snprintf(copy, sizeof(copy), "%s", path_env);
    char* saveptr = NULL;
    for (char* dir = strtok_r(copy, ":", &saveptr); dir != NULL; dir = strtok_r(NULL, ":", &saveptr)) {
        char cand[PATH_MAX];
        snprintf(cand, sizeof(cand), "%s/%s", dir, file);
        char translated[PATH_MAX];
        const char* real_cand = linx_translate_path(cand, translated, sizeof(translated));
        if (access(real_cand, X_OK) == 0) {
            snprintf(out, out_sz, "%s", real_cand);
            return 1;
        }
    }
    return 0;
}

extern char** environ;

int execv(const char* pathname, char* const argv[]) {
    return execve(pathname, argv, environ);
}

int execvp(const char* file, char* const argv[]) {
    char resolved[PATH_MAX];
    if (resolve_in_path(file, resolved, sizeof(resolved))) {
        return execve(resolved, argv, environ);
    }
    errno = ENOENT;
    return -1;
}

int execvpe(const char* file, char* const argv[], char* const envp[]) {
    char resolved[PATH_MAX];
    if (resolve_in_path(file, resolved, sizeof(resolved))) {
        return execve(resolved, argv, envp);
    }
    errno = ENOENT;
    return -1;
}

int execl(const char* pathname, const char* arg, ...) {
    char* argv[256];
    int argc = 0;
    argv[argc++] = (char*)arg;
    if (arg != NULL) {
        va_list ap;
        va_start(ap, arg);
        while (argc < 255) {
            char* next = va_arg(ap, char*);
            argv[argc++] = next;
            if (!next) break;
        }
        va_end(ap);
    }
    argv[255] = NULL;
    return execve(pathname, argv, environ);
}

int execlp(const char* file, const char* arg, ...) {
    char* argv[256];
    int argc = 0;
    argv[argc++] = (char*)arg;
    if (arg != NULL) {
        va_list ap;
        va_start(ap, arg);
        while (argc < 255) {
            char* next = va_arg(ap, char*);
            argv[argc++] = next;
            if (!next) break;
        }
        va_end(ap);
    }
    argv[255] = NULL;
    return execvp(file, argv);
}

int execle(const char* pathname, const char* arg, ...) {
    char* argv[256];
    int argc = 0;
    argv[argc++] = (char*)arg;
    char* const* envp = environ;
    va_list ap;
    va_start(ap, arg);
    if (arg != NULL) {
        while (argc < 255) {
            char* next = va_arg(ap, char*);
            argv[argc++] = next;
            if (!next) break;
        }
    }
    envp = va_arg(ap, char* const*);
    va_end(ap);
    argv[255] = NULL;
    return execve(pathname, argv, envp ? envp : environ);
}

static int linx_spawn_common(pid_t* pid, const char* resolved,
                             const posix_spawn_file_actions_t* file_actions,
                             const posix_spawnattr_t* attrp,
                             char* const argv[], char* const envp[]) {
    RESOLVE_NEXT(int, posix_spawn,
                 (pid_t*, const char*, const posix_spawn_file_actions_t*,
                  const posix_spawnattr_t*, char* const[], char* const[]));

    const char* rootfs = linx_get_rootfs();
    if (!rootfs) {
        return real_posix_spawn(pid, resolved, file_actions, attrp, argv, envp);
    }

    char shortcut_buf[PATH_MAX];
    resolved = maybe_shortcut_host_bouncer(resolved, rootfs, shortcut_buf, sizeof(shortcut_buf));

    char sb_interp[256];
    char sb_arg[256];
    if (parse_shebang(resolved, sb_interp, sizeof(sb_interp), sb_arg, sizeof(sb_arg))) {
        char ir_buf[PATH_MAX];
        const char* ir = linx_translate_path(sb_interp, ir_buf, sizeof(ir_buf));
        int orig_argc = 0;
        if (argv) while (argv[orig_argc] != NULL) orig_argc++;
        char* new_argv[orig_argc + 5];
        int idx = 0;
        new_argv[idx++] = (char*)ir;
        if (sb_arg[0]) new_argv[idx++] = sb_arg;
        new_argv[idx++] = (char*)resolved;
        for (int i = 1; i < orig_argc; ++i) new_argv[idx++] = argv[i];
        new_argv[idx] = NULL;
        return linx_spawn_common(pid, ir, file_actions, attrp, new_argv, envp);
    }

    char* const* src_env = envp ? envp : environ;

    if (linx_classify_elf(resolved) == 1) {
        char ld_path[PATH_MAX];
        char lib_path[2560];
        char preload_path[1536];
        linx_find_loader(rootfs, ld_path, sizeof(ld_path));
        linx_build_lib_path(rootfs, src_env, lib_path, sizeof(lib_path));
        linx_build_preload_path(rootfs, src_env, preload_path, sizeof(preload_path));
        int orig_argc = 0;
        if (argv) while (argv[orig_argc] != NULL) orig_argc++;
        char* new_argv[orig_argc + 10];
        int idx = 0;
        new_argv[idx++] = ld_path;
        new_argv[idx++] = (char*)"--argv0";
        new_argv[idx++] = (orig_argc > 0 && argv[0]) ? argv[0] : (char*)resolved;
        new_argv[idx++] = (char*)"--library-path";
        new_argv[idx++] = lib_path;
        new_argv[idx++] = (char*)"--preload";
        new_argv[idx++] = preload_path;
        new_argv[idx++] = (char*)resolved;
        for (int i = 1; i < orig_argc; ++i) new_argv[idx++] = argv[i];
        new_argv[idx] = NULL;

        char virtual_exe[512];
        snprintf(virtual_exe, sizeof(virtual_exe), "%s", resolved);
        linx_untranslate_path(virtual_exe, sizeof(virtual_exe));

        int envc = 0;
        int has_rootfs = 0, has_tunables = 0;
        if (src_env) {
            while (src_env[envc] != NULL) {
                if (strncmp(src_env[envc], "LINX_ROOTFS=", 12) == 0) has_rootfs = 1;
                else if (strncmp(src_env[envc], "GLIBC_TUNABLES=", 15) == 0) has_tunables = 1;
                envc++;
            }
        }
        char* new_envp[envc + 5];
        char ev_rootfs[544];
        char ev_selfexe[544];
        int eidx = 0;
        for (int i = 0; i < envc; ++i) {
            if (strncmp(src_env[i], "LINX_SELF_EXE=", 14) == 0) continue;
            if (strncmp(src_env[i], "LD_PRELOAD=", 11) == 0) continue;
            if (strncmp(src_env[i], "LD_LIBRARY_PATH=", 16) == 0) continue;
            new_envp[eidx++] = src_env[i];
        }
        snprintf(ev_selfexe, sizeof(ev_selfexe), "LINX_SELF_EXE=%s", virtual_exe);
        new_envp[eidx++] = ev_selfexe;
        if (!has_rootfs) {
            snprintf(ev_rootfs, sizeof(ev_rootfs), "LINX_ROOTFS=%s", rootfs);
            new_envp[eidx++] = ev_rootfs;
        }
        if (!has_tunables) {
            new_envp[eidx++] = (char*)"GLIBC_TUNABLES=glibc.pthread.rseq=0";
        }
        new_envp[eidx] = NULL;

        return real_posix_spawn(pid, ld_path, file_actions, attrp, new_argv, new_envp);
    }

    int envc = 0;
    if (src_env) {
        while (src_env[envc] != NULL) envc++;
    }
    char* bionic_envp[envc + 2];
    build_clean_bionic_envp(src_env, bionic_envp, envc + 2);
    return real_posix_spawn(pid, resolved, file_actions, attrp, argv, bionic_envp);
}

int posix_spawn(pid_t* pid, const char* path,
                const posix_spawn_file_actions_t* file_actions,
                const posix_spawnattr_t* attrp,
                char* const argv[], char* const envp[]) {
    path = linx_resolve_self_exe(path);
    char buf[PATH_MAX];
    const char* resolved = linx_translate_path(path, buf, sizeof(buf));
    return linx_spawn_common(pid, resolved, file_actions, attrp, argv, envp);
}

int posix_spawnp(pid_t* pid, const char* file,
                 const posix_spawn_file_actions_t* file_actions,
                 const posix_spawnattr_t* attrp,
                 char* const argv[], char* const envp[]) {
    char resolved[PATH_MAX];
    if (!resolve_in_path(file, resolved, sizeof(resolved))) {
        return ENOENT;
    }
    return linx_spawn_common(pid, resolved, file_actions, attrp, argv, envp);
}

// --- Virtual UID/GID fakeroot + Android single-UID sandbox privilege-drop helpers ---
uid_t getuid(void) {
    if (linx_fakeroot_enabled()) return 0;
    return linx_real_uid();
}
uid_t geteuid(void) {
    if (linx_fakeroot_enabled()) return 0;
    RESOLVE_NEXT(uid_t, geteuid, (void));
    return real_geteuid ? real_geteuid() : linx_real_uid();
}
gid_t getgid(void) {
    if (linx_fakeroot_enabled()) return 0;
    return linx_real_gid();
}
gid_t getegid(void) {
    if (linx_fakeroot_enabled()) return 0;
    RESOLVE_NEXT(gid_t, getegid, (void));
    return real_getegid ? real_getegid() : linx_real_gid();
}
int getresuid(uid_t* ruid, uid_t* euid, uid_t* suid) {
    if (linx_fakeroot_enabled()) {
        if (ruid) *ruid = 0;
        if (euid) *euid = 0;
        if (suid) *suid = 0;
        return 0;
    }
    RESOLVE_NEXT(int, getresuid, (uid_t*, uid_t*, uid_t*));
    return real_getresuid(ruid, euid, suid);
}
int getresgid(gid_t* rgid, gid_t* egid, gid_t* sgid) {
    if (linx_fakeroot_enabled()) {
        if (rgid) *rgid = 0;
        if (egid) *egid = 0;
        if (sgid) *sgid = 0;
        return 0;
    }
    RESOLVE_NEXT(int, getresgid, (gid_t*, gid_t*, gid_t*));
    return real_getresgid(rgid, egid, sgid);
}
int getgroups(int size, gid_t list[]) {
    if (linx_fakeroot_enabled()) {
        if (size == 0) return 1;
        if (list) list[0] = 0;
        return 1;
    }
    RESOLVE_NEXT(int, getgroups, (int, gid_t[]));
    return real_getgroups(size, list);
}
int setgroups(size_t size, const gid_t* list) { (void)size; (void)list; return 0; }
int initgroups(const char* user, gid_t group) { (void)user; (void)group; return 0; }
int setuid(uid_t uid) { (void)uid; return 0; }
int setgid(gid_t gid) { (void)gid; return 0; }
int seteuid(uid_t uid) { (void)uid; return 0; }
int setegid(gid_t gid) { (void)gid; return 0; }
int setreuid(uid_t ruid, uid_t euid) { (void)ruid; (void)euid; return 0; }
int setregid(gid_t rgid, gid_t egid) { (void)rgid; (void)egid; return 0; }
int setresuid(uid_t ruid, uid_t euid, uid_t suid) { (void)ruid; (void)euid; (void)suid; return 0; }
int setresgid(gid_t rgid, gid_t egid, gid_t sgid) { (void)rgid; (void)egid; (void)sgid; return 0; }

// --- Android SELinux-compatible memfd_create() emulation ---
// Android 16 SELinux blocks open("/proc/self/fd/<kernel_memfd>", O_RDONLY) with EACCES,
// which breaks Firefox SharedMemoryPlatform_posix::Freeze() & SharedMap.
// An unlinked regular file in $LINX_ROOTFS/tmp supports open("/proc/self/fd/<fd>", O_RDONLY),
// post-open ftruncate(), live coherent dual-fd mmap(), and SCM_RIGHTS natively on Android 16!
#ifndef F_ADD_SEALS
#define F_ADD_SEALS 1033
#endif
#ifndef F_GET_SEALS
#define F_GET_SEALS 1034
#endif
#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

static int linx_emulated_memfd_create(const char* name, unsigned int flags) {
    (void)name;
    const char* rootfs = linx_get_rootfs();
    if (!rootfs) return -1;
    RESOLVE_NEXT(int, open, (const char*, int, ...));
    RESOLVE_NEXT(int, unlink, (const char*));
    static unsigned int mfd_seq = 0;
    unsigned int id = __sync_add_and_fetch(&mfd_seq, 1);
    char path[512];
    int w = snprintf(path, sizeof(path), "%s/tmp/.linx_mfd_%d_%u", rootfs, (int)getpid(), id);
    if (w <= 0 || (size_t)w >= sizeof(path)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    int oflags = O_RDWR | O_CREAT | O_EXCL | ((flags & MFD_CLOEXEC) ? O_CLOEXEC : 0);
    int fd = real_open(path, oflags, 0600);
    if (fd >= 0) {
        real_unlink(path);
    }
    return fd;
}

int memfd_create(const char* name, unsigned int flags) {
    int fd = linx_emulated_memfd_create(name, flags);
    if (fd >= 0) return fd;
    RESOLVE_NEXT(int, memfd_create, (const char*, unsigned int));
    return real_memfd_create(name, flags);
}

static int linx_emulated_seals_for_fd(int fd) {
    RESOLVE_NEXT(int, fcntl, (int, int, ...));
    int fl = real_fcntl ? real_fcntl(fd, F_GETFL, 0) : -1;
    // F_SEAL_SEAL(1) | F_SEAL_SHRINK(2) | F_SEAL_GROW(4) | F_SEAL_WRITE(8)
    if (fl >= 0 && (fl & O_ACCMODE) == O_RDONLY) {
        return 0x000F;
    }
    return 0x0002;  // F_SEAL_SHRINK so Firefox IsSafeToMap() accepts shared memory handles
}

int fcntl(int fd, int cmd, ...) {
    RESOLVE_NEXT(int, fcntl, (int, int, ...));
    va_list ap;
    va_start(ap, cmd);
    unsigned long arg = va_arg(ap, unsigned long);
    va_end(ap);
    int rc = real_fcntl(fd, cmd, arg);
    if (rc < 0 && (errno == EINVAL || errno == EPERM)) {
        if (cmd == F_ADD_SEALS) return 0;
        if (cmd == F_GET_SEALS) return linx_emulated_seals_for_fd(fd);
    }
    return rc;
}

int fcntl64(int fd, int cmd, ...) {
    RESOLVE_NEXT(int, fcntl64, (int, int, ...));
    va_list ap;
    va_start(ap, cmd);
    unsigned long arg = va_arg(ap, unsigned long);
    va_end(ap);
    int rc = real_fcntl64(fd, cmd, arg);
    if (rc < 0 && (errno == EINVAL || errno == EPERM)) {
        if (cmd == F_ADD_SEALS) return 0;
        if (cmd == F_GET_SEALS) return linx_emulated_seals_for_fd(fd);
    }
    return rc;
}

// AArch64 syscall numbers blocked by Android 14-16 seccomp (return ENOSYS so GLib/WebKitGTK fall back cleanly)
#ifndef __NR_userfaultfd
#define __NR_userfaultfd 282
#endif
#ifndef __NR_pkey_alloc
#define __NR_pkey_alloc 289
#endif
#ifndef __NR_pidfd_open
#define __NR_pidfd_open 434
#endif
#ifndef __NR_clone3
#define __NR_clone3 435
#endif
#ifndef __NR_close_range
#define __NR_close_range 436
#endif
#ifndef __NR_openat2
#define __NR_openat2 437
#endif
#ifndef __NR_faccessat2
#define __NR_faccessat2 439
#endif

long syscall(long number, ...) {
    RESOLVE_NEXT(long, syscall, (long, ...));
    va_list ap;
    va_start(ap, number);
    long a1 = va_arg(ap, long);
    long a2 = va_arg(ap, long);
    long a3 = va_arg(ap, long);
    long a4 = va_arg(ap, long);
    long a5 = va_arg(ap, long);
    long a6 = va_arg(ap, long);
    va_end(ap);
#ifdef __NR_memfd_create
    if (number == __NR_memfd_create) {
        int fd = linx_emulated_memfd_create((const char*)a1, (unsigned int)a2);
        if (fd >= 0) return (long)fd;
    }
#endif
    if (number == __NR_faccessat2) {
        return (long)faccessat((int)a1, (const char*)a2, (int)a3, (int)a4);
    }
    if (number == __NR_close_range ||
        number == __NR_pidfd_open ||
        number == __NR_clone3 ||
        number == __NR_openat2 ||
        number == __NR_userfaultfd ||
        number == __NR_pkey_alloc) {
        errno = ENOSYS;
        return -1;
    }
    return real_syscall(number, a1, a2, a3, a4, a5, a6);
}
