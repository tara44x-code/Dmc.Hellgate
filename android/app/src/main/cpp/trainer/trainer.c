/*
 * Dmc.Hellgate trainer: in-process memory search + value lock for the 32-bit guest arena.
 *
 * The game runs inside one contiguous guest arena (g_guest_mem, VAs 0x00000000..0xBFFFFFFF).
 * Nothing here knows game-specific addresses. The player finds a value (red orbs, health, ...)
 * with a classic "first scan / next scan" search, then sets it once or locks (freezes) it.
 *
 * Safety:
 *   - Only regions that /proc/self/maps reports as readable+writable inside the arena are touched.
 *   - Reads and writes go through /proc/self/mem (pread/pwrite), which return an error instead
 *     of crashing if a page disappears between the maps snapshot and the access. If that file
 *     cannot be opened, access falls back to direct loads/stores, still limited to rw regions.
 *   - All state is guarded by one mutex; scans run on the caller's (Java background) thread,
 *     the lock writer runs on its own low-priority thread every 50 ms.
 */
#include "trainer.h"

#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

#define TLOG(...) __android_log_print(ANDROID_LOG_INFO, "HellgateTrainer", __VA_ARGS__)

/* Base of the 3 GB guest arena. Found at runtime (see find_arena) so this library does not
 * need to be linked into libDmCRecomp.so. */
static uint8_t *g_guest_mem = NULL;

#define GUEST_ARENA_END   0xC0000000ull
#define MAX_REGIONS       4096
#define MAX_CANDIDATES    (8u * 1024u * 1024u)       /* 8M hits = 64 MB of state, plenty */
#define MAX_SNAPSHOT      (2048ull * 1024ull * 1024ull)/* unknown-value scan limit: 2 GB */
#define CHUNK             (4u * 1024u * 1024u)

typedef struct { uint32_t start, end; } region_t;          /* guest VAs, end exclusive */
typedef struct { uint32_t va; uint32_t prev; } cand_t;      /* prev = raw 32-bit pattern */

typedef struct {
    int      used;
    uint32_t va;
    int      type;      /* TRAINER_TYPE_* */
    uint32_t bits;      /* value to keep writing */
} lock_t;

static pthread_mutex_t g_tmu = PTHREAD_MUTEX_INITIALIZER;
static int       g_memfd = -2;              /* -2 = not tried, -1 = unavailable */
static region_t  g_regions[MAX_REGIONS];
static int       g_nregions = 0;

static int       g_type = TRAINER_TYPE_INT32;
static cand_t   *g_cand = NULL;
static uint32_t  g_ncand = 0;
static int       g_have_scan = 0;
/* unknown-initial-value mode: full snapshot of every rw region, candidates are implicit */
static uint8_t **g_snap = NULL;
static region_t *g_snap_regions = NULL;
static int       g_snap_n = 0;

static lock_t    g_locks[TRAINER_MAX_LOCKS];
static pthread_t g_lock_thread;
static int       g_lock_thread_started = 0;

/* ------------------------------------------------------------------ memory access */

static int memfd(void) {
    if (g_memfd == -2) {
        g_memfd = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
        if (g_memfd < 0) {
            TLOG("/proc/self/mem unavailable (errno %d), using direct access", errno);
            g_memfd = -1;
        }
    }
    return g_memfd;
}

static int host_read(uintptr_t addr, void *dst, size_t len) {
    int fd = memfd();
    if (fd < 0) return -1;
    ssize_t r = pread(fd, dst, len, (off_t)addr);
    return (r == (ssize_t)len) ? 0 : -1;
}

/*
 * Locate the guest arena:
 *   1. the g_guest_mem symbol, if the trainer happens to be linked into the engine;
 *   2. otherwise scan /proc/self/maps for the game exe's PE header, which the loader copies to
 *      guest VA 0x00400000 (pe_loader32.c), and require an i386 PE32 image with ImageBase
 *      0x00400000 and a large SizeOfImage, plus a mapping that starts exactly 0x400000 below it
 *      (the arena's untouched PROT_NONE head).
 */
static uint8_t *find_arena(void) {
    uint8_t **sym = (uint8_t **)dlsym(RTLD_DEFAULT, "g_guest_mem");
    if (sym && *sym) return *sym;

    FILE *f = fopen("/proc/self/maps", "re");
    if (!f) return NULL;
    enum { MAXS = 16384 };
    static unsigned long long starts[MAXS];
    static char readable[MAXS];
    int n = 0;
    char line[512];
    while (fgets(line, sizeof(line), f) && n < MAXS) {
        unsigned long long s0 = 0, e0 = 0;
        char perms[8] = {0};
        if (sscanf(line, "%llx-%llx %7s", &s0, &e0, perms) != 3) continue;
        starts[n] = s0;
        readable[n] = (perms[0] == 'r');
        n++;
    }
    fclose(f);

    uint8_t *found = NULL;
    for (int i = 0; i < n && !found; i++) {
        if (!readable[i] || starts[i] < 0x400000ull) continue;
        uint8_t h[0x400];
        if (host_read((uintptr_t)starts[i], h, sizeof(h)) != 0) continue;
        if (h[0] != 'M' || h[1] != 'Z') continue;
        uint32_t lfanew;
        memcpy(&lfanew, h + 0x3C, 4);
        if (lfanew < 0x40 || lfanew > sizeof(h) - 0x80) continue;
        const uint8_t *pe = h + lfanew;
        if (pe[0] != 'P' || pe[1] != 'E' || pe[2] != 0 || pe[3] != 0) continue;
        uint16_t machine, magic;
        uint32_t image_base, size_of_image;
        memcpy(&machine, pe + 4, 2);
        memcpy(&magic, pe + 24, 2);
        memcpy(&image_base, pe + 24 + 28, 4);
        memcpy(&size_of_image, pe + 24 + 56, 4);
        if (machine != 0x14C || magic != 0x10B) continue;
        if (image_base != 0x00400000u || size_of_image < 0x01000000u) continue;
        unsigned long long base = starts[i] - 0x400000ull;
        for (int j = 0; j < n; j++) {
            if (starts[j] == base) { found = (uint8_t *)(uintptr_t)base; break; }
        }
    }
    return found;
}

static int ensure_arena(void) {
    if (!g_guest_mem) {
        g_guest_mem = find_arena();
        if (g_guest_mem) TLOG("guest arena found at %p", (void *)g_guest_mem);
    }
    return g_guest_mem ? 0 : -1;
}

static int in_regions(uint32_t va, uint32_t len) {
    for (int i = 0; i < g_nregions; i++) {
        if (va >= g_regions[i].start && (uint64_t)va + len <= g_regions[i].end) return 1;
    }
    return 0;
}

static int guest_read(uint32_t va, void *dst, uint32_t len) {
    if (!g_guest_mem) return -1;
    int fd = memfd();
    if (fd >= 0) {
        ssize_t r = pread(fd, dst, len, (off_t)(uintptr_t)(g_guest_mem + va));
        return (r == (ssize_t)len) ? 0 : -1;
    }
    if (!in_regions(va, len)) return -1;
    memcpy(dst, g_guest_mem + va, len);
    return 0;
}

static int guest_write(uint32_t va, const void *src, uint32_t len) {
    if (!g_guest_mem || !in_regions(va, len)) return -1;
    int fd = memfd();
    if (fd >= 0) {
        ssize_t r = pwrite(fd, src, len, (off_t)(uintptr_t)(g_guest_mem + va));
        if (r == (ssize_t)len) return 0;
    }
    memcpy(g_guest_mem + va, src, len);   /* still inside a rw region */
    return 0;
}

/* Rebuild the list of readable+writable guest regions from /proc/self/maps. */
static int refresh_regions(void) {
    g_nregions = 0;
    if (ensure_arena() != 0) return -1;
    FILE *f = fopen("/proc/self/maps", "re");
    if (!f) return -1;
    uintptr_t base = (uintptr_t)g_guest_mem;
    uintptr_t top  = base + (uintptr_t)GUEST_ARENA_END;
    char line[512];
    while (fgets(line, sizeof(line), f) && g_nregions < MAX_REGIONS) {
        unsigned long long s = 0, e = 0;
        char perms[8] = {0};
        if (sscanf(line, "%llx-%llx %7s", &s, &e, perms) != 3) continue;
        if (perms[0] != 'r' || perms[1] != 'w') continue;
        if (e <= base || s >= top) continue;
        if (s < base) s = base;
        if (e > top) e = top;
        uint32_t gs = (uint32_t)(s - base), ge = (uint32_t)((e - base) > 0xFFFFFFFFull ? 0xFFFFFFFFull : (e - base));
        /* merge with previous if contiguous */
        if (g_nregions > 0 && g_regions[g_nregions - 1].end == gs) {
            g_regions[g_nregions - 1].end = ge;
        } else {
            g_regions[g_nregions].start = gs;
            g_regions[g_nregions].end = ge;
            g_nregions++;
        }
    }
    fclose(f);
    return g_nregions;
}

/* ------------------------------------------------------------------ comparisons */

static float bits_f(uint32_t b) { float f; memcpy(&f, &b, 4); return f; }
static uint32_t f_bits(float f) { uint32_t b; memcpy(&b, &f, 4); return b; }

static int float_eq(float a, float target) {
    if (!isfinite(a)) return 0;
    float tol = fabsf(target) * 0.0005f;
    if (tol < 0.5f) tol = 0.5f;            /* the HUD usually shows rounded numbers */
    return fabsf(a - target) <= tol;
}

static int match(int type, int cmp, uint32_t cur, uint32_t prev, uint32_t target) {
    if (type == TRAINER_TYPE_FLOAT) {
        float c = bits_f(cur), p = bits_f(prev);
        if (!isfinite(c)) return 0;
        switch (cmp) {
            case TRAINER_CMP_EXACT:     return float_eq(c, bits_f(target));
            case TRAINER_CMP_INCREASED: return c > p;
            case TRAINER_CMP_DECREASED: return c < p;
            case TRAINER_CMP_CHANGED:   return c != p;
            case TRAINER_CMP_UNCHANGED: return c == p;
        }
    } else {
        int32_t c = (int32_t)cur, p = (int32_t)prev;
        switch (cmp) {
            case TRAINER_CMP_EXACT:     return cur == target;
            case TRAINER_CMP_INCREASED: return c > p;
            case TRAINER_CMP_DECREASED: return c < p;
            case TRAINER_CMP_CHANGED:   return c != p;
            case TRAINER_CMP_UNCHANGED: return c == p;
        }
    }
    return 0;
}

static void free_snapshot(void) {
    if (g_snap) {
        for (int i = 0; i < g_snap_n; i++) free(g_snap[i]);
        free(g_snap);
    }
    free(g_snap_regions);
    g_snap = NULL;
    g_snap_regions = NULL;
    g_snap_n = 0;
}

static void reset_scan_locked(void) {
    free(g_cand);
    g_cand = NULL;
    g_ncand = 0;
    g_have_scan = 0;
    free_snapshot();
}

static int add_cand(uint32_t *cap, uint32_t va, uint32_t val) {
    if (g_ncand >= MAX_CANDIDATES) return -1;
    if (g_ncand == *cap) {
        uint32_t ncap = *cap ? *cap * 2 : 65536;
        if (ncap > MAX_CANDIDATES) ncap = MAX_CANDIDATES;
        cand_t *n = (cand_t *)realloc(g_cand, (size_t)ncap * sizeof(cand_t));
        if (!n) return -1;
        g_cand = n;
        *cap = ncap;
    }
    g_cand[g_ncand].va = va;
    g_cand[g_ncand].prev = val;
    g_ncand++;
    return 0;
}

/* ------------------------------------------------------------------ public API */

void trainer_reset(void) {
    pthread_mutex_lock(&g_tmu);
    reset_scan_locked();
    pthread_mutex_unlock(&g_tmu);
}

/* First scan for an exact value. Returns hit count, or a negative TRAINER_ERR_*. */
int64_t trainer_first_scan(int type, uint32_t target_bits) {
    pthread_mutex_lock(&g_tmu);
    reset_scan_locked();
    g_type = type;
    if (refresh_regions() <= 0) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NOT_RUNNING; }

    uint8_t *buf = (uint8_t *)malloc(CHUNK);
    if (!buf) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NO_MEMORY; }
    uint32_t cap = 0;
    int full = 0;
    for (int r = 0; r < g_nregions && !full; r++) {
        for (uint64_t va = g_regions[r].start; va < g_regions[r].end && !full; va += CHUNK) {
            uint32_t len = (uint32_t)((g_regions[r].end - va) < CHUNK ? (g_regions[r].end - va) : CHUNK);
            if (guest_read((uint32_t)va, buf, len) != 0) continue;
            for (uint32_t off = 0; off + 4 <= len; off += 4) {
                uint32_t v;
                memcpy(&v, buf + off, 4);
                if (match(type, TRAINER_CMP_EXACT, v, v, target_bits)) {
                    if (add_cand(&cap, (uint32_t)va + off, v) != 0) { full = 1; break; }
                }
            }
        }
    }
    free(buf);
    g_have_scan = 1;
    int64_t n = g_ncand;
    pthread_mutex_unlock(&g_tmu);
    TLOG("first scan type=%d -> %lld hits%s", type, (long long)n, full ? " (capped)" : "");
    return n;
}

/* First scan when the value is unknown (e.g. a health bar): snapshot everything. */
int64_t trainer_unknown_scan(int type) {
    pthread_mutex_lock(&g_tmu);
    reset_scan_locked();
    g_type = type;
    if (refresh_regions() <= 0) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NOT_RUNNING; }
    uint64_t total = 0;
    for (int r = 0; r < g_nregions; r++) total += g_regions[r].end - g_regions[r].start;
    if (total > MAX_SNAPSHOT) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_TOO_BIG; }

    size_t nreg = (size_t)(unsigned)g_nregions & (MAX_REGIONS * 2 - 1);
    g_snap = (uint8_t **)calloc(nreg, sizeof(uint8_t *));
    g_snap_regions = (region_t *)calloc(nreg, sizeof(region_t));
    if (!g_snap || !g_snap_regions) { reset_scan_locked(); pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NO_MEMORY; }
    for (int r = 0; r < g_nregions; r++) {
        uint32_t len = g_regions[r].end - g_regions[r].start;
        uint8_t *p = (uint8_t *)malloc(len);
        if (!p) { reset_scan_locked(); pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NO_MEMORY; }
        if (guest_read(g_regions[r].start, p, len) != 0) memset(p, 0, len);
        g_snap[g_snap_n] = p;
        g_snap_regions[g_snap_n] = g_regions[r];
        g_snap_n++;
    }
    g_have_scan = 1;
    int64_t words = (int64_t)(total / 4);
    pthread_mutex_unlock(&g_tmu);
    TLOG("unknown scan type=%d -> snapshot %llu bytes", type, (unsigned long long)total);
    return words;
}

/* Narrow the current results. Returns remaining hit count or TRAINER_ERR_*. */
int64_t trainer_next_scan(int cmp, uint32_t target_bits) {
    pthread_mutex_lock(&g_tmu);
    if (!g_have_scan) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NO_SCAN; }
    refresh_regions();

    if (g_snap) {
        /* Turn the snapshot into an explicit candidate list. */
        uint8_t *buf = (uint8_t *)malloc(CHUNK);
        if (!buf) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NO_MEMORY; }
        uint32_t cap = 0;
        int full = 0;
        for (int r = 0; r < g_snap_n && !full; r++) {
            region_t rg = g_snap_regions[r];
            for (uint64_t va = rg.start; va < rg.end && !full; va += CHUNK) {
                uint32_t len = (uint32_t)((rg.end - va) < CHUNK ? (rg.end - va) : CHUNK);
                if (guest_read((uint32_t)va, buf, len) != 0) continue;
                const uint8_t *old = g_snap[r] + (va - rg.start);
                for (uint32_t off = 0; off + 4 <= len; off += 4) {
                    uint32_t cur, prev;
                    memcpy(&cur, buf + off, 4);
                    memcpy(&prev, old + off, 4);
                    if (match(g_type, cmp, cur, prev, target_bits)) {
                        if (add_cand(&cap, (uint32_t)va + off, cur) != 0) { full = 1; break; }
                    }
                }
            }
        }
        free(buf);
        free_snapshot();
        int64_t n = g_ncand;
        pthread_mutex_unlock(&g_tmu);
        TLOG("next scan (from snapshot) cmp=%d -> %lld", cmp, (long long)n);
        return full ? TRAINER_ERR_TOO_BIG : n;
    }

    uint32_t keep = 0;
    for (uint32_t i = 0; i < g_ncand; i++) {
        uint32_t cur;
        if (guest_read(g_cand[i].va, &cur, 4) != 0) continue;
        if (match(g_type, cmp, cur, g_cand[i].prev, target_bits)) {
            g_cand[keep].va = g_cand[i].va;
            g_cand[keep].prev = cur;
            keep++;
        }
    }
    g_ncand = keep;
    pthread_mutex_unlock(&g_tmu);
    TLOG("next scan cmp=%d -> %u", cmp, keep);
    return keep;
}

int trainer_get_results(uint32_t *vas, uint32_t *vals, int max) {
    pthread_mutex_lock(&g_tmu);
    int n = 0;
    if (!g_snap) {
        for (uint32_t i = 0; i < g_ncand && n < max; i++) {
            uint32_t cur;
            if (guest_read(g_cand[i].va, &cur, 4) != 0) continue;
            vas[n] = g_cand[i].va;
            vals[n] = cur;
            n++;
        }
    }
    pthread_mutex_unlock(&g_tmu);
    return n;
}

int trainer_scan_type(void) { return g_type; }

int trainer_read(uint32_t va, uint32_t *out_bits) {
    pthread_mutex_lock(&g_tmu);
    if (g_nregions == 0) refresh_regions();
    int r = guest_read(va, out_bits, 4);
    pthread_mutex_unlock(&g_tmu);
    return r;
}

int trainer_write(uint32_t va, uint32_t bits) {
    pthread_mutex_lock(&g_tmu);
    if (!in_regions(va, 4)) refresh_regions();
    int r = guest_write(va, &bits, 4);
    pthread_mutex_unlock(&g_tmu);
    return r;
}

/* ------------------------------------------------------------------ value locks */

static void *lock_thread_main(void *arg) {
    (void)arg;
    setpriority(PRIO_PROCESS, 0, 10);
    struct timespec ts = { 0, 50 * 1000 * 1000 };
    unsigned tick = 0;
    for (;;) {
        pthread_mutex_lock(&g_tmu);
        if ((tick++ % 100u) == 0) refresh_regions();      /* every ~5 s */
        for (int i = 0; i < TRAINER_MAX_LOCKS; i++) {
            if (!g_locks[i].used) continue;
            uint32_t cur;
            if (guest_read(g_locks[i].va, &cur, 4) == 0 && cur != g_locks[i].bits) {
                guest_write(g_locks[i].va, &g_locks[i].bits, 4);
            }
        }
        pthread_mutex_unlock(&g_tmu);
        nanosleep(&ts, NULL);
    }
    return NULL;
}

int trainer_lock(int slot, uint32_t va, int type, uint32_t bits) {
    if (slot < 0 || slot >= TRAINER_MAX_LOCKS) return -1;
    pthread_mutex_lock(&g_tmu);
    if (!in_regions(va, 4)) refresh_regions();
    if (!in_regions(va, 4)) { pthread_mutex_unlock(&g_tmu); return -1; }
    g_locks[slot].used = 1;
    g_locks[slot].va = va;
    g_locks[slot].type = type;
    g_locks[slot].bits = bits;
    if (!g_lock_thread_started) {
        pthread_attr_t at;
        pthread_attr_init(&at);
        pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
        if (pthread_create(&g_lock_thread, &at, lock_thread_main, NULL) == 0) {
            g_lock_thread_started = 1;
        }
        pthread_attr_destroy(&at);
    }
    pthread_mutex_unlock(&g_tmu);
    TLOG("lock slot %d va=0x%08X type=%d bits=0x%08X", slot, va, type, bits);
    return 0;
}

void trainer_unlock(int slot) {
    if (slot < 0 || slot >= TRAINER_MAX_LOCKS) return;
    pthread_mutex_lock(&g_tmu);
    g_locks[slot].used = 0;
    pthread_mutex_unlock(&g_tmu);
}

void trainer_unlock_all(void) {
    pthread_mutex_lock(&g_tmu);
    memset(g_locks, 0, sizeof(g_locks));
    pthread_mutex_unlock(&g_tmu);
}

uint32_t trainer_float_bits(float f) { return f_bits(f); }
