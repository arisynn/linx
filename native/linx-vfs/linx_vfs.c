#define _GNU_SOURCE
#include "linx_path.h"

#include <dirent.h>
#include <dlfcn.h>
#include <elf.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <spawn.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <sys/un.h>
#include <unistd.h>

#define RESOLVE_NEXT(ret_type, name, args)               \
    static ret_type (*real_##name) args = NULL;          \
    if (!real_##name) {                                  \
        real_##name = dlsym(RTLD_NEXT, #name);           \
    }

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
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    return real_open(p, flags, mode);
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
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    return real_open64(p, flags, mode);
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
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    return real_openat(dirfd, p, flags, mode);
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
    char buf[PATH_MAX];
    const char* p = linx_translate_path(pathname, buf, sizeof(buf));
    return real_openat64(dirfd, p, flags, mode);
}

FILE* fopen(const char* pathname, const char* mode) {
    RESOLVE_NEXT(FILE*, fopen, (const char*, const char*));
    char buf[PATH_MAX];
    return real_fopen(linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

FILE* fopen64(const char* pathname, const char* mode) {
    RESOLVE_NEXT(FILE*, fopen64, (const char*, const char*));
    char buf[PATH_MAX];
    return real_fopen64(linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

// --- stat / lstat / fstatat / statx / access ---

int stat(const char* pathname, struct stat* statbuf) {
    RESOLVE_NEXT(int, stat, (const char*, struct stat*));
    char buf[PATH_MAX];
    return real_stat(linx_translate_path(pathname, buf, sizeof(buf)), statbuf);
}

int lstat(const char* pathname, struct stat* statbuf) {
    RESOLVE_NEXT(int, lstat, (const char*, struct stat*));
    char buf[PATH_MAX];
    return real_lstat(linx_translate_path(pathname, buf, sizeof(buf)), statbuf);
}

int fstatat(int dirfd, const char* pathname, struct stat* statbuf, int flags) {
    RESOLVE_NEXT(int, fstatat, (int, const char*, struct stat*, int));
    char buf[PATH_MAX];
    return real_fstatat(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), statbuf, flags);
}

int statx(int dirfd, const char* pathname, int flags, unsigned int mask, struct statx* statxbuf) {
    RESOLVE_NEXT(int, statx, (int, const char*, int, unsigned int, struct statx*));
    char buf[PATH_MAX];
    return real_statx(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), flags, mask, statxbuf);
}

int access(const char* pathname, int mode) {
    RESOLVE_NEXT(int, access, (const char*, int));
    char buf[PATH_MAX];
    return real_access(linx_translate_path(pathname, buf, sizeof(buf)), mode);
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

// --- dlopen() redirection (Vulkan ICDs, Mesa DRI/Zink, GTK3 modules, Firefox libxul) ---

void* dlopen(const char* filename, int flags) {
    RESOLVE_NEXT(void*, dlopen, (const char*, int));
    if (!filename || filename[0] != '/') {
        return real_dlopen(filename, flags);
    }
    char buf[PATH_MAX];
    const char* translated = linx_translate_path(filename, buf, sizeof(buf));
    void* handle = real_dlopen(translated, flags);
    if (!handle && translated != filename) {
        return real_dlopen(filename, flags);
    }
    return handle;
}

// --- Directory & filesystem mutations ---

DIR* opendir(const char* name) {
    RESOLVE_NEXT(DIR*, opendir, (const char*));
    char buf[PATH_MAX];
    return real_opendir(linx_translate_path(name, buf, sizeof(buf)));
}

int chdir(const char* path) {
    RESOLVE_NEXT(int, chdir, (const char*));
    char buf[PATH_MAX];
    return real_chdir(linx_translate_path(path, buf, sizeof(buf)));
}

char* getcwd(char* buf, size_t size) {
    RESOLVE_NEXT(char*, getcwd, (char*, size_t));
    char* res = real_getcwd(buf, size);
    if (res) {
        linx_untranslate_path(res, size ? size : strlen(res) + 1);
    }
    return res;
}

ssize_t readlink(const char* pathname, char* out, size_t bufsiz) {
    RESOLVE_NEXT(ssize_t, readlink, (const char*, char*, size_t));
    char buf[PATH_MAX];
    return real_readlink(linx_translate_path(pathname, buf, sizeof(buf)), out, bufsiz);
}

ssize_t readlinkat(int dirfd, const char* pathname, char* out, size_t bufsiz) {
    RESOLVE_NEXT(ssize_t, readlinkat, (int, const char*, char*, size_t));
    char buf[PATH_MAX];
    return real_readlinkat(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), out, bufsiz);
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

int chmod(const char* pathname, mode_t mode) {
    RESOLVE_NEXT(int, chmod, (const char*, mode_t));
    char buf[PATH_MAX];
    return real_chmod(linx_translate_path(pathname, buf, sizeof(buf)), mode);
}

int fchmodat(int dirfd, const char* pathname, mode_t mode, int flags) {
    RESOLVE_NEXT(int, fchmodat, (int, const char*, mode_t, int));
    char buf[PATH_MAX];
    return real_fchmodat(dirfd, linx_translate_path(pathname, buf, sizeof(buf)), mode, flags);
}

int symlink(const char* target, const char* linkpath) {
    RESOLVE_NEXT(int, symlink, (const char*, const char*));
    char lbuf[PATH_MAX];
    return real_symlink(target, linx_translate_path(linkpath, lbuf, sizeof(lbuf)));
}

int symlinkat(const char* target, int newdirfd, const char* linkpath) {
    RESOLVE_NEXT(int, symlinkat, (const char*, int, const char*));
    char lbuf[PATH_MAX];
    return real_symlinkat(target, newdirfd, linx_translate_path(linkpath, lbuf, sizeof(lbuf)));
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

// --- Zero-PRoot ELF & Shebang execve() hook ---

static int is_glibc_elf_needing_loader(const char* path) {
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

    int needs_loader = 0;
    if (ehdr.e_phnum > 0 && ehdr.e_phnum < 64 && ehdr.e_phentsize == sizeof(Elf64_Phdr)) {
        if (lseek(fd, (off_t)ehdr.e_phoff, SEEK_SET) >= 0) {
            for (uint16_t i = 0; i < ehdr.e_phnum; ++i) {
                Elf64_Phdr phdr;
                if (read(fd, &phdr, sizeof(phdr)) != (ssize_t)sizeof(phdr)) break;
                if (phdr.p_type == PT_INTERP && phdr.p_filesz > 0 && phdr.p_filesz < 256) {
                    char interp[256];
                    if (pread(fd, interp, phdr.p_filesz, (off_t)phdr.p_offset) == (ssize_t)phdr.p_filesz) {
                        interp[phdr.p_filesz - 1] = '\0';
                        if (strstr(interp, "ld-linux-aarch64.so") != NULL) {
                            needs_loader = 1;
                        }
                    }
                    break;
                }
            }
        }
    }
    close(fd);
    return needs_loader;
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

int execve(const char* pathname, char* const argv[], char* const envp[]) {
    RESOLVE_NEXT(int, execve, (const char*, char* const[], char* const[]));

    char resolved_buf[PATH_MAX];
    const char* resolved = linx_translate_path(pathname, resolved_buf, sizeof(resolved_buf));

    const char* rootfs = linx_get_rootfs();
    if (!rootfs) {
        return real_execve(resolved, argv, envp);
    }

    // 1. Handle #! scripts (e.g. #!/usr/bin/env bash or #!/bin/sh)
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

    // 2. Route Arch ARM64 glibc ELFs through $LINX_ROOTFS/lib/ld-linux-aarch64.so.1
    if (is_glibc_elf_needing_loader(resolved)) {
        char ld_path[PATH_MAX];
        char lib_path[PATH_MAX * 2];
        snprintf(ld_path, sizeof(ld_path), "%s/lib/ld-linux-aarch64.so.1", rootfs);
        snprintf(lib_path, sizeof(lib_path), "%s/lib:%s/usr/lib:%s/usr/lib/firefox",
                 rootfs, rootfs, rootfs);

        int orig_argc = 0;
        if (argv) {
            while (argv[orig_argc] != NULL) orig_argc++;
        }

        char* new_argv[orig_argc + 6];
        int idx = 0;
        new_argv[idx++] = ld_path;
        new_argv[idx++] = (char*)"--argv0";
        new_argv[idx++] = (orig_argc > 0 && argv[0]) ? argv[0] : (char*)pathname;
        new_argv[idx++] = (char*)"--library-path";
        new_argv[idx++] = lib_path;
        new_argv[idx++] = (char*)resolved;
        for (int i = 1; i < orig_argc; ++i) {
            new_argv[idx++] = argv[i];
        }
        new_argv[idx] = NULL;
        return real_execve(ld_path, new_argv, envp);
    }

    return real_execve(resolved, argv, envp);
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

    if (is_glibc_elf_needing_loader(resolved)) {
        char ld_path[PATH_MAX];
        char lib_path[PATH_MAX * 2];
        snprintf(ld_path, sizeof(ld_path), "%s/lib/ld-linux-aarch64.so.1", rootfs);
        snprintf(lib_path, sizeof(lib_path), "%s/lib:%s/usr/lib:%s/usr/lib/firefox",
                 rootfs, rootfs, rootfs);
        int orig_argc = 0;
        if (argv) while (argv[orig_argc] != NULL) orig_argc++;
        char* new_argv[orig_argc + 6];
        int idx = 0;
        new_argv[idx++] = ld_path;
        new_argv[idx++] = (char*)"--argv0";
        new_argv[idx++] = (orig_argc > 0 && argv[0]) ? argv[0] : (char*)resolved;
        new_argv[idx++] = (char*)"--library-path";
        new_argv[idx++] = lib_path;
        new_argv[idx++] = (char*)resolved;
        for (int i = 1; i < orig_argc; ++i) new_argv[idx++] = argv[i];
        new_argv[idx] = NULL;
        return real_posix_spawn(pid, ld_path, file_actions, attrp, new_argv, envp);
    }

    return real_posix_spawn(pid, resolved, file_actions, attrp, argv, envp);
}

int posix_spawn(pid_t* pid, const char* path,
                const posix_spawn_file_actions_t* file_actions,
                const posix_spawnattr_t* attrp,
                char* const argv[], char* const envp[]) {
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
