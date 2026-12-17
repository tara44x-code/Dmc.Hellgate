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

    /* UProperty::Offset: in class Object, ObjectFlags lives at 8 and HashNext at 0x10. */
    int64_t nObject = name_index("Object"), nFlags = name_index("ObjectFlags"), nHash = name_index("HashNext");
    uint32_t pf = 0, ph = 0;
    for (uint32_t i = 0; i < g_n && (!pf || !ph); i++) {
        if ((int64_t)g_name[i] != nFlags && (int64_t)g_name[i] != nHash) continue;
        int64_t oi = index_of(g_outer[i]);
        if (oi < 0 || (int64_t)g_name[oi] != nObject) continue;
        if ((int64_t)g_name[i] == nFlags) pf = g_ptr[i]; else ph = g_ptr[i];
    }
    L.off_poff = 0;
    if (pf && ph) {
        for (uint32_t p = 0x38; p <= 0xC0; p += 4) {
            if (r32(pf + p) == 8u && r32(ph + p) == 0x10u) { L.off_poff = p; break; }
        }
    }
    L.ok = (L.off_name && L.off_outer && L.off_poff && (uint32_t)cls_ok > sample * 9u / 10u);
    snprintf(g_status, sizeof(g_status),
             "objects=%u names=%u name@0x%X outer@0x%X class@0x%X(%d/%u) super@0x%X prop.offset@0x%X %s",
             g_n, g_names_num, L.off_name, L.off_outer, L.off_class, cls_ok, sample, L.off_super,
             L.off_poff, L.ok ? "OK" : "NOT CALIBRATED");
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

/* Property <name> declared on the class of object <obj> or any super class. */
static int resolve_prop(uint32_t obj, const char *name, prop_t *out) {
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

enum { TGT_PAWN = 0, TGT_CONTROLLER = 1, TGT_PRI = 2, TGT_WORLD = 3, TGT_COUNT };
static uint32_t g_tgt[TGT_COUNT];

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
    }
    g_tgt[TGT_WORLD] = first_instance("WorldInfo");
}

/* ------------------------------------------------------------------ rules */

#define MAX_RULES 16
typedef struct {
    int used, target;
    char prop[64];
    char src[64];
    float value;
    uint32_t cached_obj;
    prop_t p, ps;
    int have_p, have_ps;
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

static void *rule_thread(void *arg) {
    (void)arg;
    setpriority(PRIO_PROCESS, 0, 10);
    unsigned tick = 0;
    struct timespec ts = { 0, 100 * 1000 * 1000 };
    for (;;) {
        pthread_mutex_lock(&g_umu);
        int any = 0;
        for (int i = 0; i < MAX_RULES; i++) any |= g_rules[i].used;
        if (any && calibrate() == 0) {
            if ((tick++ % 20u) == 0) refresh_targets();              /* every 2 s */
            for (int i = 0; i < MAX_RULES; i++) {
                rule_t *r = &g_rules[i];
                if (!r->used) continue;
                uint32_t obj = g_tgt[r->target];
                if (!obj) continue;
                if (obj != r->cached_obj) {
                    r->cached_obj = obj;
                    r->have_p = resolve_prop(obj, r->prop, &r->p) == 0;
                    r->have_ps = r->src[0] && resolve_prop(obj, r->src, &r->ps) == 0;
                }
                if (!r->have_p) continue;
                float v = r->value;
                if (r->src[0]) {
                    if (!r->have_ps) continue;
                    v = read_prop(obj, &r->ps);
                    if (!isfinite(v) || v <= 0) continue;
                }
                write_prop(obj, &r->p, v);
            }
        }
        pthread_mutex_unlock(&g_umu);
        nanosleep(&ts, NULL);
    }
    return NULL;
}

int ue3_set_rule(int slot, int on, int target, const char *prop, const char *src, float value) {
    if (slot < 0 || slot >= MAX_RULES || target < 0 || target >= TGT_COUNT) return -1;
    pthread_mutex_lock(&g_umu);
    rule_t *r = &g_rules[slot];
    memset(r, 0, sizeof(*r));
    if (on && prop && prop[0]) {
        r->used = 1;
        r->target = target;
        snprintf(r->prop, sizeof(r->prop), "%s", prop);
        if (src) snprintf(r->src, sizeof(r->src), "%s", src);
        r->value = value;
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

/* Writes a property once (e.g. restore TimeDilation = 1 when slow motion is switched off). */
int ue3_write_once(int target, const char *prop, float value) {
    if (target < 0 || target >= TGT_COUNT || !prop) return -1;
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

int ue3_report(char *out, int cap) {
    if (!out || cap < 64) return 0;
    size_t len = 0;
    pthread_mutex_lock(&g_umu);
    L.ok = 0;                                     /* recalibrate for each report */
    int ok = calibrate();
    len += (size_t)snprintf(out + len, (size_t)cap - len, "%s\n", g_status);
    if (ok == 0) {
        refresh_targets();
        report_object(out, (size_t)cap, &len, "Pawn", g_tgt[TGT_PAWN]);
        report_object(out, (size_t)cap, &len, "Controller", g_tgt[TGT_CONTROLLER]);
        report_object(out, (size_t)cap, &len, "PlayerReplicationInfo", g_tgt[TGT_PRI]);
        report_object(out, (size_t)cap, &len, "WorldInfo", g_tgt[TGT_WORLD]);
    }
    pthread_mutex_unlock(&g_umu);
    if (len >= (size_t)cap) len = (size_t)cap - 1;
    out[len] = 0;
    return (int)len;
}
