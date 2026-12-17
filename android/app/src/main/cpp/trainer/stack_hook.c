/*
 * Dmc.Hellgate: bigger host stacks for game threads.
 *
 * A REDMAGIC Astra crash report showed a game thread ("g01F0C1D0") dying with SIGSEGV
 * because its host stack ran out ("stack pointer is not in a rw map; likely due to stack
 * overflow"). The prebuilt engine (libDmCRecomp.so) asks for 8 MB per game thread. This file
 * redirects the engine's import of pthread_attr_setstacksize (its GOT slot) to a wrapper that
 * raises every request of 4 MB or more to 1 GB. Stacks are reserved lazily (bionic maps them
 * MAP_NORESERVE), so the cost is address space; RAM is used only as deep as a thread goes.
 * Nothing else in the engine is touched.
 *
 * Root cause (found from a tablet crash report + the game exe): in the v0.7.11 "hot_fast"
 * TUs, loop back-edges to split targets are lowered as ordinary calls (the _fast caller copies
 * its HotRegs back after the call, so the call cannot become a tail call). Example: the
 * element loop of operator<<(FArchive&, TArray<WORD>&) at guest 0x00547167..0x0054724B
 * recurses once per array element (688 bytes of host stack each), so loading a large index
 * buffer needs hundreds of MB of host stack. 1 GB covers ~1.5 million elements.
 *
 * Runs from JNI_OnLoad of libhellgate_trainer.so, which Java loads right after the engine and
 * before the engine starts any game thread.
 */
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <link.h>
#include <pthread.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>
#include <fcntl.h>
#include <stdarg.h>
#include <stdio.h>

#define SLOG(...) __android_log_print(ANDROID_LOG_INFO, "HellgateStack", __VA_ARGS__)

#define BIG_THRESHOLD (4u * 1024u * 1024u)
#define BIG_STACK     ((size_t)1024u * 1024u * 1024u)

static int (*real_setstacksize)(pthread_attr_t *, size_t) = NULL;
static volatile unsigned g_raised = 0;

static int hg_setstacksize(pthread_attr_t *attr, size_t size) {
    if (size >= BIG_THRESHOLD && size < BIG_STACK) {
        size = BIG_STACK;
        g_raised++;
    }
    return real_setstacksize(attr, size);
}

/* ------------------------------------------------------------------ engine log capture
 * The engine reports fatal problems (e.g. "[HLE_UNBOUND] Sentinel 0x...") only through
 * __android_log_print. Its import is redirected here so every line is also appended to a file
 * that the next start's crash report can show (apps cannot rely on reading logcat). */
static int g_log_fd = -1;
static pthread_mutex_t g_log_mu = PTHREAD_MUTEX_INITIALIZER;
#define LOG_FILE_MAX (4L * 1024L * 1024L)

void hellgate_set_engine_log(const char *path) {
    pthread_mutex_lock(&g_log_mu);
    if (g_log_fd >= 0) close(g_log_fd);
    g_log_fd = open(path, O_WRONLY | O_CREAT | O_TRUNC | O_APPEND | O_CLOEXEC, 0600);
    pthread_mutex_unlock(&g_log_mu);
}

static int hg_log_print(int prio, const char *tag, const char *fmt, ...) {
    char line[1200];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof(line), fmt ? fmt : "", ap);
    va_end(ap);
    if (g_log_fd >= 0) {
        static const char P[] = "??VDIWEF";
        char out[1300];
        int n = snprintf(out, sizeof(out), "%c/%s: %s", P[(prio >= 0 && prio < 8) ? prio : 0],
                         tag ? tag : "", line);
        if (n > 0) {
            if (n >= (int)sizeof(out)) n = (int)sizeof(out) - 1;
            if (out[n - 1] != '\n' && n < (int)sizeof(out) - 1) out[n++] = '\n';
            pthread_mutex_lock(&g_log_mu);
            if (lseek(g_log_fd, 0, SEEK_END) > LOG_FILE_MAX) {
                if (ftruncate(g_log_fd, 0) == 0) { /* keep only recent lines */ }
            }
            ssize_t w = write(g_log_fd, out, (size_t)n);
            (void)w;
            pthread_mutex_unlock(&g_log_mu);
        }
    }
    return __android_log_write(prio, tag, line);
}

typedef struct {
    const char *lib_suffix;
    const char *symbol;
    void       *replacement;
    void      **original_out;
    int         patched;
} hook_req_t;

static uintptr_t fix_ptr(uintptr_t v, uintptr_t base) {
    /* glibc relocates d_ptr in memory, bionic leaves it as a file offset */
    return (v < base) ? v + base : v;
}

static int patch_slot(void **slot, void *value) {
    long ps = sysconf(_SC_PAGESIZE);
    if (ps <= 0) ps = 4096;
    uintptr_t page = (uintptr_t)slot & ~((uintptr_t)ps - 1);
    if (mprotect((void *)page, (size_t)ps, PROT_READ | PROT_WRITE) != 0) return -1;
    *slot = value;
    __builtin___clear_cache((char *)slot, (char *)slot + sizeof(void *));
    mprotect((void *)page, (size_t)ps, PROT_READ);   /* back to RELRO read-only */
    return 0;
}

static int phdr_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    hook_req_t *req = (hook_req_t *)data;
    if (!info->dlpi_name) return 0;
    size_t nl = strlen(info->dlpi_name), sl = strlen(req->lib_suffix);
    if (nl < sl || strcmp(info->dlpi_name + nl - sl, req->lib_suffix) != 0) return 0;

    uintptr_t base = (uintptr_t)info->dlpi_addr;
    const ElfW(Dyn) *dyn = NULL;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC) {
            dyn = (const ElfW(Dyn) *)(base + info->dlpi_phdr[i].p_vaddr);
            break;
        }
    }
    if (!dyn) return 0;

    const ElfW(Sym) *symtab = NULL;
    const char *strtab = NULL;
    uintptr_t jmprel = 0, rela = 0;
    size_t jmprelsz = 0, relasz = 0;
    for (const ElfW(Dyn) *d = dyn; d->d_tag != DT_NULL; d++) {
        switch (d->d_tag) {
            case DT_SYMTAB:   symtab = (const ElfW(Sym) *)fix_ptr(d->d_un.d_ptr, base); break;
            case DT_STRTAB:   strtab = (const char *)fix_ptr(d->d_un.d_ptr, base); break;
            case DT_JMPREL:   jmprel = fix_ptr(d->d_un.d_ptr, base); break;
            case DT_PLTRELSZ: jmprelsz = d->d_un.d_val; break;
            case DT_RELA:     rela = fix_ptr(d->d_un.d_ptr, base); break;
            case DT_RELASZ:   relasz = d->d_un.d_val; break;
            default: break;
        }
    }
    if (!symtab || !strtab) return 0;

    const struct { uintptr_t p; size_t n; } tables[2] = { { jmprel, jmprelsz }, { rela, relasz } };
    for (int t = 0; t < 2; t++) {
        if (!tables[t].p) continue;
        const ElfW(Rela) *r = (const ElfW(Rela) *)tables[t].p;
        size_t count = tables[t].n / sizeof(ElfW(Rela));
        for (size_t k = 0; k < count; k++) {
            unsigned type = (unsigned)ELF64_R_TYPE(r[k].r_info);
            if (type != R_AARCH64_JUMP_SLOT && type != R_AARCH64_GLOB_DAT
#ifdef R_X86_64_JUMP_SLOT
                && type != R_X86_64_JUMP_SLOT && type != R_X86_64_GLOB_DAT
#endif
                ) continue;
            const char *name = strtab + symtab[ELF64_R_SYM(r[k].r_info)].st_name;
            if (strcmp(name, req->symbol) != 0) continue;
            void **slot = (void **)(base + r[k].r_offset);
            if (*req->original_out == NULL) *req->original_out = *slot;
            if (patch_slot(slot, req->replacement) == 0) req->patched++;
        }
    }
    return req->patched ? 1 : 0;
}

/* Returns the number of patched slots (0 if the engine library or the import was not found). */
int hellgate_install_stack_hook(const char *engine_lib_suffix) {
    hook_req_t req = { engine_lib_suffix, "pthread_attr_setstacksize",
                       (void *)hg_setstacksize, (void **)&real_setstacksize, 0 };
    if (!real_setstacksize) {
        /* fallback target if the slot still pointed at a lazy-binding stub */
        void *libc = dlsym(RTLD_DEFAULT, "pthread_attr_setstacksize");
        dl_iterate_phdr(phdr_cb, &req);
        if (req.patched && real_setstacksize == NULL) real_setstacksize = libc;
        if (req.patched && real_setstacksize == (void *)hg_setstacksize) real_setstacksize = libc;
    }
    SLOG("stack hook: %d slot(s) patched in %s (game threads >= 4 MB -> 1 GB)",
         req.patched, engine_lib_suffix);
    return req.patched;
}

unsigned hellgate_stack_raised_count(void) { return g_raised; }

static void *g_real_log_print = NULL;

int hellgate_install_log_hook(const char *engine_lib_suffix) {
    hook_req_t req = { engine_lib_suffix, "__android_log_print", (void *)hg_log_print, &g_real_log_print, 0 };
    dl_iterate_phdr(phdr_cb, &req);
    SLOG("log hook: %d slot(s) patched", req.patched);
    return req.patched;
}
