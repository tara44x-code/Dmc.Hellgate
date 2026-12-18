/*
 * Dmc.Hellgate: small runtime switches inside the prebuilt libDmCRecomp.so.
 *
 * "Skip intro movies" makes the engine's Bink layer refuse every movie opened from memory
 * (bink_ffmpeg_hle.c: BINKFROMMEMORY + g_bink_skip_startup_logos). That also blanks the
 * move-preview movies of the Upgrades / shop screen (orange box). After the intro logos
 * have passed, the flag is cleared again so those menu movies play.
 *
 * The flag has no exported symbol, so its address is taken from the disassembly of the one
 * engine build this APK ships (BuildId below). Any other build is left untouched.
 */
#include <android/log.h>
#include <link.h>
#include <stdint.h>
#include <string.h>

#define PLOG(...) __android_log_print(ANDROID_LOG_INFO, "HellgatePatch", __VA_ARGS__)

static const uint8_t k_build_id[20] = {
    0x21, 0x43, 0x3a, 0x7f, 0x1c, 0xdd, 0xfb, 0x66, 0x78, 0x2f,
    0x8c, 0xe7, 0x86, 0xd2, 0x49, 0x75, 0xb2, 0x04, 0x19, 0x42 };
#define SKIP_LOGOS_FLAG_VADDR 0x11da9be8u   /* adrp 0x11da9000 + 0xbe8 at 0x15fced0 */

typedef struct { uintptr_t base; int build_ok; } find_t;

static int find_cb(struct dl_phdr_info *info, size_t size, void *ud) {
    (void)size;
    find_t *f = (find_t *)ud;
    if (!info->dlpi_name || !strstr(info->dlpi_name, "libDmCRecomp.so")) return 0;
    f->base = (uintptr_t)info->dlpi_addr;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
        if (ph->p_type != PT_NOTE) continue;
        const uint8_t *p = (const uint8_t *)(info->dlpi_addr + ph->p_vaddr);
        const uint8_t *end = p + ph->p_memsz;
        while (p + 12 <= end) {
            uint32_t namesz, descsz, type;
            memcpy(&namesz, p, 4); memcpy(&descsz, p + 4, 4); memcpy(&type, p + 8, 4);
            const uint8_t *name = p + 12;
            const uint8_t *desc = name + ((namesz + 3u) & ~3u);
            if (desc + descsz > end) break;
            if (type == 3 /* NT_GNU_BUILD_ID */ && namesz == 4 && !memcmp(name, "GNU", 4)
                && descsz == sizeof(k_build_id) && !memcmp(desc, k_build_id, sizeof(k_build_id))) {
                f->build_ok = 1;
            }
            p = desc + ((descsz + 3u) & ~3u);
        }
    }
    return 1;
}

/* Returns 1 if menu movies were switched on, 0 if already on, -1 if not possible. */
int hellgate_enable_menu_movies(void) {
    find_t f = { 0, 0 };
    dl_iterate_phdr(find_cb, &f);
    if (!f.base) { PLOG("engine library not loaded"); return -1; }
    if (!f.build_ok) { PLOG("engine build differs, menu-movie switch left alone"); return -1; }
    volatile int32_t *flag = (volatile int32_t *)(f.base + SKIP_LOGOS_FLAG_VADDR);
    int32_t v = *flag;
    if (v == 0) return 0;
    if (v != 1) { PLOG("unexpected skip flag value %d, left alone", v); return -1; }
    __atomic_store_n(flag, 0, __ATOMIC_RELEASE);
    PLOG("menu movies enabled (intro skip flag cleared)");
    return 1;
}
