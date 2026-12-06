#include <jni.h>
#include <sys/utsname.h>
#include <unistd.h>
#include <fcntl.h>
#include <errno.h>
#include <cstdio>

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

    int ashmemFd = open("/dev/ashmem", O_RDONLY);
    int ashmemErrno = (ashmemFd < 0) ? errno : 0;
    if (ashmemFd >= 0) {
        close(ashmemFd);
    }

    const char* ashmemStatus = (ashmemFd >= 0)
        ? "ok"
        : (ashmemErrno == EACCES ? "eacces" : (ashmemErrno == ENOENT ? "enoent" : "err"));

    char buf[512];
    std::snprintf(
        buf,
        sizeof(buf),
        "Native:OK | Arch:%s | Cores:%ld | Kernel:%s | ashmem:%s",
        machine,
        cores,
        release,
        ashmemStatus
    );
    return env->NewStringUTF(buf);
}
