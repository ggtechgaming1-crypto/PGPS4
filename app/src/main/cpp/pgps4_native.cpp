#include <jni.h>
#include <sys/utsname.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>

static const char* checkDevNode(const char* path) {
    int fd = open(path, O_RDONLY);
    int err = (fd < 0) ? errno : 0;
    if (fd >= 0) {
        close(fd);
        return "ok";
    }
    if (err == EACCES) return "eacces";
    if (err == ENOENT) return "enoent";
    return "err";
}

static long readMemInfoKb(const char* key) {
    FILE* fp = std::fopen("/proc/meminfo", "r");
    if (!fp) return -1L;
    char line[256];
    long valKb = -1L;
    size_t keyLen = std::strlen(key);
    while (std::fgets(line, sizeof(line), fp) != nullptr) {
        if (std::strncmp(line, key, keyLen) == 0) {
            char* p = line + keyLen;
            while (*p == ' ' || *p == '\t' || *p == ':') ++p;
            valKb = std::strtol(p, nullptr, 10);
            break;
        }
    }
    std::fclose(fp);
    return valKb;
}

static int countProcSelfMaps() {
    FILE* fp = std::fopen("/proc/self/maps", "r");
    if (!fp) return -1;
    char buf[512];
    int lines = 0;
    while (std::fgets(buf, sizeof(buf), fp) != nullptr) {
        ++lines;
    }
    std::fclose(fp);
    return lines;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeInspectSystem(JNIEnv* env, jobject /* thiz */) {
    struct utsname uts{};
    const char* machine = "unknown";
    const char* release = "unknown";
    if (uname(&uts) == 0) {
        machine = uts.machine;
        release = uts.release;
    }

    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores < 0) cores = 0;

    long pageSize = sysconf(_SC_PAGESIZE);
    int mapsCount = countProcSelfMaps();

    long memTotalMb = readMemInfoKb("MemTotal") / 1024L;
    long memAvailMb = readMemInfoKb("MemAvailable") / 1024L;

    const char* ashmem = checkDevNode("/dev/ashmem");
    const char* shm = checkDevNode("/dev/shm");

    char buf[768];
    std::snprintf(
        buf,
        sizeof(buf),
        "Native:OK | %s (%ldc, pg:%ldB, maps:%d) | RAM:%ld/%ldMB | ashmem:%s | shm:%s | k:%s",
        machine,
        cores,
        pageSize,
        mapsCount,
        memAvailMb,
        memTotalMb,
        ashmem,
        shm,
        release
    );
    return env->NewStringUTF(buf);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeCheckExecutable(JNIEnv* env, jobject /* thiz */, jstring jPath) {
    if (jPath == nullptr) {
        return env->NewStringUTF("path:null");
    }
    const char* path = env->GetStringUTFChars(jPath, nullptr);
    if (path == nullptr) {
        return env->NewStringUTF("path:oom");
    }

    int exists = access(path, F_OK);
    int readable = access(path, R_OK);
    int exec = access(path, X_OK);

    char buf[320];
    std::snprintf(
        buf,
        sizeof(buf),
        "exists=%d(e:%d) read=%d(e:%d) exec=%d(e:%d)",
        exists == 0 ? 1 : 0, exists == 0 ? 0 : errno,
        readable == 0 ? 1 : 0, readable == 0 ? 0 : errno,
        exec == 0 ? 1 : 0, exec == 0 ? 0 : errno
    );

    env->ReleaseStringUTFChars(jPath, path);
    return env->NewStringUTF(buf);
}
