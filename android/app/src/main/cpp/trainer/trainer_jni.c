/* JNI glue for the Dmc.Hellgate trainer (see trainer.c). Values cross JNI as raw 32-bit
 * patterns (int) so int32 and float share one path; Java converts with Float.intBitsToFloat. */
#include <jni.h>
#include <stdint.h>

#include "trainer.h"

#define JNI_FN(name) Java_org_dmcrecomp_port_NativeEngineBridge_##name
#define EXPORT __attribute__((visibility("default")))

int hellgate_install_stack_hook(const char *engine_lib_suffix);
int hellgate_install_log_hook(const char *engine_lib_suffix);
void hellgate_set_engine_log(const char *path);
int ue3_set_rule(int slot, int on, int target, const char *prop, const char *src, float value);
int ue3_report(char *out, int cap);
int ue3_write_once(int target, const char *prop, float value);
int ue3_set_rule_ex(int slot, int on, int target, const char *prop, const char *src, float value, int mode);
int ue3_rule_status(int slot, char *out, int cap);
int ue3_value_scan(int value, int refine);
int hellgate_enable_menu_movies(void);
int ue3_value_lock(int slot, float value);
unsigned hellgate_stack_raised_count(void);
static int g_stack_patched = 0;

/* Runs when Java loads libhellgate_trainer.so (right after libDmCRecomp.so, before the
 * engine starts any game thread). */
EXPORT JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm; (void)reserved;
    g_stack_patched = hellgate_install_stack_hook("/libDmCRecomp.so");
    hellgate_install_log_hook("/libDmCRecomp.so");
    return JNI_VERSION_1_6;
}


EXPORT JNIEXPORT jlong JNICALL JNI_FN(nativeTrainerFirstScan)(JNIEnv *env, jclass c, jint type, jint bits) {
    (void)env; (void)c;
    return (jlong)trainer_first_scan((int)type, (uint32_t)bits);
}

EXPORT JNIEXPORT jlong JNICALL JNI_FN(nativeTrainerUnknownScan)(JNIEnv *env, jclass c, jint type) {
    (void)env; (void)c;
    return (jlong)trainer_unknown_scan((int)type);
}

EXPORT JNIEXPORT jlong JNICALL JNI_FN(nativeTrainerNextScan)(JNIEnv *env, jclass c, jint cmp, jint bits) {
    (void)env; (void)c;
    return (jlong)trainer_next_scan((int)cmp, (uint32_t)bits);
}

/* Fills addrs/values (same length) and returns how many entries were written. */
EXPORT JNIEXPORT jint JNICALL JNI_FN(nativeTrainerGetResults)(JNIEnv *env, jclass c,
                                                               jintArray addrs, jintArray values) {
    (void)c;
    if (!addrs || !values) return 0;
    jsize n = (*env)->GetArrayLength(env, addrs);
    jsize n2 = (*env)->GetArrayLength(env, values);
    if (n2 < n) n = n2;
    if (n <= 0) return 0;
    if (n > 512) n = 512;
    uint32_t va[512], vv[512];
    int got = trainer_get_results(va, vv, (int)n);
    (*env)->SetIntArrayRegion(env, addrs, 0, got, (const jint *)va);
    (*env)->SetIntArrayRegion(env, values, 0, got, (const jint *)vv);
    return (jint)got;
}

EXPORT JNIEXPORT void JNICALL JNI_FN(nativeTrainerReset)(JNIEnv *env, jclass c) {
    (void)env; (void)c;
    trainer_reset();
}

/* Returns the raw 32-bit value, or Long.MIN_VALUE-style sentinel (0x100000000) on failure. */
EXPORT JNIEXPORT jlong JNICALL JNI_FN(nativeTrainerRead)(JNIEnv *env, jclass c, jint va) {
    (void)env; (void)c;
    uint32_t bits = 0;
    if (trainer_read((uint32_t)va, &bits) != 0) return (jlong)0x100000000ll;
    return (jlong)bits;
}

EXPORT JNIEXPORT jboolean JNICALL JNI_FN(nativeTrainerWrite)(JNIEnv *env, jclass c, jint va, jint bits) {
    (void)env; (void)c;
    return trainer_write((uint32_t)va, (uint32_t)bits) == 0 ? JNI_TRUE : JNI_FALSE;
}

EXPORT JNIEXPORT jboolean JNICALL JNI_FN(nativeTrainerLock)(JNIEnv *env, jclass c,
                                                             jint slot, jint va, jint type, jint bits) {
    (void)env; (void)c;
    return trainer_lock((int)slot, (uint32_t)va, (int)type, (uint32_t)bits) == 0 ? JNI_TRUE : JNI_FALSE;
}

EXPORT JNIEXPORT void JNICALL JNI_FN(nativeTrainerUnlock)(JNIEnv *env, jclass c, jint slot) {
    (void)env; (void)c;
    trainer_unlock((int)slot);
}

EXPORT JNIEXPORT void JNICALL JNI_FN(nativeTrainerUnlockAll)(JNIEnv *env, jclass c) {
    (void)env; (void)c;
    trainer_unlock_all();
}

/* Diagnostics: patched import slots (low 16 bits) and game threads that got the bigger stack. */
EXPORT JNIEXPORT jlong JNICALL JNI_FN(nativeStackHookInfo)(JNIEnv *env, jclass c) {
    (void)env; (void)c;
    return ((jlong)hellgate_stack_raised_count() << 16) | (jlong)(g_stack_patched & 0xFFFF);
}

/* Starts a fresh engine log file for this session (the previous one was read at startup). */
EXPORT JNIEXPORT void JNICALL JNI_FN(nativeSetEngineLogFile)(JNIEnv *env, jclass c, jstring path) {
    (void)c;
    if (!path) return;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (!p) return;
    hellgate_set_engine_log(p);
    (*env)->ReleaseStringUTFChars(env, path, p);
}

/* ---- engine-aware trainer (ue3.c) ---- */
EXPORT JNIEXPORT jboolean JNICALL JNI_FN(nativeUe3SetRule)(JNIEnv *env, jclass c, jint slot, jboolean on,
                                                            jint target, jstring prop, jstring src, jfloat value) {
    (void)c;
    const char *p = prop ? (*env)->GetStringUTFChars(env, prop, NULL) : NULL;
    const char *s = src ? (*env)->GetStringUTFChars(env, src, NULL) : NULL;
    int r = ue3_set_rule((int)slot, on ? 1 : 0, (int)target, p, s, (float)value);
    if (p) (*env)->ReleaseStringUTFChars(env, prop, p);
    if (s) (*env)->ReleaseStringUTFChars(env, src, s);
    return r == 0 ? JNI_TRUE : JNI_FALSE;
}

EXPORT JNIEXPORT jboolean JNICALL JNI_FN(nativeUe3SetRuleEx)(JNIEnv *env, jclass c, jint slot, jboolean on,
        jint target, jstring prop, jstring src, jfloat value, jint mode) {
    (void)c;
    const char *p = prop ? (*env)->GetStringUTFChars(env, prop, NULL) : NULL;
    const char *s = src ? (*env)->GetStringUTFChars(env, src, NULL) : NULL;
    int r = ue3_set_rule_ex((int)slot, on ? 1 : 0, (int)target, p, s, (float)value, (int)mode);
    if (p) (*env)->ReleaseStringUTFChars(env, prop, p);
    if (s) (*env)->ReleaseStringUTFChars(env, src, s);
    return r == 0 ? JNI_TRUE : JNI_FALSE;
}

EXPORT JNIEXPORT jint JNICALL JNI_FN(nativeEnableMenuMovies)(JNIEnv *env, jclass c) {
    (void)env; (void)c;
    return hellgate_enable_menu_movies();
}

EXPORT JNIEXPORT jint JNICALL JNI_FN(nativeUe3ValueScan)(JNIEnv *env, jclass c, jint value, jboolean refine) {
    (void)env; (void)c;
    return ue3_value_scan((int)value, refine ? 1 : 0);
}

EXPORT JNIEXPORT jboolean JNICALL JNI_FN(nativeUe3ValueLock)(JNIEnv *env, jclass c, jint slot, jfloat value) {
    (void)env; (void)c;
    return ue3_value_lock((int)slot, (float)value) == 0 ? JNI_TRUE : JNI_FALSE;
}

EXPORT JNIEXPORT jstring JNICALL JNI_FN(nativeUe3RuleStatus)(JNIEnv *env, jclass c, jint slot) {
    (void)c;
    char b[192];
    if (ue3_rule_status((int)slot, b, (int)sizeof(b)) != 0) b[0] = 0;
    return (*env)->NewStringUTF(env, b);
}

EXPORT JNIEXPORT jstring JNICALL JNI_FN(nativeUe3Report)(JNIEnv *env, jclass c) {
    (void)c;
    static char buf[32768];
    ue3_report(buf, (int)sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

EXPORT JNIEXPORT jboolean JNICALL JNI_FN(nativeUe3WriteOnce)(JNIEnv *env, jclass c, jint target, jstring prop, jfloat value) {
    (void)c;
    if (!prop) return JNI_FALSE;
    const char *p = (*env)->GetStringUTFChars(env, prop, NULL);
    int r = ue3_write_once((int)target, p, (float)value);
    (*env)->ReleaseStringUTFChars(env, prop, p);
    return r == 0 ? JNI_TRUE : JNI_FALSE;
}
