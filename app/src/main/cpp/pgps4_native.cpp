#include <jni.h>
#include <sys/utsname.h>
#include <sys/statvfs.h>
#include <sys/mman.h>
#include <unistd.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <errno.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <set>
#include <string>
#include <vector>

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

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

static std::string readArm64CpuFeatures() {
    FILE* fp = std::fopen("/proc/cpuinfo", "r");
    if (!fp) return "cpuinfo:unreadable";
    char line[1024];
    std::string rawFeatures;
    while (std::fgets(line, sizeof(line), fp) != nullptr) {
        if (std::strncmp(line, "Features", 8) == 0) {
            const char* colon = std::strchr(line, ':');
            if (colon != nullptr) {
                rawFeatures = std::string(" ") + (colon + 1) + " ";
            }
            break;
        }
    }
    std::fclose(fp);
    if (rawFeatures.empty()) return "cpuinfo:no_features_line";

    const char* wanted[] = {
        "asimd", "aes", "pmull", "sha2", "crc32", "atomics", "fphp", "asimddp", "flagm", "frint"
    };
    std::string found;
    for (const char* feat : wanted) {
        std::string token = std::string(" ") + feat + " ";
        if (rawFeatures.find(token) != std::string::npos ||
            rawFeatures.find(std::string(" ") + feat + "\n") != std::string::npos) {
            if (!found.empty()) found += ",";
            found += feat;
        }
    }
    return found.empty() ? "none" : found;
}

static const char* vkDeviceTypeName(VkPhysicalDeviceType type) {
    switch (type) {
        case VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU: return "Integrated";
        case VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU: return "Discrete";
        case VK_PHYSICAL_DEVICE_TYPE_VIRTUAL_GPU: return "Virtual";
        case VK_PHYSICAL_DEVICE_TYPE_CPU: return "CPU";
        default: return "Other";
    }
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
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeInspectJitAndCpu(JNIEnv* env, jobject /* thiz */) {
    long pageSize = sysconf(_SC_PAGESIZE);
    if (pageSize <= 0) pageSize = 4096;

    int wxOk = 0;
    int wxErr = 0;
    void* pWx = mmap(nullptr, static_cast<size_t>(pageSize), PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (pWx != MAP_FAILED) {
        if (mprotect(pWx, static_cast<size_t>(pageSize), PROT_READ | PROT_EXEC) == 0) {
            wxOk = 1;
        } else {
            wxErr = errno;
        }
        munmap(pWx, static_cast<size_t>(pageSize));
    } else {
        wxErr = errno;
    }

    int rwxOk = 0;
    int rwxErr = 0;
    void* pRwx = mmap(nullptr, static_cast<size_t>(pageSize), PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (pRwx != MAP_FAILED) {
        rwxOk = 1;
        munmap(pRwx, static_cast<size_t>(pageSize));
    } else {
        rwxErr = errno;
    }

    std::string cpuFeats = readArm64CpuFeatures();
    char buf[768];
    std::snprintf(
        buf,
        sizeof(buf),
        "JIT W^X(mprotect):%s(e:%d) | JIT RWX(mmap):%s(e:%d)\nARM64 ISA: %s",
        wxOk ? "OK" : "DENIED",
        wxErr,
        rwxOk ? "OK" : "DENIED",
        rwxErr,
        cpuFeats.c_str()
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

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeCheckMountNoExec(JNIEnv* env, jobject /* thiz */, jstring jPath) {
    if (jPath == nullptr) {
        return env->NewStringUTF("noexec:null");
    }
    const char* path = env->GetStringUTFChars(jPath, nullptr);
    if (path == nullptr) {
        return env->NewStringUTF("noexec:oom");
    }

    struct statvfs st{};
    char buf[160];
    if (statvfs(path, &st) != 0) {
        std::snprintf(buf, sizeof(buf), "statvfs_err(e:%d)", errno);
    } else {
#ifdef ST_NOEXEC
        bool noexec = (st.f_flag & ST_NOEXEC) != 0;
        std::snprintf(buf, sizeof(buf), "noexec=%d (flags=0x%lx)", noexec ? 1 : 0, static_cast<unsigned long>(st.f_flag));
#else
        std::snprintf(buf, sizeof(buf), "noexec=? (flags=0x%lx)", static_cast<unsigned long>(st.f_flag));
#endif
    }

    env->ReleaseStringUTFChars(jPath, path);
    return env->NewStringUTF(buf);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeInspectVulkan(JNIEnv* env, jobject /* thiz */) {
    void* vkLib = dlopen("libvulkan.so", RTLD_NOW);
    if (!vkLib) {
        return env->NewStringUTF("Vulkan:Unavailable (libvulkan.so not found)");
    }

    auto getProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vkLib, "vkGetInstanceProcAddr"));
    if (!getProc) {
        dlclose(vkLib);
        return env->NewStringUTF("Vulkan:Unavailable (no vkGetInstanceProcAddr)");
    }

    auto createInst = reinterpret_cast<PFN_vkCreateInstance>(getProc(nullptr, "vkCreateInstance"));
    if (!createInst) {
        dlclose(vkLib);
        return env->NewStringUTF("Vulkan:Unavailable (no vkCreateInstance)");
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "PGPS4";
    appInfo.applicationVersion = VK_MAKE_VERSION(0, 1, 0);
    appInfo.pEngineName = "PGPS4-Native";
    appInfo.engineVersion = VK_MAKE_VERSION(0, 1, 0);
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo createInfo{};
    createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    createInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult res = createInst(&createInfo, nullptr, &instance);
    if (res != VK_SUCCESS) {
        appInfo.apiVersion = VK_API_VERSION_1_0;
        res = createInst(&createInfo, nullptr, &instance);
    }
    if (res != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        dlclose(vkLib);
        char errBuf[128];
        std::snprintf(errBuf, sizeof(errBuf), "Vulkan:CreateInstanceFailed(%d)", static_cast<int>(res));
        return env->NewStringUTF(errBuf);
    }

    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(getProc(instance, "vkDestroyInstance"));
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(getProc(instance, "vkEnumeratePhysicalDevices"));
    auto getProps = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties>(getProc(instance, "vkGetPhysicalDeviceProperties"));
    auto getMemProps = reinterpret_cast<PFN_vkGetPhysicalDeviceMemoryProperties>(getProc(instance, "vkGetPhysicalDeviceMemoryProperties"));
    auto getQueueProps = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties>(getProc(instance, "vkGetPhysicalDeviceQueueFamilyProperties"));

    if (!enumDevs || !getProps || !getMemProps || !getQueueProps) {
        if (destroyInst) destroyInst(instance, nullptr);
        dlclose(vkLib);
        return env->NewStringUTF("Vulkan:MissingDeviceProcs");
    }

    uint32_t devCount = 0;
    enumDevs(instance, &devCount, nullptr);
    if (devCount == 0) {
        if (destroyInst) destroyInst(instance, nullptr);
        dlclose(vkLib);
        return env->NewStringUTF("Vulkan:NoPhysicalDevices");
    }

    std::vector<VkPhysicalDevice> devs(devCount);
    enumDevs(instance, &devCount, devs.data());

    VkPhysicalDeviceProperties props{};
    getProps(devs[0], &props);

    VkPhysicalDeviceMemoryProperties memProps{};
    getMemProps(devs[0], &memProps);
    unsigned long long deviceLocalMb = 0ULL;
    for (uint32_t i = 0; i < memProps.memoryHeapCount; ++i) {
        if ((memProps.memoryHeaps[i].flags & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0) {
            deviceLocalMb += static_cast<unsigned long long>(memProps.memoryHeaps[i].size) / (1024ULL * 1024ULL);
        }
    }

    uint32_t qCount = 0;
    getQueueProps(devs[0], &qCount, nullptr);
    std::vector<VkQueueFamilyProperties> queues(qCount);
    if (qCount > 0) {
        getQueueProps(devs[0], &qCount, queues.data());
    }
    bool hasGfx = false;
    bool hasCompute = false;
    bool hasTransfer = false;
    for (uint32_t i = 0; i < qCount; ++i) {
        if ((queues[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0) hasGfx = true;
        if ((queues[i].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0) hasCompute = true;
        if ((queues[i].queueFlags & VK_QUEUE_TRANSFER_BIT) != 0) hasTransfer = true;
    }

    char out[768];
    std::snprintf(
        out,
        sizeof(out),
        "Vulkan:OK | GPU:%s (%s)\nAPI:%u.%u.%u | Vendor:0x%04X | Driver:0x%08X\nDeviceLocalHeap:%lluMB | Queues:%u [G:%d C:%d T:%d] | GPUs:%u",
        props.deviceName,
        vkDeviceTypeName(props.deviceType),
        VK_VERSION_MAJOR(props.apiVersion),
        VK_VERSION_MINOR(props.apiVersion),
        VK_VERSION_PATCH(props.apiVersion),
        props.vendorID,
        props.driverVersion,
        deviceLocalMb,
        qCount,
        hasGfx ? 1 : 0,
        hasCompute ? 1 : 0,
        hasTransfer ? 1 : 0,
        devCount
    );

    if (destroyInst) destroyInst(instance, nullptr);
    dlclose(vkLib);
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeInspectVulkanPs4Compat(JNIEnv* env, jobject /* thiz */) {
    void* vkLib = dlopen("libvulkan.so", RTLD_NOW);
    if (!vkLib) return env->NewStringUTF("PS4-Vulkan:Unavailable");

    auto getProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vkLib, "vkGetInstanceProcAddr"));
    auto createInst = getProc ? reinterpret_cast<PFN_vkCreateInstance>(getProc(nullptr, "vkCreateInstance")) : nullptr;
    if (!createInst) {
        dlclose(vkLib);
        return env->NewStringUTF("PS4-Vulkan:NoCreateInstance");
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "PGPS4";
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo createInfo{};
    createInfo.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    createInfo.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    if (createInst(&createInfo, nullptr, &instance) != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        dlclose(vkLib);
        return env->NewStringUTF("PS4-Vulkan:InstanceFailed");
    }

    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(getProc(instance, "vkDestroyInstance"));
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(getProc(instance, "vkEnumeratePhysicalDevices"));
    auto getFeats = reinterpret_cast<PFN_vkGetPhysicalDeviceFeatures>(getProc(instance, "vkGetPhysicalDeviceFeatures"));
    auto enumExts = reinterpret_cast<PFN_vkEnumerateDeviceExtensionProperties>(getProc(instance, "vkEnumerateDeviceExtensionProperties"));

    if (!enumDevs || !getFeats || !enumExts) {
        if (destroyInst) destroyInst(instance, nullptr);
        dlclose(vkLib);
        return env->NewStringUTF("PS4-Vulkan:MissingProcs");
    }

    uint32_t devCount = 0;
    enumDevs(instance, &devCount, nullptr);
    if (devCount == 0) {
        if (destroyInst) destroyInst(instance, nullptr);
        dlclose(vkLib);
        return env->NewStringUTF("PS4-Vulkan:NoDevices");
    }

    std::vector<VkPhysicalDevice> devs(devCount);
    enumDevs(instance, &devCount, devs.data());

    VkPhysicalDeviceFeatures f{};
    getFeats(devs[0], &f);

    uint32_t extCount = 0;
    enumExts(devs[0], nullptr, &extCount, nullptr);
    std::vector<VkExtensionProperties> extProps(extCount);
    if (extCount > 0) {
        enumExts(devs[0], nullptr, &extCount, extProps.data());
    }
    std::set<std::string> exts;
    for (const auto& ep : extProps) {
        exts.insert(ep.extensionName);
    }

    auto hasExt = [&](const char* name) -> int {
        return exts.find(name) != exts.end() ? 1 : 0;
    };

    char out[1024];
    std::snprintf(
        out,
        sizeof(out),
        "Features: BCn:%d Geom:%d Tess:%d IndBlend:%d LogicOp:%d DepthClamp:%d Wire:%d Aniso:%d Int64:%d Int16:%d\n"
        "Exts(%u): Swap:%d DynRend:%d ExtDyn:%d PushDesc:%d BorderCol:%d StencilExp:%d Timeline:%d BDA:%d Robust2:%d ColWrite:%d",
        f.textureCompressionBC ? 1 : 0,
        f.geometryShader ? 1 : 0,
        f.tessellationShader ? 1 : 0,
        f.independentBlend ? 1 : 0,
        f.logicOp ? 1 : 0,
        f.depthClamp ? 1 : 0,
        f.fillModeNonSolid ? 1 : 0,
        f.samplerAnisotropy ? 1 : 0,
        f.shaderInt64 ? 1 : 0,
        f.shaderInt16 ? 1 : 0,
        extCount,
        hasExt("VK_KHR_swapchain"),
        hasExt("VK_KHR_dynamic_rendering"),
        hasExt("VK_EXT_extended_dynamic_state"),
        hasExt("VK_KHR_push_descriptor"),
        hasExt("VK_EXT_custom_border_color"),
        hasExt("VK_EXT_shader_stencil_export"),
        hasExt("VK_KHR_timeline_semaphore"),
        hasExt("VK_KHR_buffer_device_address"),
        hasExt("VK_EXT_robustness2"),
        hasExt("VK_EXT_color_write_enable")
    );

    if (destroyInst) destroyInst(instance, nullptr);
    dlclose(vkLib);
    return env->NewStringUTF(out);
}
