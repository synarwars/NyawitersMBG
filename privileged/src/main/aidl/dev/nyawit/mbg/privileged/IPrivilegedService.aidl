package dev.nyawit.mbg.privileged;

interface IPrivilegedService {
    /**
     * Installs an APK (and optional splits) using PackageInstaller session
     * with --bypass-low-target-sdk-block and -r flags.
     * Returns 0 on success, or non-zero error code.
     */
    int installPackage(String baseApkPath, in List<String> splitApkPaths);

    /**
     * Installs an APK with full error reporting and automatic signature-mismatch
     * reinstallation (data/obb backup -> uninstall -> install -> restore).
     * Returns empty string on success, or detailed error message on failure.
     */
    String installPackageDetailed(String packageName, String baseApkPath, in List<String> splitApkPaths, boolean allowReinstallOnSignatureMismatch);

    /**
     * Force-stops a package.
     */
    void forceStop(String packageName);

    /**
     * Sets a Settings.Global value for privileged diagnostics; graphics-routing writes are not used by the app.
     */
    void setGlobalSetting(String key, String value);

    /**
     * Reads a Settings.Global value.
     */
    String getGlobalSetting(String key);

    /**
     * Stages a custom driver zip and configuration into the app's accessible staging directory
     * (/data/local/tmp/kaosgfx/<packageName>/).
     */
    boolean stageDriverBundle(String packageName, String driverZipPath, String configJson);

    /**
     * Reads the staged driver configuration JSON for a target package.
     */
    String getDriverConfig(String packageName);

    /**
     * Retrieves recent logcat entries filtered for graphics/turnip debugging.
     */
    String getPipelineLogs(String packageName, int maxLines);

    /**
     * Checks if the package currently has a running process and returns its PID, or -1 if not running.
     */
    int getPackageProcessId(String packageName);

    /**
     * Checks if the shell UID (2000) has su root access granted.
     */
    boolean hasShellRootAccess();

    /**
     * Executes a shell script via su -c from UID 2000 and returns combined output prefixed with exitCode.
     */
    String execRootScript(String script);

    /**
     * Destroys the privileged service process.
     */
    void destroy();
}
