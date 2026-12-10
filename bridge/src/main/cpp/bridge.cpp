#include "hooks.h"
#include <jni.h>
#include <string>
#include <unistd.h>
#include <sys/stat.h>
#include <android/log.h>
#include <adrenotools/driver.h>

#define TAG "NyawitersMBG-Bridge"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static bool check_and_set_crash_guard(const std::string &pkgDataDir) {
    std::string flagPath = pkgDataDir + "/files/nyawitersmbg_crash_flag";
    struct stat st{};
    if (stat(flagPath.c_str(), &st) == 0) {
        LOGW("Crash guard triggered! Flag file exists: %s", flagPath.c_str());
        LOGW("A previous launch crashed while running custom driver. Falling back to stock driver.");
        unlink(flagPath.c_str());
        return false; // Abort custom driver loading
    }

    // Ensure files directory exists
    std::string filesDir = pkgDataDir + "/files";
    mkdir(filesDir.c_str(), 0755);

    // Create flag file
    FILE *fp = fopen(flagPath.c_str(), "w");
    if (fp) {
        fputs("active", fp);
        fclose(fp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_dev_nyawit_mbg_bootstrap_TurnipAppComponentFactory_nativeInit(
    JNIEnv *env,
    jclass /* clazz */,
    jstring pkgDataDir,
    jstring pkgCodeDir,
    jstring hookLibDir,
    jstring customDriverDir,
    jstring customDriverName
) {
    (void)env;
    (void)pkgDataDir;
    (void)pkgCodeDir;
    (void)hookLibDir;
    (void)customDriverDir;
    (void)customDriverName;
    LOGW("Custom Vulkan injection is fail-closed; native Android Vulkan and GLES remain untouched.");
    return JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_nyawit_mbg_bootstrap_TurnipAppComponentFactory_nativeRefreshHooks(
    JNIEnv * /* env */,
    jclass /* clazz */
) {
    refresh_hooks();
}

extern "C" JNIEXPORT void JNICALL
Java_dev_nyawit_mbg_bootstrap_TurnipAppComponentFactory_nativeClearCrashGuard(
    JNIEnv *env,
    jclass /* clazz */,
    jstring pkgDataDir
) {
    const char *pkgDataDirC = env->GetStringUTFChars(pkgDataDir, nullptr);
    if (pkgDataDirC) {
        std::string flagPath = std::string(pkgDataDirC) + "/files/nyawitersmbg_crash_flag";
        unlink(flagPath.c_str());
        LOGI("Crash guard cleared: %s", flagPath.c_str());
        env->ReleaseStringUTFChars(pkgDataDir, pkgDataDirC);
    }
}
