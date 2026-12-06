
package dev.nyawit.mbg.privileged;

interface IPrivilegedService {
    int installPackage(String baseApkPath, in List<String> splitApkPaths);

    String installPackageDetailed(
        String packageName,
        String baseApkPath,
        in List<String> splitApkPaths,
        boolean allowReinstallOnSignatureMismatch
    );

    void forceStop(String packageName);

    void setGlobalSetting(String key, String value);

    String getGlobalSetting(String key);

    boolean stageDriverBundle(
        String packageName,
        String driverZipPath,
        String configJson
    );

    String getDriverConfig(String packageName);

    String getPipelineLogs(String packageName, int maxLines);

    int getPackageProcessId(String packageName);

    boolean hasShellRootAccess();

    String execRootScript(String script);

    void destroy();
}
