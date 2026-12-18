/*
 * Dmc.Hellgate trainer: in-process memory search + value lock for the 32-bit guest arena.
 *
 * The game runs inside one contiguous guest arena (g_guest_mem, VAs 0x00000000..0xBFFFFFFF).
 * Nothing here knows game-specific addresses. The player finds a value (red orbs, health, ...)
 * with a classic "first scan / next scan" search, then sets it once or locks (freezes) it.
 *
 * Safety:
 *   - Only regions that /proc/self/maps reports as readable+writable inside the arena are touched.
 *   - Reads and writes go through /proc/self/mem, or process_vm_readv/writev on our own pid
 *     where the device blocks that file. Both return an error instead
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
#include <sys/mman.h>
#include <sys/resource.h>
#include <sys/syscall.h>
#include <sys/uio.h>
#include <time.h>
#include <unistd.h>

#define TLOG(...) __android_log_print(ANDROID_LOG_INFO, "HellgateTrainer", __VA_ARGS__)

/* Base of the 3 GB guest arena. Found at runtime (see find_arena) so this library does not
 * need to be linked into libDmCRecomp.so. */
static uint8_t *g_guest_mem = NULL;

#define GUEST_ARENA_END   0xC0000000ull
#define MAX_REGIONS       4096
#define MAX_CANDIDATES    (40u * 1024u * 1024u)      /* 40M hits = 320 MB of state at most */
#define MAX_SNAPSHOT      (2048ull * 1024ull * 1024ull)/* unknown-value scan limit: 2 GB */
#define CHUNK             (4u * 1024u * 1024u)

typedef struct { uint32_t start, end; } region_t;          /* guest VAs, end exclusive */
typedef struct { uint32_t va; uint32_t prev; } cand_t;      /* prev = raw 32-bit pattern;
                                                               va bit 0 = float (AUTO scans) */
#define CAND_VA(c)    ((c).va & ~3u)
#define CAND_FLOAT(c) (((c).va & 1u) != 0)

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

static int g_memfd_errno = 0;
static int g_vm_ok = -2;                    /* process_vm_readv on ourselves: -2 untried, 0 no, 1 yes */
static int g_vm_errno = 0;

static int memfd(void) {
#ifdef HG_TEST_NO_MEMFD
    if (g_memfd == -2) { g_memfd = -1; g_memfd_errno = EACCES; }
#endif
    if (g_memfd == -2) {
        g_memfd = open("/proc/self/mem", O_RDWR | O_CLOEXEC);
        if (g_memfd < 0) {
            g_memfd_errno = errno;
            TLOG("/proc/self/mem unavailable (errno %d), trying process_vm_readv", errno);
            g_memfd = -1;
        }
    }
    return g_memfd;
}

/* Some devices refuse /proc/self/mem to apps. process_vm_readv/writev on our own pid does
 * the same job (returns EFAULT instead of crashing on an unmapped page). */
static ssize_t vm_rw(int write, uintptr_t addr, void *buf, size_t len) {
    struct iovec local = { buf, len }, remote = { (void *)addr, len };
    long r = write ? syscall(__NR_process_vm_writev, getpid(), &local, 1UL, &remote, 1UL, 0UL)
                   : syscall(__NR_process_vm_readv,  getpid(), &local, 1UL, &remote, 1UL, 0UL);
    return (ssize_t)r;
}

static int vm_available(void) {
#ifdef HG_TEST_NO_VM
    if (g_vm_ok == -2) { g_vm_ok = 0; g_vm_errno = ENOSYS; }
#endif
    if (g_vm_ok == -2) {
        uint32_t probe = 0x48474154u, out = 0;
        ssize_t r = vm_rw(0, (uintptr_t)&probe, &out, 4);
        if (r == 4 && out == probe) {
            g_vm_ok = 1;
        } else {
            g_vm_ok = 0;
            g_vm_errno = errno;
            TLOG("process_vm_readv unavailable (errno %d), using direct access", errno);
        }
    }
    return g_vm_ok;
}

/* Readable anonymous host ranges from the last maps walk, for the direct-access fallback. */
#define MAX_RANGES 16384
typedef struct { uintptr_t s, e; char w; } hrange_t;
static hrange_t g_hr[MAX_RANGES];
static int      g_nhr = 0;

static int host_range_ok(uintptr_t a, size_t len, int need_write) {
    int lo = 0, hi = g_nhr - 1, i = -1;
    while (lo <= hi) {
        int m = (lo + hi) / 2;
        if (a < g_hr[m].s) hi = m - 1;
        else if (a >= g_hr[m].e) lo = m + 1;
        else { i = m; break; }
    }
    if (i < 0) return 0;
    uintptr_t end = a + len;
    for (;;) {
        if (need_write && !g_hr[i].w) return 0;
        if (end <= g_hr[i].e) return 1;
        if (i + 1 >= g_nhr || g_hr[i + 1].s != g_hr[i].e) return 0;
        i++;
    }
}

static int host_read(uintptr_t addr, void *dst, size_t len) {
    int fd = memfd();
    if (fd >= 0) {
        ssize_t r = pread(fd, dst, len, (off_t)addr);
        if (r == (ssize_t)len) return 0;
    }
    if (vm_available()) {
        return (vm_rw(0, addr, dst, len) == (ssize_t)len) ? 0 : -1;
    }
    if (!host_range_ok(addr, len, 0)) return -1;
    memcpy(dst, (const void *)addr, len);
    return 0;
}

static int host_write(uintptr_t addr, const void *src, size_t len) {
    int fd = memfd();
    if (fd >= 0) {
        ssize_t r = pwrite(fd, src, len, (off_t)addr);
        if (r == (ssize_t)len) return 0;
    }
    if (vm_available()) {
        return (vm_rw(1, addr, (void *)src, len) == (ssize_t)len) ? 0 : -1;
    }
    if (!host_range_ok(addr, len, 1)) return -1;
    memcpy((void *)addr, src, len);
    return 0;
}

/* Walk /proc/self/maps, remember readable anonymous ranges (sorted, as the kernel lists them). */
static void load_host_ranges(void) {
    FILE *f = fopen("/proc/self/maps", "re");
    g_nhr = 0;
    if (!f) return;
    char line[512];
    while (fgets(line, sizeof(line), f) && g_nhr < MAX_RANGES) {
        unsigned long long s0 = 0, e0 = 0, off = 0;
        char perms[8] = {0}, dev[16] = {0};
        unsigned long ino = 0;
        int pathpos = 0;
        if (sscanf(line, "%llx-%llx %7s %llx %15s %lu %n", &s0, &e0, perms, &off, dev, &ino, &pathpos) < 6) continue;
        if (perms[0] != 'r') continue;
        const char *path = pathpos > 0 ? line + pathpos : "";
        int anon = (ino == 0) && (path[0] == '\n' || path[0] == 0 || strncmp(path, "[anon:", 6) == 0);
        if (!anon) continue;
        g_hr[g_nhr].s = (uintptr_t)s0;
        g_hr[g_nhr].e = (uintptr_t)e0;
        g_hr[g_nhr].w = (perms[1] == 'w');
        g_nhr++;
    }
    fclose(f);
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
    load_host_ranges();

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
        /* The arena's PROT_NONE head can be merged by the kernel with a neighbouring
         * reservation, so no maps line has to start at the base. Confirm instead that the
         * exe's .data (GNames/GObjObjects live there) is readable at base + 0x02B0DC18. */
        unsigned long long base = starts[i] - 0x400000ull;
        uint32_t probe;
        if (host_read((uintptr_t)(base + 0x02B0DC18ull), &probe, 4) == 0) {
            found = (uint8_t *)(uintptr_t)base;
        }
    }
    return found;
}

/* Parts of the game exe that never hold player values: the PE headers and every section the
 * exe does not mark writable (code, constants). Words there never change, so unknown-value
 * searches used to end on them (e.g. MZ header fields at 0x00400004). They are cut out of the
 * search regions, and nothing can be written to them. */
#define MAX_EXCL 64
static region_t g_excl[MAX_EXCL];
static int      g_nexcl = 0;

static void load_exe_exclusions(void) {
    g_nexcl = 0;
    uint8_t h[0x1000];
    if (host_read((uintptr_t)(g_guest_mem + 0x400000u), h, sizeof(h)) != 0) return;
    uint32_t lf;
    memcpy(&lf, h + 0x3C, 4);
    if (lf < 0x40 || lf > 0x800) return;
    const uint8_t *pe = h + lf;
    uint16_t nsec, optsz;
    uint32_t size_of_headers;
    memcpy(&nsec, pe + 6, 2);
    memcpy(&optsz, pe + 20, 2);
    memcpy(&size_of_headers, pe + 24 + 60, 4);
    if (size_of_headers < 0x200 || size_of_headers > 0x10000) size_of_headers = 0x1000;
    g_excl[g_nexcl].start = 0x400000u;
    g_excl[g_nexcl].end = 0x400000u + ((size_of_headers + 0xFFFu) & ~0xFFFu);
    g_nexcl++;
    /* The whole exe image: player values live in engine objects on the heap, while the exe's
     * own globals are engine switches (editor mode, flags…). Writing one of those by mistake
     * from a search result is how a game ends up in pruned editor code and aborts. */
    uint32_t size_of_image;
    memcpy(&size_of_image, pe + 24 + 56, 4);
    if (size_of_image >= 0x1000 && size_of_image < 0x10000000u) {
        g_excl[g_nexcl].start = 0x400000u;
        g_excl[g_nexcl].end = 0x400000u + ((size_of_image + 0xFFFu) & ~0xFFFu);
        g_nexcl++;
    }
    const uint8_t *sec = pe + 24 + optsz;
    for (int i = 0; i < nsec && g_nexcl < MAX_EXCL; i++, sec += 40) {
        if (sec + 40 > h + sizeof(h)) break;
        uint32_t vsize, vaddr, ch;
        memcpy(&vsize, sec + 8, 4);
        memcpy(&vaddr, sec + 12, 4);
        memcpy(&ch, sec + 36, 4);
        if (ch & 0x80000000u) continue;                /* IMAGE_SCN_MEM_WRITE: keep */
        if (vsize == 0 || vaddr == 0) continue;
        g_excl[g_nexcl].start = 0x400000u + vaddr;
        g_excl[g_nexcl].end = 0x400000u + ((vaddr + vsize + 0xFFFu) & ~0xFFFu);
        g_nexcl++;
    }
    TLOG("exe: %d ranges excluded from search", g_nexcl);
}

/* Remove [xs, xe) from the region list. */
static void cut_regions(uint32_t xs, uint32_t xe) {
    for (int i = 0; i < g_nregions; i++) {
        region_t r = g_regions[i];
        if (xe <= r.start || xs >= r.end) continue;
        if (xs <= r.start && xe >= r.end) {                     /* fully covered: drop */
            memmove(&g_regions[i], &g_regions[i + 1], (size_t)(g_nregions - i - 1) * sizeof(region_t));
            g_nregions--;
            i--;
        } else if (xs > r.start && xe < r.end) {                 /* hole in the middle: split */
            if (g_nregions >= MAX_REGIONS) { g_regions[i].end = xs; continue; }
            memmove(&g_regions[i + 2], &g_regions[i + 1], (size_t)(g_nregions - i - 1) * sizeof(region_t));
            g_regions[i].end = xs;
            g_regions[i + 1].start = xe;
            g_regions[i + 1].end = r.end;
            g_nregions++;
            i++;
        } else if (xs <= r.start) {
            g_regions[i].start = xe;
        } else {
            g_regions[i].end = xs;
        }
    }
}

static int ensure_arena(void) {
    if (!g_guest_mem) {
        g_guest_mem = find_arena();
        if (g_guest_mem) {
            TLOG("guest arena found at %p", (void *)g_guest_mem);
            load_exe_exclusions();
        }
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
    uintptr_t h = (uintptr_t)(g_guest_mem + va);
    if (memfd() < 0 && !vm_available() && !host_range_ok(h, len, 0)) {
        /* direct-access fallback: memory may have been mapped since the last maps walk.
         * Reads are not limited to the search regions (exe globals are readable). */
        static struct timespec last;
        struct timespec now;
        clock_gettime(CLOCK_MONOTONIC, &now);
        long ms = (now.tv_sec - last.tv_sec) * 1000L + (now.tv_nsec - last.tv_nsec) / 1000000L;
        if (ms < 500) return -1;
        last = now;
        load_host_ranges();
        if (!host_range_ok(h, len, 0)) return -1;
    }
    return host_read(h, dst, len);
}

static int guest_write(uint32_t va, const void *src, uint32_t len) {
    if (!g_guest_mem || !in_regions(va, len)) return -1;
    return host_write((uintptr_t)(g_guest_mem + va), src, len);
}

/* Rebuild the list of readable+writable guest regions from /proc/self/maps. */
static int refresh_regions(void) {
    g_nregions = 0;
    if (ensure_arena() != 0) return -1;
    if (memfd() < 0 && !vm_available()) load_host_ranges();   /* keep the direct fallback fresh */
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
    if (g_nexcl == 0) load_exe_exclusions();   /* header may not have been readable yet */
    for (int i = 0; i < g_nexcl; i++) cut_regions(g_excl[i].start, g_excl[i].end);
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

/* AUTO (unknown) scans keep only words that look like a game counter:
 * an int in 1..1,000,000 or a finite float in 1..1,000,000. Returns 0 (skip), 1 (int), 2 (float). */
static int plausible_kind(uint32_t bits) {
    int32_t i = (int32_t)bits;
    if (i >= 1 && i <= 1000000) return 1;
    float f = bits_f(bits);
    if (isfinite(f) && f >= 1.0f && f <= 1000000.0f) return 2;
    return 0;
}

static int match_cand(const cand_t *c, int cmp, uint32_t cur, uint32_t target_bits) {
    if (g_type != TRAINER_TYPE_AUTO) return match(g_type, cmp, cur, c->prev, target_bits);
    if (CAND_FLOAT(*c)) {
        if (cmp == TRAINER_CMP_EXACT) return float_eq(bits_f(cur), bits_f(target_bits));
        return match(TRAINER_TYPE_FLOAT, cmp, cur, c->prev, target_bits);
    }
    if (cmp == TRAINER_CMP_EXACT) {
        float t = bits_f(target_bits);   /* Java sends the typed value as a float in AUTO mode */
        return (int32_t)cur == (int32_t)lrintf(t);
    }
    return match(TRAINER_TYPE_INT32, cmp, cur, c->prev, target_bits);
}

/*
 * Visits every resident 4-byte word of the rw guest regions. Pages the game never touched
 * (or that are swapped out) are skipped with mincore(), so a scan neither reads gigabytes of
 * empty heap nor faults it in. Returns -1 if the callback asked to stop (list full).
 */
typedef int (*word_cb)(uint32_t va, uint32_t bits, void *ud);
static int scan_resident(word_cb cb, void *ud) {
    long ps = sysconf(_SC_PAGESIZE);
    if (ps <= 0) ps = 4096;
    uint8_t *buf = (uint8_t *)malloc(CHUNK);
    unsigned char *vec = (unsigned char *)malloc(CHUNK / 4096 + 2);
    if (!buf || !vec) { free(buf); free(vec); return -2; }
    int stop = 0;
    for (int r = 0; r < g_nregions && !stop; r++) {
        for (uint64_t va = g_regions[r].start; va < g_regions[r].end && !stop; va += CHUNK) {
            uint32_t len = (uint32_t)((g_regions[r].end - va) < CHUNK ? (g_regions[r].end - va) : CHUNK);
            uint8_t *host = g_guest_mem + va;
            size_t npages = (len + (size_t)ps - 1) / (size_t)ps;
            int have_vec = (mincore(host, len, vec) == 0);
            for (size_t pg = 0; pg < npages && !stop; ) {
                if (have_vec && !(vec[pg] & 1)) { pg++; continue; }
                size_t run = pg;                      /* coalesce resident pages */
                while (run < npages && (!have_vec || (vec[run] & 1))) run++;
                uint32_t off0 = (uint32_t)(pg * (size_t)ps);
                uint32_t rlen = (uint32_t)((run - pg) * (size_t)ps);
                if (off0 + rlen > len) rlen = len - off0;
                if (guest_read((uint32_t)va + off0, buf, rlen) == 0) {
                    for (uint32_t o = 0; o + 4 <= rlen; o += 4) {
                        uint32_t w;
                        memcpy(&w, buf + o, 4);
                        if (cb((uint32_t)va + off0 + o, w, ud) != 0) { stop = 1; break; }
                    }
                }
                pg = run;
            }
        }
    }
    free(buf);
    free(vec);
    return stop ? -1 : 0;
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

struct exact_ud { int type; uint32_t target; uint32_t cap; };
static int exact_cb(uint32_t va, uint32_t bits, void *p) {
    struct exact_ud *u = (struct exact_ud *)p;
    if (!match(u->type, TRAINER_CMP_EXACT, bits, bits, u->target)) return 0;
    return add_cand(&u->cap, va, bits) != 0;
}

struct auto_ud { uint32_t cap; };
static int auto_cb(uint32_t va, uint32_t bits, void *p) {
    struct auto_ud *u = (struct auto_ud *)p;
    int k = plausible_kind(bits);
    if (!k) return 0;
    return add_cand(&u->cap, va | (k == 2 ? 1u : 0u), bits) != 0;
}

/* First scan for an exact value. Returns hit count, or a negative TRAINER_ERR_*. */
int64_t trainer_first_scan(int type, uint32_t target_bits) {
    pthread_mutex_lock(&g_tmu);
    reset_scan_locked();
    g_type = type;
    if (refresh_regions() <= 0) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NOT_RUNNING; }

    struct exact_ud u = { type, target_bits, 0 };
    int rc = scan_resident(exact_cb, &u);
    if (rc == -2) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NO_MEMORY; }
    int full = (rc == -1);
    g_have_scan = 1;
    int64_t n = g_ncand;
    pthread_mutex_unlock(&g_tmu);
    TLOG("first scan type=%d -> %lld hits%s", type, (long long)n, full ? " (capped)" : "");
    return n;
}

/* First scan when the value is unknown (health bar, Devil Trigger gauge): keep every word that
 * looks like a counter, as an int or a float (TRAINER_TYPE_AUTO). No full-memory snapshot. */
int64_t trainer_unknown_scan(int type) {
    (void)type;
    pthread_mutex_lock(&g_tmu);
    reset_scan_locked();
    g_type = TRAINER_TYPE_AUTO;
    if (refresh_regions() <= 0) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NOT_RUNNING; }
    struct auto_ud u = { 0 };
    int rc = scan_resident(auto_cb, &u);
    if (rc == -2) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NO_MEMORY; }
    g_have_scan = 1;
    int64_t n = g_ncand;
    pthread_mutex_unlock(&g_tmu);
    TLOG("auto scan -> %lld candidates%s", (long long)n, rc == -1 ? " (capped)" : "");
    return rc == -1 ? TRAINER_ERR_TOO_BIG : n;
}

/* Narrow the current results. Returns remaining hit count or TRAINER_ERR_*. */
int64_t trainer_next_scan(int cmp, uint32_t target_bits) {
    pthread_mutex_lock(&g_tmu);
    if (!g_have_scan) { pthread_mutex_unlock(&g_tmu); return TRAINER_ERR_NO_SCAN; }
    refresh_regions();

    uint32_t keep = 0;
    for (uint32_t i = 0; i < g_ncand; i++) {
        uint32_t cur;
        if (guest_read(CAND_VA(g_cand[i]), &cur, 4) != 0) continue;
        if (match_cand(&g_cand[i], cmp, cur, target_bits)) {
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
    for (uint32_t i = 0; i < g_ncand && n < max; i++) {
        uint32_t cur;
        if (guest_read(CAND_VA(g_cand[i]), &cur, 4) != 0) continue;
        vas[n] = g_cand[i].va;     /* bit 0 set = float (AUTO scans) */
        vals[n] = cur;
        n++;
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

/* ------------------------------------------------------------------ shared with ue3.c */
int tr_read(uint32_t va, void *dst, uint32_t len) {
    pthread_mutex_lock(&g_tmu);
    if (g_nregions == 0) refresh_regions();
    int r = guest_read(va, dst, len);
    pthread_mutex_unlock(&g_tmu);
    return r;
}

int tr_write(uint32_t va, const void *src, uint32_t len) {
    pthread_mutex_lock(&g_tmu);
    if (!in_regions(va, len)) refresh_regions();
    int r = guest_write(va, src, len);
    pthread_mutex_unlock(&g_tmu);
    return r;
}

/* One-line diagnostics for reports: arena base and readable guest regions. */
const char *trainer_arena_info(void) {
    static char b[160];
    pthread_mutex_lock(&g_tmu);
    refresh_regions();
    vm_available();
    snprintf(b, sizeof(b), "arena=%p regions=%d memfd=%d/%d vm=%d/%d anon=%d excl=%d",
             (void *)g_guest_mem, g_nregions, g_memfd, g_memfd_errno, g_vm_ok, g_vm_errno, g_nhr, g_nexcl);
    pthread_mutex_unlock(&g_tmu);
    return b;
}
