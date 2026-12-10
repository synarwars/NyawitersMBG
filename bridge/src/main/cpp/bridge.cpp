#include <jni.h>
#include <string>
#include <unistd.h>
#include <sys/stat.h>
#include <cstdio>
#include <dlfcn.h>
#include <android/log.h>
#include <adrenotools/driver.h>

#define TAG "NyawitersMBG-Bridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static void *g_custom_vulkan_handle = nullptr;
static std::string g_driver_name;

static bool check_and_set_crash_guard(const std::string &pkgDataDir) {
    const std::string filesDir = pkgDataDir + "/files";
    const std::string flagPath = filesDir + "/nyawitersmbg_crash_flag";
    struct stat st{};
    if (stat(flagPath.c_str(), &st) == 0) {
        LOGW("Crash guard triggered; previous custom-driver startup did not confirm health.");
        unlink(flagPath.c_str());
        return false;
    }
    mkdir(filesDir.c_str(), 0755);
    FILE *fp = fopen(flagPath.c_str(), "w");
    if (!fp) {
        LOGE("Cannot create crash guard at %s", flagPath.c_str());
        return false;
    }
    fputs("active", fp);
    fclose(fp);
    return true;
}

static std::string from_java(JNIEnv *env, jstring value) {
    if (!value) return {};
    const char *chars = env->GetStringUTFChars(value, nullptr);
    if (!chars) return {};
    std::string result(chars);
    env->ReleaseStringUTFChars(value, chars);
    return result;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_nyawit_mbg_bootstrap_TurnipAppComponentFactory_nativeInit(
    JNIEnv *env, jclass, jstring pkgDataDir, jstring pkgCodeDir,
    jstring hookLibDir, jstring customDriverDir, jstring customDriverName) {
    const std::string dataDir = from_java(env, pkgDataDir);
    const std::string codeDir = from_java(env, pkgCodeDir);
    const std::string hookDir = from_java(env, hookLibDir);
    const std::string driverDir = from_java(env, customDriverDir);
    const std::string driverName = from_java(env, customDriverName);

    if (dataDir.empty() || codeDir.empty() || hookDir.empty() ||
        driverDir.empty() || driverName.empty()) {
        LOGE("Injection rejected: one or more required paths/names are empty.");
        return JNI_FALSE;
    }
    if (driverName.find('/') != std::string::npos || driverName.find("..") != std::string::npos) {
        LOGE("Injection rejected: driver name must be a soname, not a path.");
        return JNI_FALSE;
    }

    const std::string hookImpl = hookDir + "/libhook_impl.so";
    const std::string driverPath = driverDir + "/" + driverName;
    struct stat hookStat{}, driverStat{};
    if (stat(hookImpl.c_str(), &hookStat) != 0 || !S_ISREG(hookStat.st_mode) ||
        stat(driverPath.c_str(), &driverStat) != 0 || !S_ISREG(driverStat.st_mode) ||
        access(driverPath.c_str(), R_OK) != 0) {
        LOGE("Injection prerequisites missing: hook=%s driver=%s", hookImpl.c_str(), driverPath.c_str());
        return JNI_FALSE;
    }

    if (!check_and_set_crash_guard(dataDir)) {
        LOGW("Custom Vulkan load skipped by crash guard; stock loader remains available.");
        return JNI_FALSE;
    }

    // libadrenotools installs a per-process loader hook and opens the selected custom
    // Vulkan implementation. It does not replace Android's system libvulkan or GLES.
    void *handle = adrenotools_open_libvulkan(
        RTLD_NOW | RTLD_LOCAL,
        ADRENOTOOLS_DRIVER_CUSTOM,
        nullptr,
        hookDir.c_str(),
        driverDir.c_str(),
        driverName.c_str(),
        nullptr,
        nullptr
    );
    if (!handle) {
        LOGE("adrenotools_open_libvulkan failed for %s", driverPath.c_str());
        unlink((dataDir + "/files/nyawitersmbg_crash_flag").c_str());
        return JNI_FALSE;
    }

    g_custom_vulkan_handle = handle;
    g_driver_name = driverName;
    LOGI("Custom Vulkan loader installed for this process: %s (handle=%p)", driverName.c_str(), handle);
    return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_nyawit_mbg_bootstrap_TurnipAppComponentFactory_nativeRefreshHooks(JNIEnv *, jclass) {
    // adrenotools installs its process-local loader redirection during open_libvulkan.
    // No global Bionic dlopen/dlsym interception is required.
    LOGI("Process-local Vulkan loader state active for %s", g_driver_name.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_dev_nyawit_mbg_bootstrap_TurnipAppComponentFactory_nativeClearCrashGuard(
    JNIEnv *env, jclass, jstring pkgDataDir) {
    const std::string dataDir = from_java(env, pkgDataDir);
    if (!dataDir.empty()) {
        const std::string flagPath = dataDir + "/files/nyawitersmbg_crash_flag";
        unlink(flagPath.c_str());
        LOGI("Crash guard cleared after healthy startup: %s", flagPath.c_str());
    }
}
