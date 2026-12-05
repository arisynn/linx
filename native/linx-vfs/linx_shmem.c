#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/shm.h>
#include <sys/syscall.h>
#include <unistd.h>

/**
 * Lightweight SysV Shared Memory shim (shmget/shmat/shmdt/shmctl) backed by
 * Linux memfd_create() (fallback: tmpfile in $TMPDIR) so X11 MIT-SHM and
 * Firefox IPC work seamlessly on Android kernels without SysV IPC.
 */

#define MAX_SHM_SEGMENTS 256

typedef struct {
    int in_use;
    int id;
    key_t key;
    int fd;
    size_t size;
    void* addr;
    int marked_rmid;
} linx_shm_entry_t;

static pthread_mutex_t g_shm_lock = PTHREAD_MUTEX_INITIALIZER;
static linx_shm_entry_t g_segments[MAX_SHM_SEGMENTS];
static int g_next_id = 1000;

static int create_backing_fd(size_t size) {
    int fd = -1;
#ifdef __NR_memfd_create
    fd = (int)syscall(__NR_memfd_create, "linx_shm", 0);
#endif
    if (fd < 0) {
        const char* tmpdir = getenv("TMPDIR");
        if (!tmpdir || !tmpdir[0]) tmpdir = "/tmp";
        char tmpl[512];
        snprintf(tmpl, sizeof(tmpl), "%s/linx_shm_XXXXXX", tmpdir);
        fd = mkstemp(tmpl);
        if (fd >= 0) unlink(tmpl);
    }
    if (fd >= 0 && ftruncate(fd, (off_t)size) != 0) {
        close(fd);
        return -1;
    }
    return fd;
}

int shmget(key_t key, size_t size, int shmflg) {
    pthread_mutex_lock(&g_shm_lock);

    if (key != IPC_PRIVATE) {
        for (int i = 0; i < MAX_SHM_SEGMENTS; ++i) {
            if (g_segments[i].in_use && g_segments[i].key == key) {
                if ((shmflg & IPC_CREAT) && (shmflg & IPC_EXCL)) {
                    pthread_mutex_unlock(&g_shm_lock);
                    errno = EEXIST;
                    return -1;
                }
                int existing_id = g_segments[i].id;
                pthread_mutex_unlock(&g_shm_lock);
                return existing_id;
            }
        }
        if (!(shmflg & IPC_CREAT)) {
            pthread_mutex_unlock(&g_shm_lock);
            errno = ENOENT;
            return -1;
        }
    }

    int slot = -1;
    for (int i = 0; i < MAX_SHM_SEGMENTS; ++i) {
        if (!g_segments[i].in_use) {
            slot = i;
            break;
        }
    }
    if (slot < 0) {
        pthread_mutex_unlock(&g_shm_lock);
        errno = ENOSPC;
        return -1;
    }

    size_t alloc_size = size > 0 ? size : 4096;
    int fd = create_backing_fd(alloc_size);
    if (fd < 0) {
        pthread_mutex_unlock(&g_shm_lock);
        errno = ENOMEM;
        return -1;
    }

    linx_shm_entry_t* e = &g_segments[slot];
    e->in_use = 1;
    e->id = g_next_id++;
    e->key = key;
    e->fd = fd;
    e->size = alloc_size;
    e->addr = NULL;
    e->marked_rmid = 0;

    int id = e->id;
    pthread_mutex_unlock(&g_shm_lock);
    return id;
}

void* shmat(int shmid, const void* shmaddr, int shmflg) {
    pthread_mutex_lock(&g_shm_lock);
    linx_shm_entry_t* e = NULL;
    for (int i = 0; i < MAX_SHM_SEGMENTS; ++i) {
        if (g_segments[i].in_use && g_segments[i].id == shmid) {
            e = &g_segments[i];
            break;
        }
    }
    if (!e) {
        pthread_mutex_unlock(&g_shm_lock);
        errno = EINVAL;
        return (void*)-1;
    }

    int prot = PROT_READ | ((shmflg & SHM_RDONLY) ? 0 : PROT_WRITE);
    void* ptr = mmap((void*)shmaddr, e->size, prot, MAP_SHARED, e->fd, 0);
    if (ptr == MAP_FAILED) {
        pthread_mutex_unlock(&g_shm_lock);
        return (void*)-1;
    }
    e->addr = ptr;
    pthread_mutex_unlock(&g_shm_lock);
    return ptr;
}

int shmdt(const void* shmaddr) {
    pthread_mutex_lock(&g_shm_lock);
    for (int i = 0; i < MAX_SHM_SEGMENTS; ++i) {
        if (g_segments[i].in_use && g_segments[i].addr == shmaddr) {
            munmap((void*)shmaddr, g_segments[i].size);
            g_segments[i].addr = NULL;
            if (g_segments[i].marked_rmid) {
                close(g_segments[i].fd);
                g_segments[i].in_use = 0;
            }
            pthread_mutex_unlock(&g_shm_lock);
            return 0;
        }
    }
    pthread_mutex_unlock(&g_shm_lock);
    errno = EINVAL;
    return -1;
}

int shmctl(int shmid, int cmd, struct shmid_ds* buf) {
    pthread_mutex_lock(&g_shm_lock);
    linx_shm_entry_t* e = NULL;
    for (int i = 0; i < MAX_SHM_SEGMENTS; ++i) {
        if (g_segments[i].in_use && g_segments[i].id == shmid) {
            e = &g_segments[i];
            break;
        }
    }
    if (!e) {
        pthread_mutex_unlock(&g_shm_lock);
        errno = EINVAL;
        return -1;
    }

    if (cmd == IPC_RMID) {
        e->marked_rmid = 1;
        if (e->addr == NULL) {
            close(e->fd);
            e->in_use = 0;
        }
    } else if (cmd == IPC_STAT && buf != NULL) {
        memset(buf, 0, sizeof(*buf));
        buf->shm_segsz = e->size;
        buf->shm_nattch = e->addr ? 1 : 0;
    }

    pthread_mutex_unlock(&g_shm_lock);
    return 0;
}
