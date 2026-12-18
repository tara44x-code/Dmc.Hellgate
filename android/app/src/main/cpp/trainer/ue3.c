/*
 * Dmc.Hellgate "real" trainer: reads Unreal Engine 3's own object tables inside the guest.
 *
 * DMC-DevilMayCry.exe (SHA-256 9e18a390...) keeps, at fixed guest addresses (found by
 * disassembling FName::StaticInit and UObject::IsA):
 *   GNames      TArray<FNameEntry*>  data 0x02B0DC18, num 0x02B0DC1C
 *   GObjObjects TArray<UObject*>     data 0x02B0DC48, num 0x02B0DC4C
 * FNameEntry: +0x08 index<<1 | wide flag, +0x10 characters.
 * UObject:    +0x30 Class, UStruct +0x44 SuperField (from UObject::IsA). The Name and Outer
 * offsets and UProperty::Offset are calibrated at run time from the engine's own "Object"
 * class properties (ObjectFlags = 8, HashNext = 0x10), so nothing is guessed blindly.
 *
 * A cheat is a rule like "player pawn . Health = player pawn . HealthMax" or
 * "WorldInfo . TimeDilation = 0.5", resolved by property name and re-applied every 100 ms.
 * Object headers are cached per snapshot so queries never re-read the whole table.
 * Every guest access goes through tr_read / tr_write (rw guest regions only).
 */
#include <android/log.h>
#include <math.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

#define ULOG(...) __android_log_print(ANDROID_LOG_INFO, "HellgateUE3", __VA_ARGS__)

int tr_read(uint32_t va, void *dst, uint32_t len);
int tr_write(uint32_t va, const void *src, uint32_t len);
const char *trainer_arena_info(void);

#define GNAMES_DATA 0x02B0DC18u
#define GNAMES_NUM  0x02B0DC1Cu
#define GOBJ_DATA   0x02B0DC48u
#define GOBJ_NUM    0x02B0DC4Cu
#define MAX_OBJECTS (4u * 1024u * 1024u)
#define HDR         0x48u          /* bytes of each object header we cache */

static uint32_t r32(uint32_t va) { uint32_t v = 0; if (tr_read(va, &v, 4) != 0) return 0; return v; }

/* ------------------------------------------------------------------ state */

typedef struct { uint32_t ptr; uint32_t idx; } pair_t;

static pthread_mutex_t g_umu = PTHREAD_MUTEX_INITIALIZER;
static char g_status[320] = "not started";
static char g_calib_dump[1200] = "";

static uint32_t  g_names_data = 0, g_names_num = 0;
static uint32_t  g_n = 0;            /* objects in snapshot (non-null) */
static uint32_t *g_ptr = NULL;       /* object pointers */
static uint32_t *g_name = NULL;      /* FName index */
static uint32_t *g_outer = NULL;
static uint32_t *g_class = NULL;
static pair_t   *g_sorted = NULL;    /* ptr -> snapshot index */
static time_t    g_snap_time = 0;

typedef struct { int ok; uint32_t off_name, off_outer, off_class, off_super, off_poff; } layout_t;
static layout_t L = { 0, 0, 0, 0x30, 0x44, 0 };

static int cmp_pair(const void *a, const void *b) {
    uint32_t x = ((const pair_t *)a)->ptr, y = ((const pair_t *)b)->ptr;
    return x < y ? -1 : x > y;
}

/* Snapshot index of an object pointer, or -1. */
static int64_t index_of(uint32_t p) {
    if (!p || !g_sorted) return -1;
    uint32_t lo = 0, hi = g_n;
    while (lo < hi) {
        uint32_t mid = (lo + hi) / 2;
        if (g_sorted[mid].ptr < p) lo = mid + 1; else hi = mid;
    }
    return (lo < g_n && g_sorted[lo].ptr == p) ? (int64_t)g_sorted[lo].idx : -1;
}

/* ------------------------------------------------------------------ names */

static int name_text(uint32_t idx, char *buf, int cap) {
    if (idx >= g_names_num || cap < 2) return -1;
    uint32_t e = r32(g_names_data + idx * 4u);
    if (!e) return -1;
    uint32_t flags = r32(e + 8u);
    int n = 0;
    if (flags & 1u) {
        uint16_t w[64];
        if (tr_read(e + 0x10u, w, sizeof(w)) != 0) return -1;
        for (; n < 63 && n < cap - 1 && w[n]; n++) buf[n] = (w[n] < 128) ? (char)w[n] : '?';
    } else {
        char c[64];
        if (tr_read(e + 0x10u, c, sizeof(c)) != 0) return -1;
        for (; n < 63 && n < cap - 1 && c[n]; n++) {
            if ((unsigned char)c[n] < 32 || (unsigned char)c[n] > 126) return -1;
            buf[n] = c[n];
        }
    }
    buf[n] = 0;
    return n;
}

#define NAME_CACHE 64
static struct { char s[64]; int64_t idx; } g_ncache[NAME_CACHE];
static int g_ncache_next = 0;

/* FName index of a string (exact, case-sensitive), or -1. Cached. */
static int64_t name_index(const char *s) {
    for (int i = 0; i < NAME_CACHE; i++) if (g_ncache[i].s[0] && !strcmp(g_ncache[i].s, s)) return g_ncache[i].idx;
    int64_t found = -1;
    size_t want = strlen(s);
    if (want > 62) return -1;
    uint32_t *tab = (uint32_t *)malloc((size_t)g_names_num * 4u);
    if (tab && tr_read(g_names_data, tab, g_names_num * 4u) == 0) {
        for (uint32_t i = 0; i < g_names_num && found < 0; i++) {
            if (!tab[i]) continue;
            uint32_t flags = 0;
            if (tr_read(tab[i] + 8u, &flags, 4) != 0) continue;
            char c[72];
            if (flags & 1u) {
                if (name_text(i, c, sizeof(c)) > 0 && !strcmp(c, s)) found = i;
            } else {
                if (tr_read(tab[i] + 0x10u, c, (uint32_t)(want + 1)) == 0 && !memcmp(c, s, want + 1)) found = i;
            }
        }
    }
    free(tab);
    if (found >= 0) {   /* only cache hits: a name can appear later when a level loads */
        int slot = g_ncache_next++ % NAME_CACHE;
        snprintf(g_ncache[slot].s, sizeof(g_ncache[slot].s), "%s", s);
        g_ncache[slot].idx = found;
    }
    return found;
}

static int obj_name_i(uint32_t i, char *b, int cap) { return name_text(g_name[i], b, cap); }

/* ------------------------------------------------------------------ snapshot */

static void free_snapshot(void) {
    free(g_ptr); free(g_name); free(g_outer); free(g_class); free(g_sorted);
    g_ptr = g_name = g_outer = g_class = NULL;
    g_sorted = NULL;
    g_n = 0;
}

/* Reads GObjObjects and (if the layout is known) every object's header fields. */
static int take_snapshot(int with_headers) {
    uint32_t data = r32(GOBJ_DATA), num = r32(GOBJ_NUM);
    g_names_data = r32(GNAMES_DATA);
    g_names_num = r32(GNAMES_NUM);
    if (!data || num == 0 || num > MAX_OBJECTS || !g_names_data || g_names_num == 0 || g_names_num > MAX_OBJECTS) {
        snprintf(g_status, sizeof(g_status), "engine tables not ready (objects=%u names=%u, %s)", num, g_names_num,
                 trainer_arena_info());
        return -1;
    }
    uint32_t *raw = (uint32_t *)malloc((size_t)num * 4u);
    if (!raw) return -1;
    if (tr_read(data, raw, num * 4u) != 0) { free(raw); return -1; }
    free_snapshot();
    g_ptr = (uint32_t *)malloc((size_t)num * 4u);
    g_name = (uint32_t *)calloc(num, 4u);
    g_outer = (uint32_t *)calloc(num, 4u);
    g_class = (uint32_t *)calloc(num, 4u);
    g_sorted = (pair_t *)malloc((size_t)num * sizeof(pair_t));
    if (!g_ptr || !g_name || !g_outer || !g_class || !g_sorted) { free(raw); free_snapshot(); return -1; }
    uint32_t k = 0;
    for (uint32_t i = 0; i < num; i++) if (raw[i]) g_ptr[k++] = raw[i];
    free(raw);
    g_n = k;
    for (uint32_t i = 0; i < k; i++) { g_sorted[i].ptr = g_ptr[i]; g_sorted[i].idx = i; }
    qsort(g_sorted, k, sizeof(pair_t), cmp_pair);
    if (with_headers) {
        uint8_t h[HDR];
        for (uint32_t i = 0; i < k; i++) {
            if (tr_read(g_ptr[i], h, HDR) != 0) continue;
            memcpy(&g_name[i], h + L.off_name, 4);
            if (L.off_outer) memcpy(&g_outer[i], h + L.off_outer, 4);
            memcpy(&g_class[i], h + L.off_class, 4);
        }
    }
    g_snap_time = time(NULL);
    return (int)k;
}

/* ------------------------------------------------------------------ calibration */

/* True if object i is a property object (its class name ends with "Property"). */
static int prop_type_name_ends_property(uint32_t i) {
    int64_t ci = index_of(g_class[i]);
    if (ci < 0) return 0;
    char b[72];
    if (name_text(g_name[ci], b, sizeof(b)) <= 0) return 0;
    size_t n = strlen(b);
    return n > 8 && !strcmp(b + n - 8, "Property");
}

static int calibrate(void) {
    if (L.ok) return 0;
    if (take_snapshot(0) <= 0) return -1;
    uint32_t sample = g_n < 4000 ? g_n : 4000;
    uint8_t (*hdr)[HDR] = malloc((size_t)sample * HDR);
    if (!hdr) return -1;
    for (uint32_t i = 0; i < sample; i++) if (tr_read(g_ptr[i], hdr[i], HDR) != 0) memset(hdr[i], 0, HDR);
#define H32(i, off) (*(uint32_t *)(hdr[i] + (off)))

    /* Name: most distinct non-zero valid FName indices with a small number next to them. */
    uint32_t best = 0; int best_hits = -1;
    uint8_t *seen = (uint8_t *)calloc(g_names_num / 8u + 1u, 1);
    for (uint32_t off = 0x1C; off <= 0x34 && seen; off += 4) {
        memset(seen, 0, g_names_num / 8u + 1u);
        int hits = 0;
        for (uint32_t i = 0; i < sample; i++) {
            uint32_t idx = H32(i, off), num = H32(i, off + 4);
            if (idx == 0 || idx >= g_names_num || num > 100000u) continue;
            if (seen[idx >> 3] & (1u << (idx & 7))) continue;
            char b[72];
            if (name_text(idx, b, sizeof(b)) > 0) { hits++; seen[idx >> 3] |= (uint8_t)(1u << (idx & 7)); }
        }
        if (hits > best_hits) { best_hits = hits; best = off; }
    }
    free(seen);
    L.off_name = best;

    int cls_ok = 0;
    for (uint32_t i = 0; i < sample; i++) if (index_of(H32(i, L.off_class)) >= 0) cls_ok++;

    L.off_outer = 0;
    int outer_best = -1;
    for (uint32_t off = 0x1C; off <= 0x38; off += 4) {
        if (off == L.off_name || off == L.off_name + 4 || off == L.off_class) continue;
        int objp = 0, zero = 0;
        for (uint32_t i = 0; i < sample; i++) {
            uint32_t v = H32(i, off);
            if (v == 0) zero++; else if (index_of(v) >= 0) objp++;
        }
        if ((uint32_t)(objp + zero) >= sample * 95u / 100u && (uint32_t)zero < sample / 2u && objp > outer_best) {
            outer_best = objp;
            L.off_outer = off;
        }
    }
    free(hdr);
#undef H32

    /* Fill the header caches with the calibrated layout. */
    if (take_snapshot(1) <= 0) return -1;

    /* UProperty::Offset. Class Object declares Outer, Name and Class as script properties, and
     * their offsets are exactly the header fields calibrated above, so the field of UProperty
     * that holds those three numbers is its Offset. (DmC's UObject has HashNext at 4, not at
     * 0x10 as in later UE3 builds, so fixed field values cannot be trusted.) */
    int64_t nObject = name_index("Object");
    const char *pn[4] = { "Outer", "Name", "Class", "ObjectFlags" };
    uint32_t want[4] = { L.off_outer, L.off_name, L.off_class, 8u };
    uint32_t pobj[4] = { 0, 0, 0, 0 };
    int64_t pidx[4];
    for (int k = 0; k < 4; k++) pidx[k] = name_index(pn[k]);
    for (uint32_t i = 0; i < g_n; i++) {
        for (int k = 0; k < 4; k++) {
            if (pobj[k] || pidx[k] < 0 || (int64_t)g_name[i] != pidx[k]) continue;
            int64_t oi = index_of(g_outer[i]);
            if (oi < 0 || (int64_t)g_name[oi] != nObject) continue;
            if (prop_type_name_ends_property(i)) pobj[k] = g_ptr[i];
        }
    }
    int nprops = 0;
    for (int k = 0; k < 4; k++) if (pobj[k]) nprops++;
    L.off_poff = 0;
    int best_votes = 0;
    for (uint32_t p = 0x2C; p <= 0x100 && nprops >= 2; p += 4) {
        int votes = 0;
        for (int k = 0; k < 4; k++) if (pobj[k] && want[k] && r32(pobj[k] + p) == want[k]) votes++;
        if (votes > best_votes) { best_votes = votes; L.off_poff = p; }
    }
    if (best_votes < 2) L.off_poff = 0;
    {   /* raw words of the Object properties, shown in the report if calibration fails */
        size_t dl = 0;
        g_calib_dump[0] = 0;
        for (int k = 0; k < 4; k++) {
            dl += (size_t)snprintf(g_calib_dump + dl, sizeof(g_calib_dump) - dl, "%s@%08X:", pn[k], pobj[k]);
            for (uint32_t q = 0x2C; pobj[k] && q < 0x90 && dl < sizeof(g_calib_dump) - 12; q += 4)
                dl += (size_t)snprintf(g_calib_dump + dl, sizeof(g_calib_dump) - dl, " %X", r32(pobj[k] + q));
            if (dl < sizeof(g_calib_dump) - 2) { g_calib_dump[dl++] = '\n'; g_calib_dump[dl] = 0; }
        }
    }
    L.ok = (L.off_name && L.off_outer && L.off_poff && (uint32_t)cls_ok > sample * 9u / 10u);
    snprintf(g_status, sizeof(g_status),
             "objects=%u names=%u name@0x%X outer@0x%X class@0x%X(%d/%u) super@0x%X prop.offset@0x%X(%d/%d) %s",
             g_n, g_names_num, L.off_name, L.off_outer, L.off_class, cls_ok, sample, L.off_super,
             L.off_poff, best_votes, nprops, L.ok ? "OK" : "NOT CALIBRATED");
    ULOG("%s", g_status);
    return L.ok ? 0 : -1;
}

static void maybe_refresh(void) {
    if (time(NULL) - g_snap_time >= 10) take_snapshot(1);   /* new objects (levels) appear */
}

/* ------------------------------------------------------------------ queries */

static int64_t class_idx(uint32_t i) { return index_of(g_class[i]); }

/* Is the class at snapshot index ci (or a super class) named <want>? */
static int class_chain_has(int64_t ci, int64_t want) {
    for (int depth = 0; ci >= 0 && depth < 64; depth++) {
        if ((int64_t)g_name[ci] == want) return 1;
        ci = index_of(r32(g_ptr[ci] + L.off_super));
    }
    return 0;
}

typedef struct { uint32_t off; int type; } prop_t;   /* 1 int, 2 float, 3 byte, 4 bool, 9 other */

static int prop_type(uint32_t i) {
    int64_t ci = class_idx(i);
    if (ci < 0) return 0;
    char b[72];
    if (obj_name_i((uint32_t)ci, b, sizeof(b)) <= 0) return 0;
    if (!strcmp(b, "IntProperty")) return 1;
    if (!strcmp(b, "FloatProperty")) return 2;
    if (!strcmp(b, "ByteProperty")) return 3;
    if (!strcmp(b, "BoolProperty")) return 4;
    size_t n = strlen(b);
    if (n > 8 && !strcmp(b + n - 8, "Property")) return 9;
    return 0;
}

/* ------------------------------------------------------------------ name patterns
 * "A|B|!C": matches if any positive alternative matches and no "!" alternative does.
 * '*' is a wildcard, comparison ignores case. A pattern without '*', '|' or '!' is an exact
 * (case-sensitive) engine name and takes the fast FName path. */
static int is_pattern(const char *s) { return strpbrk(s, "*|!") != NULL; }

static int glob_ci(const char *p, const char *pe, const char *n) {
    while (p < pe) {
        if (*p == '*') {
            p++;
            if (p == pe) return 1;
            for (; *n; n++) if (glob_ci(p, pe, n)) return 1;
            return 0;
        }
        if (!*n) return 0;
        char a = *p, b = *n;
        if (a >= 'A' && a <= 'Z') a = (char)(a + 32);
        if (b >= 'A' && b <= 'Z') b = (char)(b + 32);
        if (a != b) return 0;
        p++; n++;
    }
    return *n == 0;
}

static int pat_match(const char *pat, const char *name) {
    int pos = 0;
    const char *a = pat;
    while (*a) {
        const char *e = strchr(a, '|');
        if (!e) e = a + strlen(a);
        if (*a == '!') {
            if (glob_ci(a + 1, e, name)) return 0;
        } else if (!pos && glob_ci(a, e, name)) {
            pos = 1;
        }
        a = (*e == '|') ? e + 1 : e;
    }
    return pos;
}

static int resolve_prop_exact(uint32_t obj, const char *name, prop_t *out);

/* Property <name> (or first numeric property matching a pattern) on obj's class chain. */
static int resolve_prop(uint32_t obj, const char *name, prop_t *out) {
    if (!is_pattern(name)) return resolve_prop_exact(obj, name, out);
    int64_t oi = index_of(obj);
    if (oi < 0) return -1;
    int64_t ci = class_idx((uint32_t)oi);
    for (int depth = 0; ci >= 0 && depth < 64; depth++) {
        uint32_t cptr = g_ptr[ci];
        for (uint32_t i = 0; i < g_n; i++) {
            if (g_outer[i] != cptr) continue;
            int t = prop_type(i);
            if (t < 1 || t > 3) continue;
            char b[72];
            if (obj_name_i(i, b, sizeof(b)) <= 0 || !pat_match(name, b)) continue;
            uint32_t off = r32(g_ptr[i] + L.off_poff);
            if (off == 0 || off >= 0x10000) continue;
            out->off = off;
            out->type = t;
            return 0;
        }
        ci = index_of(r32(cptr + L.off_super));
    }
    return -1;
}

/* For "fill to max" rules: among the numeric properties matching <pat>, prefer one that has a
 * partner named Max<Name> or <Name>Max (e.g. DevilTriggerPoints + MaxDevilTriggerPoints).
 * Falls back to the first match and the <srcpat> property. Returns 0 if <out> was found. */
static float read_prop(uint32_t obj, const prop_t *p);

static int resolve_pair(uint32_t obj, const char *pat, const char *srcpat, prop_t *out, prop_t *src, int *have_src) {
    /* Candidates in class order (most derived first). Score: live value (non-zero) 4,
     * a Max<Name>/<Name>Max partner with a positive value 2. Highest score wins, the first on a tie.
     * So DmC's m_fCurrentHealth (live) beats the unused engine Pawn.Health = 0. */
    *have_src = 0;
    int64_t oi = index_of(obj);
    if (oi < 0) return -1;
    int best = -1;
    prop_t bp = { 0, 0 }, bm = { 0, 0 };
    int bhas = 0;
    int seen = 0;
    int64_t ci = class_idx((uint32_t)oi);
    for (int depth = 0; ci >= 0 && depth < 64 && seen < 24; depth++) {
        uint32_t cptr = g_ptr[ci];
        for (uint32_t i = 0; i < g_n && seen < 24; i++) {
            if (g_outer[i] != cptr) continue;
            int t = prop_type(i);
            if (t < 1 || t > 3) continue;
            char b[72];
            if (obj_name_i(i, b, sizeof(b)) <= 0 || !pat_match(pat, b)) continue;
            uint32_t off = r32(g_ptr[i] + L.off_poff);
            if (off == 0 || off >= 0x10000) continue;
            seen++;
            prop_t cand = { off, t };
            float v = read_prop(obj, &cand);
            int score = (isfinite(v) && v != 0) ? 4 : 0;
            char mp[320];
            snprintf(mp, sizeof(mp), "Max%s|%sMax|Max_%s|%s_Max", b, b, b, b);
            prop_t m;
            int has = 0;
            if (resolve_prop(obj, mp, &m) == 0) {
                float mv = read_prop(obj, &m);
                if (isfinite(mv) && mv > 0) { score += 2; has = 1; }
            }
            if (score > best) { best = score; bp = cand; bm = m; bhas = has; }
        }
        ci = index_of(r32(cptr + L.off_super));
    }
    if (best < 0) return -1;
    *out = bp;
    if (bhas) { *src = bm; *have_src = 1; return 0; }
    if (srcpat && srcpat[0] && resolve_prop(obj, srcpat, src) == 0) *have_src = 1;
    return 0;
}

static int resolve_prop_exact(uint32_t obj, const char *name, prop_t *out) {
    int64_t oi = index_of(obj), want = name_index(name);
    if (oi < 0 || want < 0) return -1;
    int64_t ci = class_idx((uint32_t)oi);
    for (int depth = 0; ci >= 0 && depth < 64; depth++) {
        uint32_t cptr = g_ptr[ci];
        for (uint32_t i = 0; i < g_n; i++) {
            if ((int64_t)g_name[i] != want || g_outer[i] != cptr) continue;
            int t = prop_type(i);
            if (!t) continue;
            out->off = r32(g_ptr[i] + L.off_poff);
            out->type = t;
            return (out->off > 0 && out->off < 0x10000) ? 0 : -1;
        }
        ci = index_of(r32(cptr + L.off_super));
    }
    return -1;
}

static int is_default_i(uint32_t i) {
    char b[72];
    return obj_name_i(i, b, sizeof(b)) > 0 && !strncmp(b, "Default__", 9);
}

static uint32_t first_instance(const char *cls) {
    int64_t want = name_index(cls);
    if (want < 0 || g_n == 0) return 0;
    /* per-class verdict cache: thousands of objects share a handful of classes */
    int8_t *verdict = (int8_t *)malloc(g_n);
    if (!verdict) return 0;
    memset(verdict, -1, g_n);
    uint32_t found = 0;
    for (uint32_t i = 0; i < g_n && !found; i++) {
        int64_t ci = class_idx(i);
        if (ci < 0) continue;
        if (verdict[ci] < 0) verdict[ci] = (int8_t)class_chain_has(ci, want);
        if (verdict[ci] && !is_default_i(i)) found = g_ptr[i];
    }
    free(verdict);
    return found;
}

/* ------------------------------------------------------------------ targets */

enum { TGT_PAWN = 0, TGT_CONTROLLER = 1, TGT_PRI = 2, TGT_WORLD = 3,
       TGT_ENEMIES = 4,   /* every live Pawn except the player's */
       TGT_SEARCH = 5,    /* every live object whose class has a property matching the rule */
       TGT_RAW = 6,       /* fixed (object, offset) pairs found by ue3_value_scan */
       TGT_COUNT };
static uint32_t g_tgt[TGT_COUNT];

/* DmC's player controller does not always fill Controller.Pawn: look for a live Pawn whose
 * Controller (or Owner / Instigator) property points back at the player controller. */
static uint32_t find_pawn_of(uint32_t pc) {
    int64_t nPawn = name_index("Pawn");
    if (nPawn < 0 || !pc) return 0;
    for (int pass = 0; pass < 2; pass++) {
        if (pass == 1) take_snapshot(1);                     /* pawn may be newer than the snapshot */
        int8_t *verdict = (int8_t *)malloc(g_n);
        if (!verdict) return 0;
        memset(verdict, -1, g_n);
        uint32_t found = 0;
        for (uint32_t i = 0; i < g_n && !found; i++) {
            int64_t ci = class_idx(i);
            if (ci < 0) continue;
            if (verdict[ci] < 0) verdict[ci] = (int8_t)class_chain_has(ci, nPawn);
            if (!verdict[ci] || is_default_i(i)) continue;
            static const char *links[] = { "Controller", "Owner", "Instigator" };
            for (int k = 0; k < 3 && !found; k++) {
                prop_t p;
                if (resolve_prop(g_ptr[i], links[k], &p) == 0 && r32(g_ptr[i] + p.off) == pc) found = g_ptr[i];
            }
        }
        free(verdict);
        if (found) return found;
    }
    return 0;
}

static void refresh_targets(void) {
    maybe_refresh();
    memset(g_tgt, 0, sizeof(g_tgt));
    uint32_t pc = first_instance("PlayerController");
    g_tgt[TGT_CONTROLLER] = pc;
    if (pc) {
        prop_t p;
        if (resolve_prop(pc, "Pawn", &p) == 0) {
            uint32_t pawn = r32(pc + p.off);
            if (index_of(pawn) < 0 && pawn) take_snapshot(1);   /* pawn spawned after snapshot */
            if (index_of(pawn) >= 0) g_tgt[TGT_PAWN] = pawn;
        }
        if (resolve_prop(pc, "PlayerReplicationInfo", &p) == 0) {
            uint32_t pri = r32(pc + p.off);
            if (index_of(pri) >= 0) g_tgt[TGT_PRI] = pri;
        }
        if (!g_tgt[TGT_PAWN]) g_tgt[TGT_PAWN] = find_pawn_of(pc);
        /* DmC: the player is a DVPawn_Dante (DVPawn_Vergil in Vergil's Downfall) */
        if (!g_tgt[TGT_PAWN]) g_tgt[TGT_PAWN] = first_instance("DVPawn_Dante");
        if (!g_tgt[TGT_PAWN]) g_tgt[TGT_PAWN] = first_instance("DVPawn_Vergil");
    }
    g_tgt[TGT_WORLD] = first_instance("WorldInfo");
}

/* ------------------------------------------------------------------ rules */

#define MAX_RULES 16
#define MAX_LIST  128
enum { MODE_SET = 0, MODE_KEEP_MAX = 1, MODE_CLAMP_MAX = 2 };

typedef struct {
    int used, target, mode;
    char prop[192];
    char src[128];
    float value;
    /* single-object targets */
    uint32_t cached_obj;
    prop_t p, ps;
    int have_p, have_ps;
    /* list targets (enemies / search) */
    int n;
    uint32_t obj[MAX_LIST];
    prop_t lp[MAX_LIST], lps[MAX_LIST];
    char have_lps[MAX_LIST];
    float best[MAX_LIST];
    char status[160];
} rule_t;

static rule_t g_rules[MAX_RULES];
static pthread_t g_thread;
static int g_thread_started = 0;

static void write_prop(uint32_t obj, const prop_t *p, float v) {
    switch (p->type) {
        case 1: { int32_t x = (int32_t)lrintf(v); tr_write(obj + p->off, &x, 4); break; }
        case 2: { tr_write(obj + p->off, &v, 4); break; }
        case 3: { uint8_t x = (uint8_t)(v < 0 ? 0 : v > 255 ? 255 : v); tr_write(obj + p->off, &x, 1); break; }
        default: break;
    }
}

static float read_prop(uint32_t obj, const prop_t *p) {
    uint32_t raw = 0;
    if (tr_read(obj + p->off, &raw, p->type == 3 ? 1 : 4) != 0) return NAN;
    if (p->type == 1) return (float)(int32_t)raw;
    if (p->type == 2) { float f; memcpy(&f, &raw, 4); return f; }
    if (p->type == 3) return (float)(raw & 0xFF);
    return NAN;
}

static int name_of_obj(uint32_t obj, char *b, int cap) {
    int64_t i = index_of(obj);
    return i >= 0 ? obj_name_i((uint32_t)i, b, cap) : -1;
}

/* Rebuilds a list rule's objects. Enemies: live Pawns (not the player's, not dead).
 * Search: live objects whose class chain has a numeric property matching r->prop. */
static int class_chain_matches(int64_t ci, const char *pat) {
    for (int depth = 0; ci >= 0 && depth < 64; depth++) {
        char b[72];
        if (obj_name_i((uint32_t)ci, b, sizeof(b)) > 0 && pat_match(pat, b)) return 1;
        ci = index_of(r32(g_ptr[ci] + L.off_super));
    }
    return 0;
}

static void rebuild_list(rule_t *r) {
    r->n = 0;
    /* optional class filter: prop = "@<class pattern>@<property pattern>" */
    char clspat[96] = "";
    const char *prop = r->prop;
    if (prop[0] == '@') {
        const char *e = strchr(prop + 1, '@');
        if (!e) return;
        size_t n = (size_t)(e - prop - 1);
        if (n >= sizeof(clspat)) n = sizeof(clspat) - 1;
        memcpy(clspat, prop + 1, n);
        clspat[n] = 0;
        prop = e + 1;
    }
    int64_t nPawn = name_index("Pawn");
    int8_t *verdict = (int8_t *)malloc(g_n);
    if (!verdict) return;
    memset(verdict, -1, g_n);
    prop_t *cprop = (prop_t *)calloc(g_n, sizeof(prop_t));     /* per class: matched prop */
    prop_t *csrc = (prop_t *)calloc(g_n, sizeof(prop_t));
    if (!cprop || !csrc) { free(verdict); free(cprop); free(csrc); return; }
    uint32_t player = g_tgt[TGT_PAWN];
    for (uint32_t i = 0; i < g_n && r->n < MAX_LIST; i++) {
        int64_t ci = class_idx(i);
        if (ci < 0) continue;
        if (verdict[ci] < 0) {
            int ok = 1;
            if (r->target == TGT_ENEMIES) ok = (nPawn >= 0) && class_chain_has(ci, nPawn);
            if (ok && clspat[0]) ok = class_chain_matches(ci, clspat);
            if (ok && r->mode == MODE_KEEP_MAX && is_pattern(prop)) {
                int hs = 0;
                ok = resolve_pair(g_ptr[i], prop, r->src, &cprop[ci], &csrc[ci], &hs) == 0;
                if (!hs) csrc[ci].type = 0;
            } else if (ok) {
                ok = resolve_prop(g_ptr[i], prop, &cprop[ci]) == 0;
                if (ok && r->src[0] && resolve_prop(g_ptr[i], r->src, &csrc[ci]) != 0) csrc[ci].type = 0;
            }
            verdict[ci] = (int8_t)ok;
        }
        if (!verdict[ci] || is_default_i(i)) continue;
        uint32_t o = g_ptr[i];
        if (r->target == TGT_ENEMIES) {
            if (o == player) continue;
            /* placed / spawned actors live in a Level; archetypes and templates in packages */
            int64_t oi = index_of(g_outer[i]);
            if (oi < 0) continue;
            int64_t oc = class_idx((uint32_t)oi);
            char ocn[72];
            if (oc < 0 || obj_name_i((uint32_t)oc, ocn, sizeof(ocn)) <= 0 || strcmp(ocn, "Level") != 0) continue;
            float hp = read_prop(o, &cprop[ci]);
            if (!isfinite(hp) || hp <= 0) continue;          /* dead or not spawned yet */
        }
        int k = r->n++;
        r->obj[k] = o;
        r->lp[k] = cprop[ci];
        r->lps[k] = csrc[ci];
        r->have_lps[k] = (char)(csrc[ci].type >= 1 && csrc[ci].type <= 3);
        r->best[k] = read_prop(o, &cprop[ci]);
    }
    free(verdict); free(cprop); free(csrc);
}

static void apply_value(rule_t *r, uint32_t obj, const prop_t *p, const prop_t *ps, int have_ps, float *best) {
    float cur = read_prop(obj, p);
    if (!isfinite(cur)) return;
    float v;
    if (have_ps) {
        v = read_prop(obj, ps);
        if (!isfinite(v) || v <= 0) return;
    } else {
        v = r->value;
    }
    switch (r->mode) {
        case MODE_KEEP_MAX:
            if (have_ps) { if (cur < v) write_prop(obj, p, v); break; }
            if (!isfinite(*best) || cur > *best) *best = cur;
            if (cur < *best && *best > 0) write_prop(obj, p, *best);
            break;
        case MODE_CLAMP_MAX:
            if (cur > v) write_prop(obj, p, v);
            break;
        default:
            if (cur != v) write_prop(obj, p, v);
            break;
    }
}

static void rule_status(rule_t *r) {
    if (r->target >= TGT_ENEMIES) {
        if (r->n == 0) { snprintf(r->status, sizeof(r->status), "searching…"); return; }
        char on[48] = "?";
        name_of_obj(r->obj[0], on, sizeof(on));
        snprintf(r->status, sizeof(r->status), "OK %d obj · %s = %g", r->n, on, read_prop(r->obj[0], &r->lp[0]));
        return;
    }
    if (!g_tgt[r->target]) { snprintf(r->status, sizeof(r->status), "waiting for player…"); return; }
    if (!r->have_p) { snprintf(r->status, sizeof(r->status), "not found: %.60s", r->prop); return; }
    snprintf(r->status, sizeof(r->status), "OK = %g", read_prop(g_tgt[r->target], &r->p));
}

static void *rule_thread(void *arg) {
    (void)arg;
    setpriority(PRIO_PROCESS, 0, 10);
    unsigned tick = 0;
    struct timespec ts = { 0, 100 * 1000 * 1000 };
    for (;;) {
        pthread_mutex_lock(&g_umu);
        int any = 0, lists = 0;
        for (int i = 0; i < MAX_RULES; i++) {
            any |= g_rules[i].used;
            if (g_rules[i].used && g_rules[i].target >= TGT_ENEMIES) lists = 1;
        }
        if (any && calibrate() == 0) {
            int t = (int)(tick++ % 30u);
            if (t == 0 && lists) take_snapshot(1);                    /* new enemies: every 3 s */
            if (t % 20 == 0 || t == 0) refresh_targets();             /* player pawn: ~2 s */
            for (int i = 0; i < MAX_RULES; i++) {
                rule_t *r = &g_rules[i];
                if (!r->used) continue;
                if (r->target == TGT_RAW) {
                    for (int k = 0; k < r->n; k++) {
                        if (index_of(r->obj[k]) < 0 && g_snap_time) continue;     /* object gone */
                        apply_value(r, r->obj[k], &r->lp[k], &r->lps[k], 0, &r->best[k]);
                    }
                } else if (r->target == TGT_ENEMIES || r->target == TGT_SEARCH) {
                    if (t == 0 || (r->n == 0 && t % 10 == 0)) rebuild_list(r);
                    for (int k = 0; k < r->n; k++) apply_value(r, r->obj[k], &r->lp[k], &r->lps[k], r->have_lps[k], &r->best[k]);
                } else {
                    uint32_t obj = g_tgt[r->target];
                    if (obj && obj != r->cached_obj) {
                        r->cached_obj = obj;
                        if (r->mode == MODE_KEEP_MAX && is_pattern(r->prop)) {
                            r->have_p = resolve_pair(obj, r->prop, r->src, &r->p, &r->ps, &r->have_ps) == 0;
                        } else {
                            r->have_p = resolve_prop(obj, r->prop, &r->p) == 0;
                            r->have_ps = r->src[0] && resolve_prop(obj, r->src, &r->ps) == 0;
                        }
                        r->best[0] = NAN;
                    }
                    if (obj && r->have_p && (!r->src[0] || r->have_ps || r->mode == MODE_KEEP_MAX)) {
                        apply_value(r, obj, &r->p, &r->ps, r->have_ps, &r->best[0]);
                    }
                }
                if (t % 5 == 0) rule_status(r);
            }
        }
        pthread_mutex_unlock(&g_umu);
        nanosleep(&ts, NULL);
    }
    return NULL;
}

int ue3_set_rule_ex(int slot, int on, int target, const char *prop, const char *src, float value, int mode) {
    if (slot < 0 || slot >= MAX_RULES || target < 0 || target >= TGT_COUNT) return -1;
    pthread_mutex_lock(&g_umu);
    rule_t *r = &g_rules[slot];
    memset(r, 0, sizeof(*r));
    snprintf(r->status, sizeof(r->status), on ? "starting…" : "off");
    if (on && prop && prop[0]) {
        r->used = 1;
        r->target = target;
        r->mode = mode;
        snprintf(r->prop, sizeof(r->prop), "%s", prop);
        if (src) snprintf(r->src, sizeof(r->src), "%s", src);
        r->value = value;
        r->best[0] = NAN;
    }
    if (!g_thread_started) {
        pthread_attr_t at;
        pthread_attr_init(&at);
        pthread_attr_setdetachstate(&at, PTHREAD_CREATE_DETACHED);
        if (pthread_create(&g_thread, &at, rule_thread, NULL) == 0) g_thread_started = 1;
        pthread_attr_destroy(&at);
    }
    pthread_mutex_unlock(&g_umu);
    return 0;
}

/* ---- value scan inside game-state objects (profile, save, progress, controller…) ----
 * The orb wallet is not a plainly named property, so the player types the number shown on
 * screen and only those objects are searched for an int with that value. A second call with
 * refine=1 keeps the hits that now hold the new value. */
#define MAX_VHITS 4096
static uint32_t g_vobj[MAX_VHITS], g_voff[MAX_VHITS];
static uint8_t  g_vtype[MAX_VHITS];          /* 1 int, 2 float */
static int g_vn = 0;

static int state_class(int64_t ci) {
    static const char *pat = "*Profile*|*Save*|*Progress*|*Inventory*|*Stats*|*Wallet*|*PlayerController*"
                             "|*GameInfo*|*PlayerReplicationInfo*|*Shop*|*Store*|*Upgrade*|*Pickup*System*"
                             "|*Currency*|*Economy*|*Persistent*|*Pawn_Dante*|*Pawn_Vergil*|*Pawn_Player*"
                             "|!*HUD*|!*Movie*|!*Seq*|!*Template*";
    for (int depth = 0; ci >= 0 && depth < 64; depth++) {
        char b[72];
        if (obj_name_i((uint32_t)ci, b, sizeof(b)) > 0 && pat_match(pat, b)) return 1;
        ci = index_of(r32(g_ptr[ci] + L.off_super));
    }
    return 0;
}

/* Any live game object that can hold gameplay state (not metadata, UI or effects). */
static int any_game_class(int64_t ci) {
    static const char *skip = "*Property|Function|Class|State|ScriptStruct|Enum|Const|Package|*Movie*|*HUD*"
                              "|*GFx*|*Seq*|*Particle*|*Material*|*Texture*|*Mesh*|*Sound*|*Anim*|*Font*"
                              "|*Component|*Model*|*Level*|*Template*|*Def|*Parameters*|*Param";
    char b[72];
    if (obj_name_i((uint32_t)ci, b, sizeof(b)) <= 0) return 0;
    return !pat_match(skip, b);
}

/* Bytes an instance of class ci really uses: the end of its last property plus a margin for
 * struct / array / native members, so a scan never runs far into the next object. */
static uint32_t class_extent(int64_t ci) {
    uint32_t ext = 0x40;
    for (int depth = 0; ci >= 0 && depth < 64; depth++) {
        uint32_t cptr = g_ptr[ci];
        for (uint32_t i = 0; i < g_n; i++) {
            if (g_outer[i] != cptr || !prop_type(i)) continue;
            uint32_t off = r32(g_ptr[i] + L.off_poff);
            if (off < 0x10000 && off + 4 > ext) ext = off + 4;
        }
        ci = index_of(r32(g_ptr[ci] + L.off_super));
    }
    ext += 0x100;
    return ext > 0x4000 ? 0x4000 : ext;
}

static int value_hit(uint32_t w, int value) {
    if ((int32_t)w == value) return 1;
    float f;
    memcpy(&f, &w, 4);
    if (value != 0 && f == (float)value) return 2;
    return 0;
}

static void scan_objects(int value, int broad) {
    int8_t *verdict = (int8_t *)malloc(g_n);
    uint32_t *buf = (uint32_t *)malloc(0x4000);
    uint16_t *ext = (uint16_t *)calloc(g_n, sizeof(uint16_t));
    if (verdict && buf && ext) {
        memset(verdict, -1, g_n);
        for (uint32_t i = 0; i < g_n && g_vn < MAX_VHITS; i++) {
            int64_t ci = class_idx(i);
            if (ci < 0) continue;
            if (verdict[ci] < 0) {
                verdict[ci] = (int8_t)(broad ? any_game_class(ci) : state_class(ci));
                if (verdict[ci]) ext[ci] = (uint16_t)(class_extent(ci) - 1);
            }
            if (!verdict[ci] || is_default_i(i)) continue;
            uint32_t size = (uint32_t)ext[ci] + 1u;
            for (uint32_t off = 0; off < size; off += 0x400) {
                uint32_t chunk = size - off < 0x400 ? ((size - off + 3u) & ~3u) : 0x400;
                if (tr_read(g_ptr[i] + off, buf + off / 4, chunk) != 0) break;
                for (uint32_t w = off / 4; w < (off + chunk) / 4 && g_vn < MAX_VHITS; w++) {
                    if (w * 4 < 0x40) continue;                  /* object header */
                    int t = value_hit(buf[w], value);
                    if (t) { g_vobj[g_vn] = g_ptr[i]; g_voff[g_vn] = w * 4; g_vtype[g_vn] = (uint8_t)t; g_vn++; }
                }
            }
        }
    }
    free(verdict);
    free(buf);
    free(ext);
}

/* Orb wallet search: the player types the number on screen. First the game-state objects
 * (profile, shop, player…), and if nothing matches there, every live gameplay object.
 * Ints and floats are both checked. refine=1 keeps the hits that now hold the new value. */
int ue3_value_scan(int value, int refine) {
    pthread_mutex_lock(&g_umu);
    int ret = -1;
    if (calibrate() == 0) {
        take_snapshot(1);
        if (refine && g_vn > 0) {
            int k = 0;
            for (int i = 0; i < g_vn; i++) {
                if (index_of(g_vobj[i]) < 0) continue;
                if (value_hit(r32(g_vobj[i] + g_voff[i]), value) == g_vtype[i]) {
                    g_vobj[k] = g_vobj[i]; g_voff[k] = g_voff[i]; g_vtype[k] = g_vtype[i]; k++;
                }
            }
            g_vn = k;
        } else {
            g_vn = 0;
            scan_objects(value, 0);
            if (g_vn == 0) scan_objects(value, 1);
        }
        ret = g_vn;
    }
    pthread_mutex_unlock(&g_umu);
    return ret;
}

/* Turns the current value-scan hits (at most 8) into a rule that keeps them at <value>. */
int ue3_value_lock(int slot, float value) {
    if (slot < 0 || slot >= MAX_RULES) return -1;
    pthread_mutex_lock(&g_umu);
    int ok = -1;
    if (g_vn >= 1 && g_vn <= 8) {
        rule_t *r = &g_rules[slot];
        memset(r, 0, sizeof(*r));
        r->used = 1;
        r->target = TGT_RAW;
        r->mode = MODE_SET;
        r->value = value;
        snprintf(r->prop, sizeof(r->prop), "raw");
        for (int i = 0; i < g_vn; i++) {
            r->obj[i] = g_vobj[i];
            r->lp[i].off = g_voff[i];
            r->lp[i].type = g_vtype[i];
        }
        r->n = g_vn;
        snprintf(r->status, sizeof(r->status), "starting…");
        ok = 0;
    }
    pthread_mutex_unlock(&g_umu);
    if (ok == 0) ue3_set_rule_ex(15, 0, 0, NULL, NULL, 0, 0);   /* makes sure the rule thread runs */
    return ok;
}

int ue3_set_rule(int slot, int on, int target, const char *prop, const char *src, float value) {
    return ue3_set_rule_ex(slot, on, target, prop, src, value, MODE_SET);
}

/* Short text for the trainer panel: what a rule found (copied without taking the lock for long). */
int ue3_rule_status(int slot, char *out, int cap) {
    if (slot < 0 || slot >= MAX_RULES || !out || cap < 2) return -1;
    pthread_mutex_lock(&g_umu);
    snprintf(out, (size_t)cap, "%s", g_rules[slot].used ? g_rules[slot].status : "off");
    pthread_mutex_unlock(&g_umu);
    return 0;
}

/* Writes a property once (e.g. restore TimeDilation = 1 when slow motion is switched off). */
int ue3_write_once(int target, const char *prop, float value) {
    if (target < 0 || target > TGT_WORLD || !prop) return -1;
    pthread_mutex_lock(&g_umu);
    int ok = -1;
    if (calibrate() == 0) {
        refresh_targets();
        prop_t p;
        uint32_t obj = g_tgt[target];
        if (obj && resolve_prop(obj, prop, &p) == 0) { write_prop(obj, &p, value); ok = 0; }
    }
    pthread_mutex_unlock(&g_umu);
    return ok;
}

/* ------------------------------------------------------------------ report */

static int interesting(const char *n) {
    static const char *keys[] = { "health", "orb", "devil", "trigger", "life", "hp", "rage", "style",
                                  "upgrade", "skill", "point", "gold", "white", "red", "dt", "gauge",
                                  "timedilation", "damage", "invul", "god", "money", "soul", NULL };
    char low[72];
    int i = 0;
    for (; n[i] && i < 71; i++) low[i] = (n[i] >= 'A' && n[i] <= 'Z') ? (char)(n[i] + 32) : n[i];
    low[i] = 0;
    for (int k = 0; keys[k]; k++) if (strstr(low, keys[k])) return 1;
    return 0;
}

static void report_object(char *out, size_t cap, size_t *len, const char *label, uint32_t obj) {
    int64_t oi = index_of(obj);
    if (oi < 0) { *len += (size_t)snprintf(out + *len, cap - *len, "%s: (none)\n", label); return; }
    char on[72] = "?", cn[72] = "?";
    obj_name_i((uint32_t)oi, on, sizeof(on));
    int64_t ci = class_idx((uint32_t)oi);
    if (ci >= 0) obj_name_i((uint32_t)ci, cn, sizeof(cn));
    *len += (size_t)snprintf(out + *len, cap - *len, "%s: %s (%s) @%08X\n", label, on, cn, obj);
    int shown = 0;
    for (int depth = 0; ci >= 0 && depth < 64 && *len < cap - 200; depth++) {
        uint32_t cptr = g_ptr[ci];
        char ccn[72] = "?";
        obj_name_i((uint32_t)ci, ccn, sizeof(ccn));
        for (uint32_t i = 0; i < g_n && *len < cap - 200 && shown < 80; i++) {
            if (g_outer[i] != cptr) continue;
            int t = prop_type(i);
            if (t < 1 || t > 3) continue;
            char pn[72];
            if (obj_name_i(i, pn, sizeof(pn)) <= 0 || !interesting(pn)) continue;
            prop_t p = { r32(g_ptr[i] + L.off_poff), t };
            if (!p.off || p.off > 0x10000) continue;
            *len += (size_t)snprintf(out + *len, cap - *len, "  %s.%s +0x%X %s = %g\n", ccn, pn, p.off,
                                     t == 1 ? "int" : t == 2 ? "float" : "byte", read_prop(obj, &p));
            shown++;
        }
        ci = index_of(r32(cptr + L.off_super));
    }
}

/* Every live object (any class) with a property named like orbs / devil trigger / upgrades. */
static void report_global(char *out, size_t cap, size_t *len) {
    static const char *pat = "*orb*|*devil*|*trigger*|*gauge*|*upgrade*|*skill*|*soul*|*health*|*money*|*currency*"
                             "|*point*|*wallet*|*style*|*rank*|!*orbit*|!*sorb*|!*TriggerCount*|!*ReTrigger*"
                             "|!*TriggerTime*|!*Threshold*|!*Viewpoint*|!*Endpoint*|!*Waypoint*|!*PointLight*";
    *len += (size_t)snprintf(out + *len, cap - *len, "--- all objects ---\n");
    /* pass 1: numeric properties whose name matches, grouped by owning class */
    uint32_t *pi = (uint32_t *)malloc(4096 * sizeof(uint32_t));
    if (!pi) return;
    int np = 0;
    for (uint32_t i = 0; i < g_n && np < 4096; i++) {
        int t = prop_type(i);
        if (t < 1 || t > 3) continue;
        char b[72];
        if (obj_name_i(i, b, sizeof(b)) <= 0 || !pat_match(pat, b)) continue;
        pi[np++] = i;
    }
    /* pass 2: live instances, per class verdict cached */
    int8_t *verdict = (int8_t *)malloc(g_n);
    if (!verdict) { free(pi); return; }
    memset(verdict, -1, g_n);
    int lines = 0;
    for (uint32_t i = 0; i < g_n && lines < 160 && *len < cap - 300; i++) {
        int64_t ci = class_idx(i);
        if (ci < 0) continue;
        if (verdict[ci] == 0) continue;
        if (is_default_i(i)) continue;
        /* skip property / function / class objects themselves */
        char cn[72] = "?";
        if (obj_name_i((uint32_t)ci, cn, sizeof(cn)) <= 0) continue;
        size_t cl = strlen(cn);
        if ((cl > 8 && !strcmp(cn + cl - 8, "Property")) || !strcmp(cn, "Function") || !strcmp(cn, "Class")
            || !strcmp(cn, "State") || !strcmp(cn, "ScriptStruct") || !strcmp(cn, "Enum") || !strcmp(cn, "Const")) {
            verdict[ci] = 0;
            continue;
        }
        int any = 0;
        int64_t cc = ci;
        for (int depth = 0; cc >= 0 && depth < 64 && lines < 160; depth++) {
            uint32_t cptr = g_ptr[cc];
            for (int k = 0; k < np && lines < 160; k++) {
                if (g_outer[pi[k]] != cptr) continue;
                any = 1;
                prop_t p = { r32(g_ptr[pi[k]] + L.off_poff), prop_type(pi[k]) };
                if (!p.off || p.off > 0x10000) continue;
                float v = read_prop(g_ptr[i], &p);
                if (!isfinite(v) || v == 0) continue;            /* zero = unused, keep the report short */
                /* one line per class + property: hundreds of props of the same kind say nothing */
                {
                    uint64_t key = ((uint64_t)(uint32_t)ci << 32) | pi[k];
                    static uint64_t seen[2048];
                    static int nseen = 0;
                    if (lines == 0) nseen = 0;
                    int dup = 0;
                    for (int q = 0; q < nseen; q++) if (seen[q] == key) { dup = 1; break; }
                    if (dup) continue;
                    if (nseen < 2048) seen[nseen++] = key;
                }
                char on[72] = "?", pn[72] = "?";
                obj_name_i(i, on, sizeof(on));
                obj_name_i(pi[k], pn, sizeof(pn));
                *len += (size_t)snprintf(out + *len, cap - *len, "%s(%s).%s = %g\n", on, cn, pn, v);
                lines++;
            }
            cc = index_of(r32(cptr + L.off_super));
        }
        if (!any) verdict[ci] = 0;
    }
    free(verdict);
    free(pi);
}

int ue3_report(char *out, int cap) {
    if (!out || cap < 64) return 0;
    size_t len = 0;
    pthread_mutex_lock(&g_umu);
    L.ok = 0;                                     /* recalibrate for each report */
    int ok = calibrate();
    len += (size_t)snprintf(out + len, (size_t)cap - len, "%s\n", g_status);
    if (ok != 0 && g_calib_dump[0]) len += (size_t)snprintf(out + len, (size_t)cap - len, "%s", g_calib_dump);
    if (ok == 0) {
        refresh_targets();
        report_object(out, (size_t)cap, &len, "Pawn", g_tgt[TGT_PAWN]);
        report_object(out, (size_t)cap, &len, "Controller", g_tgt[TGT_CONTROLLER]);
        report_object(out, (size_t)cap, &len, "PlayerReplicationInfo", g_tgt[TGT_PRI]);
        report_object(out, (size_t)cap, &len, "WorldInfo", g_tgt[TGT_WORLD]);
        report_global(out, (size_t)cap, &len);
    }
    pthread_mutex_unlock(&g_umu);
    if (len >= (size_t)cap) len = (size_t)cap - 1;
    out[len] = 0;
    return (int)len;
}
