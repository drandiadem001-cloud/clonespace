#include <jni.h>
#include <limits.h>
#include "io_redirect.h"
#include "plt_hook.h"
#include "fault_monitor.h"

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeInit(
        JNIEnv* env, jclass clazz, jint api_level, jstring host_pkg, jstring clone_pkg) {
    const char* host_c = host_pkg ? env->GetStringUTFChars(host_pkg, nullptr) : nullptr;
    const char* clone_c = clone_pkg ? env->GetStringUTFChars(clone_pkg, nullptr) : nullptr;
    cs_io_init(api_level, host_c, clone_c);
    cs_fault_set_clone(clone_c);
    if (host_c) env->ReleaseStringUTFChars(host_pkg, host_c);
    if (clone_c) env->ReleaseStringUTFChars(clone_pkg, clone_c);
}

JNIEXPORT void JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeSetNativeLibDir(
        JNIEnv* env, jclass clazz, jstring native_lib_dir) {
    const char* dir_c = native_lib_dir ? env->GetStringUTFChars(native_lib_dir, nullptr) : nullptr;
    cs_io_set_native_lib_dir(dir_c);
    if (dir_c) env->ReleaseStringUTFChars(native_lib_dir, dir_c);
}

JNIEXPORT void JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeSetRootEnabled(
        JNIEnv* env, jclass clazz, jboolean enabled) {
    cs_io_set_root_enabled(enabled ? 1 : 0);
}

JNIEXPORT void JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeClearRedirectRules(
        JNIEnv* env, jclass clazz) {
    cs_io_clear_rules();
}

JNIEXPORT void JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeAddRedirectRule(
        JNIEnv* env, jclass clazz, jstring src_prefix, jstring dst_prefix) {
    if (!src_prefix || !dst_prefix) return;
    const char* src_c = env->GetStringUTFChars(src_prefix, nullptr);
    const char* dst_c = env->GetStringUTFChars(dst_prefix, nullptr);
    cs_io_add_redirect_rule(src_c, dst_c);
    if (src_c) env->ReleaseStringUTFChars(src_prefix, src_c);
    if (dst_c) env->ReleaseStringUTFChars(dst_prefix, dst_c);
}

JNIEXPORT jint JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeEnableIoRedirect(
        JNIEnv* env, jclass clazz, jboolean hook_loaded_libs) {
    return cs_io_enable_redirect(hook_loaded_libs ? 1 : 0);
}

JNIEXPORT jstring JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeRelocatePath(
        JNIEnv* env, jclass clazz, jstring path) {
    if (!path) return nullptr;
    const char* path_c = env->GetStringUTFChars(path, nullptr);
    if (!path_c) return path;
    char buf[PATH_MAX];
    const char* relocated = cs_io_relocate_path(path_c, buf, sizeof(buf));
    jstring result = (relocated == path_c) ? path : env->NewStringUTF(relocated);
    env->ReleaseStringUTFChars(path, path_c);
    return result;
}

JNIEXPORT jint JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeGetHookCount(
        JNIEnv* env, jclass clazz) {
    return cs_plt_hook_get_patched_count();
}

JNIEXPORT jint JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeGetRedirectRuleCount(
        JNIEnv* env, jclass clazz) {
    return cs_io_get_rule_count();
}

JNIEXPORT void JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeInitFaultMonitor(
        JNIEnv* env, jclass clazz, jstring crash_log_path, jstring proc_label, jstring clone_pkg) {
    const char* path_c = crash_log_path ? env->GetStringUTFChars(crash_log_path, nullptr) : nullptr;
    const char* proc_c = proc_label ? env->GetStringUTFChars(proc_label, nullptr) : nullptr;
    const char* clone_c = clone_pkg ? env->GetStringUTFChars(clone_pkg, nullptr) : nullptr;
    cs_fault_init(path_c, proc_c, clone_c);
    if (path_c) env->ReleaseStringUTFChars(crash_log_path, path_c);
    if (proc_c) env->ReleaseStringUTFChars(proc_label, proc_c);
    if (clone_c) env->ReleaseStringUTFChars(clone_pkg, clone_c);
}

JNIEXPORT jstring JNICALL
Java_com_example_clonespace_engine_NativeEngine_nativeDrainFaults(
        JNIEnv* env, jclass clazz) {
    char buf[8192];
    size_t len = cs_fault_drain(buf, sizeof(buf));
    if (len == 0) {
        return env->NewStringUTF("");
    }
    return env->NewStringUTF(buf);
}

} // extern "C"
