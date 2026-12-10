#include <zygisk.hpp>
#include <android/log.h>
#include <elf.h>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/socket.h>
#include <sys/types.h>
#include <link.h>
#include <unistd.h>
#include <cerrno>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>
#include <vector>

#define TAG "NyawitersMBG-Zygisk"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {
constexpr const char *kDriverRoot = "/data/adb/nyawitersmbg/drivers/";
constexpr uint32_t kMaxPackageLength = 256;
constexpr size_t kMaxConfigSize = 64 * 1024;
constexpr uint64_t kMaxDriverSize = 512ULL * 1024ULL * 1024ULL;

bool read_all(int fd, void *buffer, size_t length) {
    auto *p = static_cast<uint8_t *>(buffer);
    while (length) {
        ssize_t n = read(fd, p, length);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        p += n; length -= static_cast<size_t>(n);
    }
    return true;
}
bool write_all(int fd, const void *buffer, size_t length) {
    auto *p = static_cast<const uint8_t *>(buffer);
    while (length) {
        ssize_t n = write(fd, p, length);
        if (n < 0 && errno == EINTR) continue;
        if (n <= 0) return false;
        p += n; length -= static_cast<size_t>(n);
    }
    return true;
}
bool valid_package(const std::string &s) {
    if (s.empty() || s.size() > kMaxPackageLength) return false;
    bool segment = false;
    for (char c : s) {
        if (c == '.') { if (!segment) return false; segment = false; }
        else if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') ||
                 (c >= '0' && c <= '9') || c == '_') segment = true;
        else return false;
    }
    return segment;
}
// Strictly extracts one top-level JSON string property; duplicate keys are rejected.
bool json_string(const std::string &json, const std::string &wanted, std::string &value) {
    size_t i = 0; int depth = 0; bool found = false;
    while (i < json.size()) {
        if (json[i] == '"') {
            size_t start = ++i; std::string key; bool escaped = false;
            while (i < json.size()) {
                char c = json[i++];
                if (escaped) { if (c != '"' && c != '\\' && c != '/') return false; key += c; escaped = false; }
                else if (c == '\\') escaped = true;
                else if (c == '"') break;
                else key += c;
            }
            if (i >= json.size() || json[i-1] != '"') return false;
            size_t j = i; while (j < json.size() && (json[j] == ' ' || json[j] == '\n' || json[j] == '\r' || json[j] == '\t')) ++j;
            if (depth == 1 && j < json.size() && json[j] == ':' && key == wanted) {
                if (found) return false;
                ++j; while (j < json.size() && (json[j] == ' ' || json[j] == '\n' || json[j] == '\r' || json[j] == '\t')) ++j;
                if (j >= json.size() || json[j] != '"') return false;
                ++j; std::string out; bool esc = false;
                while (j < json.size()) {
                    char c = json[j++];
                    if (esc) { if (c == '"' || c == '\\' || c == '/') out += c; else return false; esc = false; }
                    else if (c == '\\') esc = true;
                    else if (c == '"') break;
                    else if (static_cast<unsigned char>(c) < 0x20) return false;
                    else out += c;
                }
                if (j > json.size() || (j == json.size() && json.back() != '"')) return false;
                value = out; found = true; i = j;
            }
        } else if (json[i] == '{') { ++depth; ++i; }
        else if (json[i] == '}') { --depth; if (depth < 0) return false; ++i; }
        else ++i;
    }
    return found && depth == 0;
}
bool validate_driver(const std::string &package_name, std::string &driver_name) {
    const std::string expected = std::string(kDriverRoot) + package_name;
    int dir = open(expected.c_str(), O_RDONLY | O_DIRECTORY | O_CLOEXEC | O_NOFOLLOW);
    if (dir < 0) return false;
    struct stat ds{};
    if (fstat(dir, &ds) != 0 || !S_ISDIR(ds.st_mode) || ds.st_uid != 0 ||
        (ds.st_mode & (S_IWGRP | S_IWOTH))) { close(dir); return false; }
    int cfg = openat(dir, "driver.json", O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (cfg < 0) { close(dir); return false; }
    struct stat cs{};
    if (fstat(cfg, &cs) != 0 || !S_ISREG(cs.st_mode) || cs.st_uid != 0 ||
        (cs.st_mode & (S_IWGRP | S_IWOTH)) || cs.st_size <= 0 ||
        static_cast<uint64_t>(cs.st_size) > kMaxConfigSize) {
        close(cfg); close(dir); return false;
    }
    std::string json(static_cast<size_t>(cs.st_size), '\0');
    bool ok = read_all(cfg, json.data(), json.size()); close(cfg);
    std::string driver_dir;
    if (!ok || !json_string(json, "driverDir", driver_dir) ||
        !json_string(json, "driverName", driver_name) || driver_dir != expected ||
        driver_name.empty() || driver_name.size() > 255 ||
        driver_name.find('/') != std::string::npos || driver_name.find("..") != std::string::npos ||
        driver_name.find('\0') != std::string::npos) { close(dir); return false; }
    int lib = openat(dir, driver_name.c_str(), O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (lib < 0) { close(dir); return false; }
    struct stat ls{}; unsigned char ident[EI_NIDENT]{};
    ok = fstat(lib, &ls) == 0 && S_ISREG(ls.st_mode) && ls.st_uid == 0 &&
         !(ls.st_mode & (S_IWGRP | S_IWOTH)) && ls.st_size >= static_cast<off_t>(sizeof(ElfW(Ehdr))) &&
         static_cast<uint64_t>(ls.st_size) <= kMaxDriverSize && read_all(lib, ident, sizeof(ident));
    if (ok) {
        ok = ident[EI_MAG0] == ELFMAG0 && ident[EI_MAG1] == ELFMAG1 &&
             ident[EI_MAG2] == ELFMAG2 && ident[EI_MAG3] == ELFMAG3 &&
             ident[EI_DATA] == ELFDATA2LSB;
#if defined(__aarch64__)
        ok = ok && ident[EI_CLASS] == ELFCLASS64;
#elif defined(__arm__)
        ok = ok && ident[EI_CLASS] == ELFCLASS32;
#elif defined(__x86_64__)
        ok = ok && ident[EI_CLASS] == ELFCLASS64;
#elif defined(__i386__)
        ok = ok && ident[EI_CLASS] == ELFCLASS32;
#endif
    }
    close(lib); close(dir); return ok;
}
void companion_handler(int client) {
    uint32_t length = 0; uint8_t status = 0;
    if (!read_all(client, &length, sizeof(length)) || length == 0 || length > kMaxPackageLength) {
        write_all(client, &status, sizeof(status)); close(client); return;
    }
    std::string package(length, '\0');
    if (!read_all(client, package.data(), package.size()) || !valid_package(package)) {
        write_all(client, &status, sizeof(status)); close(client); return;
    }
    std::string driver;
    status = validate_driver(package, driver) ? 1 : 0;
    write_all(client, &status, sizeof(status));
    if (status) LOGI("Validated per-app driver configuration for %s (%s)", package.c_str(), driver.c_str());
    else LOGW("No valid per-app driver configuration for %s", package.c_str());
    close(client);
}
class NyawitersMBGModule final : public zygisk::ModuleBase {
public:
    void onLoad(zygisk::Api *api, JNIEnv *env) override { api_ = api; env_ = env; }
    void preAppSpecialize(zygisk::AppSpecializeArgs *args) override {
        if (!args || !args->nice_name) return;
        const char *raw = env_->GetStringUTFChars(args->nice_name, nullptr);
        if (!raw) return;
        process_ = raw; env_->ReleaseStringUTFChars(args->nice_name, raw);
        package_ = process_.substr(0, process_.find(':'));
        if (!valid_package(package_)) return;
        int fd = api_->connectCompanion();
        if (fd < 0) { LOGW("Companion unavailable for %s", package_.c_str()); return; }
        uint32_t length = static_cast<uint32_t>(package_.size());
        uint8_t status = 0;
        bool ok = write_all(fd, &length, sizeof(length)) &&
                  write_all(fd, package_.data(), package_.size()) &&
                  read_all(fd, &status, sizeof(status));
        close(fd);
        config_valid_ = ok && status == 1;
        LOGI("Package=%s process=%s config_valid=%s", package_.c_str(), process_.c_str(), config_valid_ ? "true" : "false");
    }
    void postAppSpecialize(const zygisk::AppSpecializeArgs *) override {
        if (config_valid_) LOGI("Per-app driver configuration validated for %s; Vulkan loader redirection is not active in this build.", package_.c_str());
    }
private:
    zygisk::Api *api_ = nullptr;
    JNIEnv *env_ = nullptr;
    std::string package_, process_;
    bool config_valid_ = false;
};
}
REGISTER_ZYGISK_MODULE(NyawitersMBGModule)
REGISTER_ZYGISK_COMPANION(companion_handler)
