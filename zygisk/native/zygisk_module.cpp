#include <sys/types.h>
#include <zygisk.hpp>
#include <adrenotools/driver.h>
#include <android/log.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <dlfcn.h>
#include <sys/stat.h>
#include <sys/socket.h>
#include <unistd.h>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include <algorithm>

#define TAG "NyawitersMBG-Zygisk"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
constexpr const char *kDriverRoot = "/data/adb/nyawitersmbg/drivers/";
constexpr const char *kModuleRoot = "/data/adb/modules/nyawitersmbg/zygisk/lib/";
constexpr uint32_t kMaxString = 4096;
constexpr size_t kMaxConfigSize = 64 * 1024;
constexpr uint64_t kMaxDriverSize = 512ULL * 1024ULL * 1024ULL;
constexpr const char *kHookLibraries[] = {
    "libhook_impl.so", "libfile_redirect_hook.so", "libmain_hook.so", "libgsl_alloc_hook.so"
};

bool read_all(int fd, void *buffer, size_t length) {
    auto *p = static_cast<uint8_t *>(buffer);
    while (length) { ssize_t n = read(fd, p, length); if (n < 0 && errno == EINTR) continue; if (n <= 0) return false; p += n; length -= static_cast<size_t>(n); }
    return true;
}
bool write_all(int fd, const void *buffer, size_t length) {
    auto *p = static_cast<const uint8_t *>(buffer);
    while (length) { ssize_t n = write(fd, p, length); if (n < 0 && errno == EINTR) continue; if (n <= 0) return false; p += n; length -= static_cast<size_t>(n); }
    return true;
}
bool read_string(int fd, std::string &out, uint32_t max = kMaxString) {
    uint32_t n = 0; if (!read_all(fd, &n, sizeof(n)) || n == 0 || n > max) return false;
    out.assign(n, '\0'); return read_all(fd, out.data(), n);
}
bool write_string(int fd, const std::string &s) {
    uint32_t n = static_cast<uint32_t>(s.size());
    return n > 0 && n <= kMaxString && write_all(fd, &n, sizeof(n)) && write_all(fd, s.data(), n);
}
bool valid_package(const std::string &s) {
    if (s.empty() || s.size() > 256) return false;
    bool segment = false;
    for (char c : s) {
        if (c == '.') { if (!segment) return false; segment = false; }
        else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '_') segment = true;
        else return false;
    }
    return segment;
}
bool json_string(const std::string &json, const std::string &wanted, std::string &value) {
    size_t i = 0; int depth = 0; bool found = false;
    while (i < json.size()) {
        if (json[i] == '"') {
            ++i; std::string key; bool escaped = false;
            while (i < json.size()) {
                char c = json[i++];
                if (escaped) { if (c != '"' && c != '\\' && c != '/') return false; key += c; escaped = false; }
                else if (c == '\\') escaped = true;
                else if (c == '"') break;
                else key += c;
            }
            if (i > json.size() || json[i-1] != '"') return false;
            size_t j = i; while (j < json.size() && (json[j] == ' ' || json[j] == '\n' || json[j] == '\r' || json[j] == '\t')) ++j;
            if (depth == 1 && j < json.size() && json[j] == ':' && key == wanted) {
                if (found) return false;
                ++j; while (j < json.size() && (json[j] == ' ' || json[j] == '\n' || json[j] == '\r' || json[j] == '\t')) ++j;
                if (j >= json.size() || json[j] != '"') return false;
                ++j; std::string out; bool esc = false; bool closed = false;
                while (j < json.size()) {
                    char c = json[j++];
                    if (esc) { if (c == '"' || c == '\\' || c == '/') out += c; else return false; esc = false; }
                    else if (c == '\\') esc = true;
                    else if (c == '"') { closed = true; break; }
                    else if (static_cast<unsigned char>(c) < 0x20) return false;
                    else out += c;
                }
                if (!closed) return false;
                value = out; found = true; i = j;
            }
        } else if (json[i] == '{') { ++depth; ++i; }
        else if (json[i] == '}') { --depth; if (depth < 0) return false; ++i; }
        else ++i;
    }
    return found && depth == 0;
}
bool safe_regular_root_file(int fd, struct stat &st, uint64_t max_size) {
    return fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_uid == 0 &&
           !(st.st_mode & (S_IWGRP | S_IWOTH)) && st.st_size > 0 &&
           static_cast<uint64_t>(st.st_size) <= max_size;
}
bool copy_file_if_identical_or_absent(const std::string &src, const std::string &dst) {
    int in = open(src.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (in < 0) return false;
    struct stat ss{};
    if (!safe_regular_root_file(in, ss, kMaxDriverSize)) { close(in); return false; }
    int existing = open(dst.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (existing >= 0) {
        struct stat es{}; bool same = fstat(existing, &es) == 0 && S_ISREG(es.st_mode) && es.st_size == ss.st_size;
        std::vector<char> a(16384), b(16384);
        while (same) {
            ssize_t na = read(in, a.data(), a.size());
            ssize_t nb = read(existing, b.data(), b.size());
            if (na != nb) { same = false; break; }
            if (na <= 0) break;
            if (memcmp(a.data(), b.data(), static_cast<size_t>(na)) != 0) same = false;
        }
        if (same) fchmod(existing, 0755);
        close(existing); close(in); return same;
    }
    std::string tmp = dst + ".nyawitersmbg.tmp";
    int out = open(tmp.c_str(), O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC | O_NOFOLLOW, 0644);
    if (out < 0) { close(in); return false; }
    bool ok = true; char buffer[32768];
    while (ok) {
        ssize_t n = read(in, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { ok = false; break; }
        if (n == 0) break;
        ok = write_all(out, buffer, static_cast<size_t>(n));
    }
    if (ok) ok = fchown(out, 0, 0) == 0 && fchmod(out, 0755) == 0 && fsync(out) == 0;
    close(in); close(out);
    if (ok) {
        if (link(tmp.c_str(), dst.c_str()) != 0) ok = false;
    }
    unlink(tmp.c_str());
    return ok;
}
bool copy_driver_for_app(const std::string &src, const std::string &app_data, uid_t uid, gid_t gid, std::string &out_dir) {
    struct stat base{};
    if (lstat(app_data.c_str(), &base) != 0 || !S_ISDIR(base.st_mode)) return false;
    const std::string files = app_data + "/files";
    const std::string target = files + "/nyawitersmbg";
    if (mkdir(files.c_str(), 0700) != 0 && errno != EEXIST) return false;
    struct stat fs{};
    if (lstat(files.c_str(), &fs) != 0 || !S_ISDIR(fs.st_mode)) return false;
    if (chown(files.c_str(), uid, gid) != 0 || chmod(files.c_str(), 0700) != 0) return false;
    if (mkdir(target.c_str(), 0700) != 0 && errno != EEXIST) return false;
    struct stat ds{};
    if (lstat(target.c_str(), &ds) != 0 || !S_ISDIR(ds.st_mode)) return false;
    if (chown(target.c_str(), uid, gid) != 0 || chmod(target.c_str(), 0700) != 0) return false;
    const std::string name = src.substr(src.find_last_of('/') + 1);
    const std::string dest = target + "/" + name;
    int in = open(src.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (in < 0) return false;
    struct stat ss{};
    if (!safe_regular_root_file(in, ss, kMaxDriverSize)) { close(in); return false; }
    std::string tmp = dest + ".tmp";
    int out = open(tmp.c_str(), O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC | O_NOFOLLOW, 0600);
    if (out < 0) { close(in); return false; }
    bool ok = true; char buffer[32768];
    while (ok) {
        ssize_t n = read(in, buffer, sizeof(buffer));
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) { ok = false; break; }
        if (n == 0) break;
        ok = write_all(out, buffer, static_cast<size_t>(n));
    }
    if (ok) ok = fchown(out, uid, gid) == 0 && fchmod(out, 0755) == 0 && fsync(out) == 0;
    close(in); close(out);
    if (!ok || rename(tmp.c_str(), dest.c_str()) != 0) { unlink(tmp.c_str()); return false; }
    out_dir = target;
    return true;
}
bool get_native_library_dir(const std::string &pkg, std::string &out) {
    const std::string command = "dumpsys package " + pkg + " 2>/dev/null";
    FILE *pipe = popen(command.c_str(), "r");
    if (!pipe) return false;
    char line[4096]; bool found = false;
    while (fgets(line, sizeof(line), pipe)) {
        std::string s(line);
        auto pos = s.find("nativeLibraryDir=");
        if (pos == std::string::npos) continue;
        std::string path = s.substr(pos + strlen("nativeLibraryDir="));
        while (!path.empty() && (path.back() == '\n' || path.back() == '\r' || path.back() == ' ' || path.back() == '\t')) path.pop_back();
        if (path.rfind("/data/app/", 0) == 0 && path.find("..") == std::string::npos && path.find(' ') == std::string::npos) {
            struct stat st{};
            if (stat(path.c_str(), &st) == 0 && S_ISDIR(st.st_mode)) { out = path; found = true; break; }
        }
    }
    pclose(pipe);
    return found;
}
bool validate_and_prepare(const std::string &pkg, const std::string &app_data, uid_t uid, gid_t gid,
                          std::string &driver_name, std::string &driver_dir, std::string &hook_dir) {
    if (!valid_package(pkg) || app_data.size() > 1024 ||
        (app_data.rfind("/data/user/", 0) != 0 && app_data.rfind("/data/user_de/", 0) != 0) ||
        app_data.size() <= pkg.size() || app_data.substr(app_data.size() - pkg.size()) != pkg) return false;
    const std::string root = std::string(kDriverRoot) + pkg;
    int dir = open(root.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (dir < 0) return false;
    struct stat ds{};
    if (fstat(dir, &ds) != 0 || !S_ISDIR(ds.st_mode) || ds.st_uid != 0 || (ds.st_mode & (S_IWGRP | S_IWOTH))) { close(dir); return false; }
    int cfg = openat(dir, "driver.json", O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (cfg < 0) { close(dir); return false; }
    struct stat cs{};
    if (!safe_regular_root_file(cfg, cs, kMaxConfigSize)) { close(cfg); close(dir); return false; }
    std::string json(static_cast<size_t>(cs.st_size), '\0');
    bool ok = read_all(cfg, json.data(), json.size()); close(cfg);
    std::string configured_dir;
    if (!ok || !json_string(json, "driverDir", configured_dir) ||
        !json_string(json, "driverName", driver_name) || configured_dir != root ||
        driver_name.empty() || driver_name.size() > 255 || driver_name.find('/') != std::string::npos ||
        driver_name.find("..") != std::string::npos) { close(dir); return false; }
    int lib = openat(dir, driver_name.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (lib < 0) { close(dir); return false; }
    struct stat ls{}; Elf64_Ehdr eh{};
    ok = safe_regular_root_file(lib, ls, kMaxDriverSize) &&
         ls.st_size >= static_cast<off_t>(sizeof(eh)) && read_all(lib, &eh, sizeof(eh)) &&
         memcmp(eh.e_ident, ELFMAG, SELFMAG) == 0 && eh.e_ident[EI_CLASS] == ELFCLASS64 &&
         eh.e_ident[EI_DATA] == ELFDATA2LSB && eh.e_type == ET_DYN && eh.e_machine == EM_AARCH64;
    close(lib); close(dir);
    if (!ok) return false;
    if (!get_native_library_dir(pkg, hook_dir)) return false;
    for (const char *name : kHookLibraries) {
        if (!copy_file_if_identical_or_absent(std::string(kModuleRoot) + name, hook_dir + "/" + name)) return false;
    }
    const std::string source = root + "/" + driver_name;
    if (!copy_driver_for_app(source, app_data, uid, gid, driver_dir)) return false;
    return true;
}
void companion_handler(int client) {
    uint8_t status = 0;
    int32_t uid = -1, gid = -1;
    std::string pkg, app_data, driver_name, driver_dir, hook_dir;
    bool ok = read_all(client, &uid, sizeof(uid)) && read_all(client, &gid, sizeof(gid)) &&
              read_string(client, pkg, 256) && read_string(client, app_data, 1024) &&
              uid >= 0 && gid >= 0 &&
              validate_and_prepare(pkg, app_data, static_cast<uid_t>(uid), static_cast<gid_t>(gid),
                                   driver_name, driver_dir, hook_dir);
    status = ok ? 1 : 0;
    write_all(client, &status, sizeof(status));
    if (ok) {
        ok = write_string(client, driver_name) && write_string(client, driver_dir) && write_string(client, hook_dir);
    }
    if (status) LOGI("Prepared per-app Vulkan driver for %s", pkg.c_str());
    else LOGW("No valid per-app Vulkan driver could be prepared for %s", pkg.c_str());
    close(client);
}
class NyawitersMBGModule final : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override { api_ = api; env_ = env; }
    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        if (!args || !args->nice_name || !args->app_data_dir) return;
        const char *name = env_->GetStringUTFChars(args->nice_name, nullptr);
        const char *data = env_->GetStringUTFChars(args->app_data_dir, nullptr);
        if (!name || !data) { if (name) env_->ReleaseStringUTFChars(args->nice_name, name); if (data) env_->ReleaseStringUTFChars(args->app_data_dir, data); return; }
        process_ = name; app_data_ = data;
        env_->ReleaseStringUTFChars(args->nice_name, name);
        env_->ReleaseStringUTFChars(args->app_data_dir, data);
        package_ = process_.substr(0, process_.find(':'));
        if (!valid_package(package_)) return;
        int fd = api_->connectCompanion();
        if (fd < 0) { LOGW("Root companion unavailable for %s", package_.c_str()); return; }
        int32_t uid = args->uid, gid = args->gid;
        bool sent = write_all(fd, &uid, sizeof(uid)) && write_all(fd, &gid, sizeof(gid)) &&
                    write_string(fd, package_) && write_string(fd, app_data_);
        uint8_t status = 0;
        bool ok = sent && read_all(fd, &status, sizeof(status)) && status == 1;
        if (ok) ok = read_string(fd, driver_name_, 255) && read_string(fd, driver_dir_, 1024) && read_string(fd, hook_dir_, 1024);
        close(fd);
        if (!ok) { LOGW("Per-app driver preparation failed for %s; native Vulkan remains unchanged", package_.c_str()); return; }
        void *handle = adrenotools_open_libvulkan(
            RTLD_NOW | RTLD_LOCAL, ADRENOTOOLS_DRIVER_CUSTOM, nullptr,
            hook_dir_.c_str(), driver_dir_.c_str(), driver_name_.c_str(), nullptr, nullptr);
        if (!handle) {
            LOGE("Per-app Vulkan loader hook failed for %s; stock loader remains available", package_.c_str());
            return;
        }
        driver_handle_ = handle;
        LOGI("Per-app Vulkan loader hook active for %s using %s", package_.c_str(), driver_name_.c_str());
    }
private:
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    void *driver_handle_ = nullptr;
    std::string package_, process_, app_data_, driver_name_, driver_dir_, hook_dir_;
};
}
REGISTER_ZYGISK_MODULE(NyawitersMBGModule)
REGISTER_ZYGISK_COMPANION(companion_handler)
