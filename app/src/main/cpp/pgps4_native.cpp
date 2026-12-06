#include <jni.h>
#include <android/native_window_jni.h>
#include <sys/utsname.h>
#include <sys/statvfs.h>
#include <sys/mman.h>
#include <signal.h>
#include <unistd.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <errno.h>
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <cstdint>
#include <atomic>
#include <chrono>
#include <mutex>
#include <set>
#include <string>
#include <thread>
#include <vector>

#define VK_USE_PLATFORM_ANDROID_KHR
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

// Global state for continuous Vulkan RenderPass loop
static std::mutex gRenderLifecycleMutex;
static std::mutex gRenderStatsMutex;
static std::atomic<bool> gRenderRunning{false};
static std::thread gRenderThread;
static std::string gRenderStats = "Loop:Idle";

// Native OrbisPad shared state (PS4 libScePad wire format)
struct NativeOrbisPadPacket {
    uint32_t buttons = 0;
    uint8_t lx = 128;
    uint8_t ly = 128;
    uint8_t rx = 128;
    uint8_t ry = 128;
    uint8_t l2 = 0;
    uint8_t r2 = 0;
    uint64_t packetCount = 0;
};
static std::mutex gPadMutex;
static NativeOrbisPadPacket gPadState{};

// Fastmem SIGSEGV watchpoint trap test state
static std::mutex gFastmemMutex;
static void* volatile gTrapPage = nullptr;
static volatile size_t gTrapPageSize = 0;
static volatile sig_atomic_t gTrapHitCount = 0;
static struct sigaction gOldSegvAction{};

static void fastmemSegvHandler(int sig, siginfo_t* info, void* uctx) {
    void* base = gTrapPage;
    size_t sz = gTrapPageSize;
    if (base != nullptr && sz > 0 && info != nullptr) {
        uintptr_t addr = reinterpret_cast<uintptr_t>(info->si_addr);
        uintptr_t start = reinterpret_cast<uintptr_t>(base);
        if (addr >= start && addr < start + sz) {
            if (mprotect(base, sz, PROT_READ | PROT_WRITE) == 0) {
                gTrapHitCount = gTrapHitCount + 1;
                return;
            }
        }
    }
    if ((gOldSegvAction.sa_flags & SA_SIGINFO) != 0 && gOldSegvAction.sa_sigaction != nullptr) {
        gOldSegvAction.sa_sigaction(sig, info, uctx);
    } else if (gOldSegvAction.sa_handler != SIG_DFL && gOldSegvAction.sa_handler != SIG_IGN && gOldSegvAction.sa_handler != nullptr) {
        gOldSegvAction.sa_handler(sig);
    } else {
        signal(sig, SIG_DFL);
        raise(sig);
    }
}

static void setRenderStats(const std::string& text) {
    std::lock_guard<std::mutex> lock(gRenderStatsMutex);
    gRenderStats = text;
}

static std::string getRenderStats() {
    std::lock_guard<std::mutex> lock(gRenderStatsMutex);
    return gRenderStats;
}

static void stopVulkanLoopInternal() {
    std::lock_guard<std::mutex> lock(gRenderLifecycleMutex);
    gRenderRunning.store(false);
    if (gRenderThread.joinable()) {
        gRenderThread.join();
    }
}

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

static bool tryReserveVirtualBytes(size_t bytes) {
    void* p = mmap(nullptr, bytes, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (p == MAP_FAILED) return false;
    munmap(p, bytes);
    return true;
}

static bool tryHighVaHint(uintptr_t hintAddr, size_t pageSize) {
    void* p = mmap(reinterpret_cast<void*>(hintAddr), pageSize, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (p == MAP_FAILED) return false;
    bool highOk = reinterpret_cast<uintptr_t>(p) >= hintAddr;
    munmap(p, pageSize);
    return highOk;
}

static uint32_t findVkMemoryType(
    const VkPhysicalDeviceMemoryProperties& memProps,
    uint32_t typeBits,
    VkMemoryPropertyFlags requiredFlags
) {
    for (uint32_t i = 0; i < memProps.memoryTypeCount; ++i) {
        if ((typeBits & (1U << i)) != 0 &&
            (memProps.memoryTypes[i].propertyFlags & requiredFlags) == requiredFlags) {
            return i;
        }
    }
    return UINT32_MAX;
}

static void vulkanLoopWorker(ANativeWindow* nativeWin) {
    void* vkLib = dlopen("libvulkan.so", RTLD_NOW);
    if (!vkLib) {
        setRenderStats("LoopErr:NoLibVulkan");
        ANativeWindow_release(nativeWin);
        gRenderRunning.store(false);
        return;
    }

    auto getInstProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vkLib, "vkGetInstanceProcAddr"));
    auto createInst = getInstProc ? reinterpret_cast<PFN_vkCreateInstance>(getInstProc(nullptr, "vkCreateInstance")) : nullptr;
    if (!createInst) {
        setRenderStats("LoopErr:NoCreateInstance");
        dlclose(vkLib);
        ANativeWindow_release(nativeWin);
        gRenderRunning.store(false);
        return;
    }

    const char* instExts[] = {
        VK_KHR_SURFACE_EXTENSION_NAME,
        VK_KHR_ANDROID_SURFACE_EXTENSION_NAME
    };

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "PGPS4-RenderPassLoop";
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instCi{};
    instCi.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instCi.pApplicationInfo = &appInfo;
    instCi.enabledExtensionCount = 2;
    instCi.ppEnabledExtensionNames = instExts;

    VkInstance instance = VK_NULL_HANDLE;
    VkResult res = createInst(&instCi, nullptr, &instance);
    if (res != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        setRenderStats("LoopErr:Instance(" + std::to_string(static_cast<int>(res)) + ")");
        dlclose(vkLib);
        ANativeWindow_release(nativeWin);
        gRenderRunning.store(false);
        return;
    }

    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(getInstProc(instance, "vkDestroyInstance"));
    auto createAndroidSurface = reinterpret_cast<PFN_vkCreateAndroidSurfaceKHR>(getInstProc(instance, "vkCreateAndroidSurfaceKHR"));
    auto destroySurface = reinterpret_cast<PFN_vkDestroySurfaceKHR>(getInstProc(instance, "vkDestroySurfaceKHR"));
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(getInstProc(instance, "vkEnumeratePhysicalDevices"));
    auto getQProps = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties>(getInstProc(instance, "vkGetPhysicalDeviceQueueFamilyProperties"));
    auto getSurfSupport = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceSupportKHR>(getInstProc(instance, "vkGetPhysicalDeviceSurfaceSupportKHR"));
    auto getSurfCaps = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR>(getInstProc(instance, "vkGetPhysicalDeviceSurfaceCapabilitiesKHR"));
    auto getSurfFormats = reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceFormatsKHR>(getInstProc(instance, "vkGetPhysicalDeviceSurfaceFormatsKHR"));
    auto createDev = reinterpret_cast<PFN_vkCreateDevice>(getInstProc(instance, "vkCreateDevice"));
    auto getDevProc = reinterpret_cast<PFN_vkGetDeviceProcAddr>(getInstProc(instance, "vkGetDeviceProcAddr"));

    VkSurfaceKHR surface = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkRenderPass renderPass = VK_NULL_HANDLE;
    std::vector<VkImageView> imageViews;
    std::vector<VkFramebuffer> framebuffers;
    VkCommandPool cmdPool = VK_NULL_HANDLE;
    VkSemaphore imgAvailSem = VK_NULL_HANDLE;
    VkSemaphore renderDoneSem = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;

    PFN_vkDestroyDevice destroyDev = nullptr;
    PFN_vkDeviceWaitIdle devWaitIdle = nullptr;
    PFN_vkDestroySwapchainKHR destroySwapchain = nullptr;
    PFN_vkDestroyImageView destroyImageView = nullptr;
    PFN_vkDestroyRenderPass destroyRenderPass = nullptr;
    PFN_vkDestroyFramebuffer destroyFramebuffer = nullptr;
    PFN_vkDestroyCommandPool destroyCmdPool = nullptr;
    PFN_vkDestroySemaphore destroySem = nullptr;
    PFN_vkDestroyFence destroyFence = nullptr;

    do {
        if (!createAndroidSurface || !destroySurface || !enumDevs || !getQProps ||
            !getSurfSupport || !getSurfCaps || !getSurfFormats || !createDev || !getDevProc) {
            setRenderStats("LoopErr:MissingInstanceProcs");
            break;
        }

        VkAndroidSurfaceCreateInfoKHR surfCi{};
        surfCi.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
        surfCi.window = nativeWin;
        if (createAndroidSurface(instance, &surfCi, nullptr, &surface) != VK_SUCCESS || surface == VK_NULL_HANDLE) {
            setRenderStats("LoopErr:CreateSurface");
            break;
        }

        uint32_t devCount = 0;
        enumDevs(instance, &devCount, nullptr);
        if (devCount == 0) {
            setRenderStats("LoopErr:NoDevice");
            break;
        }
        std::vector<VkPhysicalDevice> devs(devCount);
        enumDevs(instance, &devCount, devs.data());
        VkPhysicalDevice physDev = devs[0];

        uint32_t qCount = 0;
        getQProps(physDev, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        if (qCount > 0) getQProps(physDev, &qCount, qProps.data());

        uint32_t gfxQueueIdx = UINT32_MAX;
        for (uint32_t i = 0; i < qCount; ++i) {
            VkBool32 canPresent = VK_FALSE;
            getSurfSupport(physDev, i, surface, &canPresent);
            if ((qProps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0 && canPresent == VK_TRUE) {
                gfxQueueIdx = i;
                break;
            }
        }
        if (gfxQueueIdx == UINT32_MAX) {
            setRenderStats("LoopErr:NoPresentQueue");
            break;
        }

        VkSurfaceCapabilitiesKHR caps{};
        getSurfCaps(physDev, surface, &caps);

        uint32_t fmtCount = 0;
        getSurfFormats(physDev, surface, &fmtCount, nullptr);
        if (fmtCount == 0) {
            setRenderStats("LoopErr:NoFormats");
            break;
        }
        std::vector<VkSurfaceFormatKHR> fmts(fmtCount);
        getSurfFormats(physDev, surface, &fmtCount, fmts.data());
        VkSurfaceFormatKHR chosenFmt = fmts[0];
        for (const auto& f : fmts) {
            if (f.format == VK_FORMAT_R8G8B8A8_UNORM) {
                chosenFmt = f;
                break;
            }
        }

        VkExtent2D extent = caps.currentExtent;
        if (extent.width == 0xFFFFFFFFU || extent.width == 0U || extent.height == 0U) {
            int32_t w = ANativeWindow_getWidth(nativeWin);
            int32_t h = ANativeWindow_getHeight(nativeWin);
            extent.width = (w > 0) ? static_cast<uint32_t>(w) : caps.minImageExtent.width;
            extent.height = (h > 0) ? static_cast<uint32_t>(h) : caps.minImageExtent.height;
        }

        float qPrio = 1.0f;
        VkDeviceQueueCreateInfo qCi{};
        qCi.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qCi.queueFamilyIndex = gfxQueueIdx;
        qCi.queueCount = 1;
        qCi.pQueuePriorities = &qPrio;

        const char* devExts[] = { VK_KHR_SWAPCHAIN_EXTENSION_NAME };
        VkDeviceCreateInfo devCi{};
        devCi.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        devCi.queueCreateInfoCount = 1;
        devCi.pQueueCreateInfos = &qCi;
        devCi.enabledExtensionCount = 1;
        devCi.ppEnabledExtensionNames = devExts;

        if (createDev(physDev, &devCi, nullptr, &device) != VK_SUCCESS || device == VK_NULL_HANDLE) {
            setRenderStats("LoopErr:CreateDevice");
            break;
        }

        destroyDev = reinterpret_cast<PFN_vkDestroyDevice>(getDevProc(device, "vkDestroyDevice"));
        devWaitIdle = reinterpret_cast<PFN_vkDeviceWaitIdle>(getDevProc(device, "vkDeviceWaitIdle"));
        auto getDevQueue = reinterpret_cast<PFN_vkGetDeviceQueue>(getDevProc(device, "vkGetDeviceQueue"));
        auto createSwap = reinterpret_cast<PFN_vkCreateSwapchainKHR>(getDevProc(device, "vkCreateSwapchainKHR"));
        destroySwapchain = reinterpret_cast<PFN_vkDestroySwapchainKHR>(getDevProc(device, "vkDestroySwapchainKHR"));
        auto getSwapImages = reinterpret_cast<PFN_vkGetSwapchainImagesKHR>(getDevProc(device, "vkGetSwapchainImagesKHR"));
        auto createImageView = reinterpret_cast<PFN_vkCreateImageView>(getDevProc(device, "vkCreateImageView"));
        destroyImageView = reinterpret_cast<PFN_vkDestroyImageView>(getDevProc(device, "vkDestroyImageView"));
        auto createRenderPass = reinterpret_cast<PFN_vkCreateRenderPass>(getDevProc(device, "vkCreateRenderPass"));
        destroyRenderPass = reinterpret_cast<PFN_vkDestroyRenderPass>(getDevProc(device, "vkDestroyRenderPass"));
        auto createFramebuffer = reinterpret_cast<PFN_vkCreateFramebuffer>(getDevProc(device, "vkCreateFramebuffer"));
        destroyFramebuffer = reinterpret_cast<PFN_vkDestroyFramebuffer>(getDevProc(device, "vkDestroyFramebuffer"));
        auto acquireImg = reinterpret_cast<PFN_vkAcquireNextImageKHR>(getDevProc(device, "vkAcquireNextImageKHR"));
        auto queuePresent = reinterpret_cast<PFN_vkQueuePresentKHR>(getDevProc(device, "vkQueuePresentKHR"));
        auto createPool = reinterpret_cast<PFN_vkCreateCommandPool>(getDevProc(device, "vkCreateCommandPool"));
        destroyCmdPool = reinterpret_cast<PFN_vkDestroyCommandPool>(getDevProc(device, "vkDestroyCommandPool"));
        auto allocCmd = reinterpret_cast<PFN_vkAllocateCommandBuffers>(getDevProc(device, "vkAllocateCommandBuffers"));
        auto resetCmd = reinterpret_cast<PFN_vkResetCommandBuffer>(getDevProc(device, "vkResetCommandBuffer"));
        auto beginCmd = reinterpret_cast<PFN_vkBeginCommandBuffer>(getDevProc(device, "vkBeginCommandBuffer"));
        auto endCmd = reinterpret_cast<PFN_vkEndCommandBuffer>(getDevProc(device, "vkEndCommandBuffer"));
        auto beginRp = reinterpret_cast<PFN_vkCmdBeginRenderPass>(getDevProc(device, "vkCmdBeginRenderPass"));
        auto clearAtts = reinterpret_cast<PFN_vkCmdClearAttachments>(getDevProc(device, "vkCmdClearAttachments"));
        auto endRp = reinterpret_cast<PFN_vkCmdEndRenderPass>(getDevProc(device, "vkCmdEndRenderPass"));
        auto queueSubmit = reinterpret_cast<PFN_vkQueueSubmit>(getDevProc(device, "vkQueueSubmit"));
        auto createSem = reinterpret_cast<PFN_vkCreateSemaphore>(getDevProc(device, "vkCreateSemaphore"));
        destroySem = reinterpret_cast<PFN_vkDestroySemaphore>(getDevProc(device, "vkDestroySemaphore"));
        auto createFnc = reinterpret_cast<PFN_vkCreateFence>(getDevProc(device, "vkCreateFence"));
        destroyFence = reinterpret_cast<PFN_vkDestroyFence>(getDevProc(device, "vkDestroyFence"));
        auto waitFnc = reinterpret_cast<PFN_vkWaitForFences>(getDevProc(device, "vkWaitForFences"));
        auto resetFnc = reinterpret_cast<PFN_vkResetFences>(getDevProc(device, "vkResetFences"));

        if (!getDevQueue || !createSwap || !getSwapImages || !createImageView || !createRenderPass ||
            !createFramebuffer || !acquireImg || !queuePresent || !createPool || !allocCmd ||
            !resetCmd || !beginCmd || !endCmd || !beginRp || !clearAtts || !endRp ||
            !queueSubmit || !createSem || !createFnc || !waitFnc || !resetFnc) {
            setRenderStats("LoopErr:MissingDeviceProcs");
            break;
        }

        VkQueue gfxQueue = VK_NULL_HANDLE;
        getDevQueue(device, gfxQueueIdx, 0, &gfxQueue);

        VkCompositeAlphaFlagBitsKHR compAlpha = VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
        if ((caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR) != 0) {
            compAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
        } else if ((caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR) != 0) {
            compAlpha = VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
        }

        uint32_t imgCount = caps.minImageCount;
        if (caps.maxImageCount == 0 || imgCount + 1 <= caps.maxImageCount) {
            imgCount += 1;
        }

        VkSwapchainCreateInfoKHR scCi{};
        scCi.sType = VK_STRUCTURE_TYPE_SWAPCHAIN_CREATE_INFO_KHR;
        scCi.surface = surface;
        scCi.minImageCount = imgCount;
        scCi.imageFormat = chosenFmt.format;
        scCi.imageColorSpace = chosenFmt.colorSpace;
        scCi.imageExtent = extent;
        scCi.imageArrayLayers = 1;
        scCi.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT;
        scCi.imageSharingMode = VK_SHARING_MODE_EXCLUSIVE;
        scCi.preTransform = caps.currentTransform;
        scCi.compositeAlpha = compAlpha;
        scCi.presentMode = VK_PRESENT_MODE_FIFO_KHR;
        scCi.clipped = VK_TRUE;

        if (createSwap(device, &scCi, nullptr, &swapchain) != VK_SUCCESS || swapchain == VK_NULL_HANDLE) {
            setRenderStats("LoopErr:CreateSwapchain");
            break;
        }

        uint32_t actualImgs = 0;
        getSwapImages(device, swapchain, &actualImgs, nullptr);
        std::vector<VkImage> swapImages(actualImgs);
        if (actualImgs > 0) getSwapImages(device, swapchain, &actualImgs, swapImages.data());

        VkAttachmentDescription colorAtt{};
        colorAtt.format = chosenFmt.format;
        colorAtt.samples = VK_SAMPLE_COUNT_1_BIT;
        colorAtt.loadOp = VK_ATTACHMENT_LOAD_OP_CLEAR;
        colorAtt.storeOp = VK_ATTACHMENT_STORE_OP_STORE;
        colorAtt.stencilLoadOp = VK_ATTACHMENT_LOAD_OP_DONT_CARE;
        colorAtt.stencilStoreOp = VK_ATTACHMENT_STORE_OP_DONT_CARE;
        colorAtt.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
        colorAtt.finalLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;

        VkAttachmentReference colorRef{};
        colorRef.attachment = 0;
        colorRef.layout = VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL;

        VkSubpassDescription subpass{};
        subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        subpass.colorAttachmentCount = 1;
        subpass.pColorAttachments = &colorRef;

        VkSubpassDependency dep{};
        dep.srcSubpass = VK_SUBPASS_EXTERNAL;
        dep.dstSubpass = 0;
        dep.srcStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dep.dstStageMask = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
        dep.srcAccessMask = 0;
        dep.dstAccessMask = VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT;

        VkRenderPassCreateInfo rpCi{};
        rpCi.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
        rpCi.attachmentCount = 1;
        rpCi.pAttachments = &colorAtt;
        rpCi.subpassCount = 1;
        rpCi.pSubpasses = &subpass;
        rpCi.dependencyCount = 1;
        rpCi.pDependencies = &dep;

        if (createRenderPass(device, &rpCi, nullptr, &renderPass) != VK_SUCCESS || renderPass == VK_NULL_HANDLE) {
            setRenderStats("LoopErr:RenderPass");
            break;
        }

        bool fbOk = true;
        imageViews.resize(actualImgs, VK_NULL_HANDLE);
        framebuffers.resize(actualImgs, VK_NULL_HANDLE);
        for (uint32_t i = 0; i < actualImgs; ++i) {
            VkImageViewCreateInfo ivCi{};
            ivCi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
            ivCi.image = swapImages[i];
            ivCi.viewType = VK_IMAGE_VIEW_TYPE_2D;
            ivCi.format = chosenFmt.format;
            ivCi.subresourceRange.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            ivCi.subresourceRange.baseMipLevel = 0;
            ivCi.subresourceRange.levelCount = 1;
            ivCi.subresourceRange.baseArrayLayer = 0;
            ivCi.subresourceRange.layerCount = 1;
            if (createImageView(device, &ivCi, nullptr, &imageViews[i]) != VK_SUCCESS) {
                fbOk = false;
                break;
            }

            VkFramebufferCreateInfo fbCi{};
            fbCi.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
            fbCi.renderPass = renderPass;
            fbCi.attachmentCount = 1;
            fbCi.pAttachments = &imageViews[i];
            fbCi.width = extent.width;
            fbCi.height = extent.height;
            fbCi.layers = 1;
            if (createFramebuffer(device, &fbCi, nullptr, &framebuffers[i]) != VK_SUCCESS) {
                fbOk = false;
                break;
            }
        }
        if (!fbOk) {
            setRenderStats("LoopErr:Framebuffer");
            break;
        }

        VkCommandPoolCreateInfo poolCi{};
        poolCi.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        poolCi.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
        poolCi.queueFamilyIndex = gfxQueueIdx;
        if (createPool(device, &poolCi, nullptr, &cmdPool) != VK_SUCCESS) {
            setRenderStats("LoopErr:CmdPool");
            break;
        }

        VkCommandBuffer cmdBuf = VK_NULL_HANDLE;
        VkCommandBufferAllocateInfo allocInfo{};
        allocInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        allocInfo.commandPool = cmdPool;
        allocInfo.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        allocInfo.commandBufferCount = 1;
        if (allocCmd(device, &allocInfo, &cmdBuf) != VK_SUCCESS) {
            setRenderStats("LoopErr:AllocCmd");
            break;
        }

        VkSemaphoreCreateInfo semCi{};
        semCi.sType = VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO;
        createSem(device, &semCi, nullptr, &imgAvailSem);
        createSem(device, &semCi, nullptr, &renderDoneSem);

        VkFenceCreateInfo fenceCi{};
        fenceCi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        createFnc(device, &fenceCi, nullptr, &fence);

        uint64_t totalFrames = 0;
        uint64_t windowFrames = 0;
        auto windowStart = std::chrono::steady_clock::now();
        float phase = 0.0f;

        setRenderStats("RenderPass:Running (" + std::to_string(extent.width) + "x" + std::to_string(extent.height) + ")");

        while (gRenderRunning.load()) {
            uint32_t imgIdx = 0;
            res = acquireImg(device, swapchain, 100000000ULL, imgAvailSem, VK_NULL_HANDLE, &imgIdx);
            if (res == VK_TIMEOUT || res == VK_NOT_READY) {
                continue;
            }
            if (res != VK_SUCCESS && res != VK_SUBOPTIMAL_KHR) {
                break;
            }

            resetCmd(cmdBuf, 0);
            VkCommandBufferBeginInfo beginInfo{};
            beginInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
            beginInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
            beginCmd(cmdBuf, &beginInfo);

            phase += 0.05f;
            VkClearValue bgClear{};
            bgClear.color.float32[0] = 0.06f;
            bgClear.color.float32[1] = 0.11f;
            bgClear.color.float32[2] = 0.18f;
            bgClear.color.float32[3] = 1.0f;

            VkRenderPassBeginInfo rpBegin{};
            rpBegin.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
            rpBegin.renderPass = renderPass;
            rpBegin.framebuffer = framebuffers[imgIdx];
            rpBegin.renderArea.offset = {0, 0};
            rpBegin.renderArea.extent = extent;
            rpBegin.clearValueCount = 1;
            rpBegin.pClearValues = &bgClear;

            beginRp(cmdBuf, &rpBegin, VK_SUBPASS_CONTENTS_INLINE);

            uint32_t boxW = std::max(24U, extent.width / 5U);
            uint32_t boxH = std::max(24U, (extent.height * 3U) / 5U);
            uint32_t maxX = (extent.width > boxW) ? (extent.width - boxW) : 0U;
            float normX = 0.5f + 0.5f * std::sin(phase);
            int32_t posX = static_cast<int32_t>(normX * static_cast<float>(maxX));
            int32_t posY = static_cast<int32_t>((extent.height > boxH) ? ((extent.height - boxH) / 2U) : 0U);

            VkClearAttachment boxAtt{};
            boxAtt.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            boxAtt.colorAttachment = 0;
            boxAtt.clearValue.color.float32[0] = 0.15f + 0.20f * std::sin(phase);
            boxAtt.clearValue.color.float32[1] = 0.65f + 0.25f * std::cos(phase);
            boxAtt.clearValue.color.float32[2] = 0.85f;
            boxAtt.clearValue.color.float32[3] = 1.0f;

            VkClearRect boxRect{};
            boxRect.rect.offset = {posX, posY};
            boxRect.rect.extent = {boxW, boxH};
            boxRect.baseArrayLayer = 0;
            boxRect.layerCount = 1;

            clearAtts(cmdBuf, 1, &boxAtt, 1, &boxRect);
            endRp(cmdBuf);
            endCmd(cmdBuf);

            VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            VkSubmitInfo submitInfo{};
            submitInfo.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
            submitInfo.waitSemaphoreCount = 1;
            submitInfo.pWaitSemaphores = &imgAvailSem;
            submitInfo.pWaitDstStageMask = &waitStage;
            submitInfo.commandBufferCount = 1;
            submitInfo.pCommandBuffers = &cmdBuf;
            submitInfo.signalSemaphoreCount = 1;
            submitInfo.pSignalSemaphores = &renderDoneSem;

            if (queueSubmit(gfxQueue, 1, &submitInfo, fence) != VK_SUCCESS) {
                break;
            }

            VkPresentInfoKHR presentInfo{};
            presentInfo.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
            presentInfo.waitSemaphoreCount = 1;
            presentInfo.pWaitSemaphores = &renderDoneSem;
            presentInfo.swapchainCount = 1;
            presentInfo.pSwapchains = &swapchain;
            presentInfo.pImageIndices = &imgIdx;

            VkResult presRes = queuePresent(gfxQueue, &presentInfo);
            waitFnc(device, 1, &fence, VK_TRUE, 1000000000ULL);
            resetFnc(device, 1, &fence);

            if (presRes == VK_ERROR_OUT_OF_DATE_KHR) {
                break;
            }

            totalFrames++;
            windowFrames++;
            auto now = std::chrono::steady_clock::now();
            double elapsedSec = std::chrono::duration<double>(now - windowStart).count();
            if (elapsedSec >= 0.5) {
                double fps = static_cast<double>(windowFrames) / elapsedSec;
                double avgMs = (elapsedSec * 1000.0) / static_cast<double>(windowFrames);
                char statBuf[256];
                std::snprintf(
                    statBuf,
                    sizeof(statBuf),
                    "VkRenderPass:LIVE | %.1f FPS (%.2fms) | Frames:%llu | %ux%u",
                    fps,
                    avgMs,
                    static_cast<unsigned long long>(totalFrames),
                    extent.width,
                    extent.height
                );
                setRenderStats(statBuf);
                windowFrames = 0;
                windowStart = now;
            }
        }

        char endBuf[192];
        std::snprintf(
            endBuf,
            sizeof(endBuf),
            "VkRenderPass:Stopped | TotalFrames:%llu | %ux%u",
            static_cast<unsigned long long>(totalFrames),
            extent.width,
            extent.height
        );
        setRenderStats(endBuf);
    } while (false);

    if (device != VK_NULL_HANDLE) {
        if (devWaitIdle) devWaitIdle(device);
        if (fence != VK_NULL_HANDLE && destroyFence) destroyFence(device, fence, nullptr);
        if (imgAvailSem != VK_NULL_HANDLE && destroySem) destroySem(device, imgAvailSem, nullptr);
        if (renderDoneSem != VK_NULL_HANDLE && destroySem) destroySem(device, renderDoneSem, nullptr);
        if (cmdPool != VK_NULL_HANDLE && destroyCmdPool) destroyCmdPool(device, cmdPool, nullptr);
        for (VkFramebuffer fb : framebuffers) {
            if (fb != VK_NULL_HANDLE && destroyFramebuffer) destroyFramebuffer(device, fb, nullptr);
        }
        for (VkImageView iv : imageViews) {
            if (iv != VK_NULL_HANDLE && destroyImageView) destroyImageView(device, iv, nullptr);
        }
        if (renderPass != VK_NULL_HANDLE && destroyRenderPass) destroyRenderPass(device, renderPass, nullptr);
        if (swapchain != VK_NULL_HANDLE && destroySwapchain) destroySwapchain(device, swapchain, nullptr);
        if (destroyDev) destroyDev(device, nullptr);
    }
    if (surface != VK_NULL_HANDLE && destroySurface) destroySurface(instance, surface, nullptr);
    if (destroyInst) destroyInst(instance, nullptr);
    dlclose(vkLib);
    ANativeWindow_release(nativeWin);
    gRenderRunning.store(false);
}

// Minimal spec-compliant SPIR-V 1.0 Compute Shader:
// layout(local_size_x = 1) in;
// layout(std430, set = 0, binding = 0) buffer Buf { uint data[]; };
// void main() { uint idx = gl_GlobalInvocationID.x; data[idx] = data[idx] + 1u; }
static const uint32_t kSpirvAddOneCompute[] = {
    // Header: magic, v1.0, generator=0, bound=25, schema=0
    0x07230203U, 0x00010000U, 0x00000000U, 25U, 0x00000000U,
    // OpCapability Shader(1)
    (2U << 16) | 17U, 1U,
    // OpMemoryModel Logical(0) GLSL450(1)
    (3U << 16) | 14U, 0U, 1U,
    // OpEntryPoint GLCompute(5) %4 "main\0" %13
    (6U << 16) | 15U, 5U, 4U, 0x6E69616DU, 0x00000000U, 13U,
    // OpExecutionMode %4 LocalSize(17) 1 1 1
    (6U << 16) | 16U, 4U, 17U, 1U, 1U, 1U,
    // OpDecorate %13 BuiltIn(11) GlobalInvocationId(28)
    (4U << 16) | 71U, 13U, 11U, 28U,
    // OpDecorate %7 ArrayStride(6) 4
    (4U << 16) | 71U, 7U, 6U, 4U,
    // OpMemberDecorate %8 0 Offset(35) 0
    (5U << 16) | 72U, 8U, 0U, 35U, 0U,
    // OpDecorate %8 BufferBlock(3)
    (3U << 16) | 71U, 8U, 3U,
    // OpDecorate %10 DescriptorSet(34) 0
    (4U << 16) | 71U, 10U, 34U, 0U,
    // OpDecorate %10 Binding(33) 0
    (4U << 16) | 71U, 10U, 33U, 0U,
    // %2 = OpTypeVoid
    (2U << 16) | 19U, 2U,
    // %3 = OpTypeFunction %2
    (3U << 16) | 33U, 3U, 2U,
    // %6 = OpTypeInt 32 0 (uint)
    (4U << 16) | 21U, 6U, 32U, 0U,
    // %7 = OpTypeRuntimeArray %6
    (3U << 16) | 29U, 7U, 6U,
    // %8 = OpTypeStruct %7
    (3U << 16) | 30U, 8U, 7U,
    // %9 = OpTypePointer Uniform(2) %8
    (4U << 16) | 32U, 9U, 2U, 8U,
    // %10 = OpVariable %9 Uniform(2)
    (4U << 16) | 59U, 9U, 10U, 2U,
    // %11 = OpTypeVector %6 3 (uvec3)
    (4U << 16) | 23U, 11U, 6U, 3U,
    // %12 = OpTypePointer Input(1) %11
    (4U << 16) | 32U, 12U, 1U, 11U,
    // %13 = OpVariable %12 Input(1)
    (4U << 16) | 59U, 12U, 13U, 1U,
    // %14 = OpTypePointer Input(1) %6
    (4U << 16) | 32U, 14U, 1U, 6U,
    // %15 = OpTypePointer Uniform(2) %6
    (4U << 16) | 32U, 15U, 2U, 6U,
    // %16 = OpTypeInt 32 1 (int)
    (4U << 16) | 21U, 16U, 32U, 1U,
    // %17 = OpConstant %16 0 (int 0)
    (4U << 16) | 43U, 16U, 17U, 0U,
    // %18 = OpConstant %6 0 (uint 0)
    (4U << 16) | 43U, 6U, 18U, 0U,
    // %19 = OpConstant %6 1 (uint 1)
    (4U << 16) | 43U, 6U, 19U, 1U,
    // %4 = OpFunction %2 None(0) %3
    (5U << 16) | 54U, 2U, 4U, 0U, 3U,
    // %5 = OpLabel
    (2U << 16) | 248U, 5U,
    // %20 = OpAccessChain %14 %13 %18
    (5U << 16) | 65U, 14U, 20U, 13U, 18U,
    // %21 = OpLoad %6 %20
    (4U << 16) | 61U, 6U, 21U, 20U,
    // %22 = OpAccessChain %15 %10 %17 %21
    (6U << 16) | 65U, 15U, 22U, 10U, 17U, 21U,
    // %23 = OpLoad %6 %22
    (4U << 16) | 61U, 6U, 23U, 22U,
    // %24 = OpIAdd %6 %23 %19
    (5U << 16) | 128U, 6U, 24U, 23U, 19U,
    // OpStore %22 %24
    (3U << 16) | 62U, 22U, 24U,
    // OpReturn
    (1U << 16) | 253U,
    // OpFunctionEnd
    (1U << 16) | 56U
};

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeRunVulkanComputeTest(JNIEnv* env, jobject /* thiz */) {
    void* vkLib = dlopen("libvulkan.so", RTLD_NOW);
    if (!vkLib) return env->NewStringUTF("SPIRV-Compute:NoLibVulkan");

    auto getInstProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vkLib, "vkGetInstanceProcAddr"));
    auto createInst = getInstProc ? reinterpret_cast<PFN_vkCreateInstance>(getInstProc(nullptr, "vkCreateInstance")) : nullptr;
    if (!createInst) {
        dlclose(vkLib);
        return env->NewStringUTF("SPIRV-Compute:NoCreateInstance");
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "PGPS4-SPIRVCompute";
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instCi{};
    instCi.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instCi.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    if (createInst(&instCi, nullptr, &instance) != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        dlclose(vkLib);
        return env->NewStringUTF("SPIRV-Compute:InstanceFailed");
    }

    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(getInstProc(instance, "vkDestroyInstance"));
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(getInstProc(instance, "vkEnumeratePhysicalDevices"));
    auto getQProps = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties>(getInstProc(instance, "vkGetPhysicalDeviceQueueFamilyProperties"));
    auto getMemProps = reinterpret_cast<PFN_vkGetPhysicalDeviceMemoryProperties>(getInstProc(instance, "vkGetPhysicalDeviceMemoryProperties"));
    auto createDev = reinterpret_cast<PFN_vkCreateDevice>(getInstProc(instance, "vkCreateDevice"));
    auto getDevProc = reinterpret_cast<PFN_vkGetDeviceProcAddr>(getInstProc(instance, "vkGetDeviceProcAddr"));

    VkDevice device = VK_NULL_HANDLE;
    VkShaderModule shaderMod = VK_NULL_HANDLE;
    VkDescriptorSetLayout dsLayout = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayout = VK_NULL_HANDLE;
    VkPipeline pipeline = VK_NULL_HANDLE;
    VkDescriptorPool descPool = VK_NULL_HANDLE;
    VkBuffer storageBuf = VK_NULL_HANDLE;
    VkDeviceMemory bufMem = VK_NULL_HANDLE;
    VkCommandPool cmdPool = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;

    PFN_vkDestroyDevice destroyDev = nullptr;
    PFN_vkDestroyShaderModule destroyShader = nullptr;
    PFN_vkDestroyDescriptorSetLayout destroyDsLayout = nullptr;
    PFN_vkDestroyPipelineLayout destroyPipeLayout = nullptr;
    PFN_vkDestroyPipeline destroyPipe = nullptr;
    PFN_vkDestroyDescriptorPool destroyDsPool = nullptr;
    PFN_vkDestroyBuffer destroyBuf = nullptr;
    PFN_vkFreeMemory freeMem = nullptr;
    PFN_vkDestroyCommandPool destroyPool = nullptr;
    PFN_vkDestroyFence destroyFnc = nullptr;

    std::string msg;
    do {
        if (!enumDevs || !getQProps || !getMemProps || !createDev || !getDevProc) {
            msg = "SPIRV-Compute:MissingInstanceProcs";
            break;
        }
        uint32_t devCount = 0;
        enumDevs(instance, &devCount, nullptr);
        if (devCount == 0) {
            msg = "SPIRV-Compute:NoDevice";
            break;
        }
        std::vector<VkPhysicalDevice> devs(devCount);
        enumDevs(instance, &devCount, devs.data());
        VkPhysicalDevice physDev = devs[0];

        uint32_t qCount = 0;
        getQProps(physDev, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        if (qCount > 0) getQProps(physDev, &qCount, qProps.data());
        uint32_t qIdx = UINT32_MAX;
        for (uint32_t i = 0; i < qCount; ++i) {
            if ((qProps[i].queueFlags & VK_QUEUE_COMPUTE_BIT) != 0) {
                qIdx = i;
                break;
            }
        }
        if (qIdx == UINT32_MAX) {
            msg = "SPIRV-Compute:NoComputeQueue";
            break;
        }

        float prio = 1.0f;
        VkDeviceQueueCreateInfo qCi{};
        qCi.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qCi.queueFamilyIndex = qIdx;
        qCi.queueCount = 1;
        qCi.pQueuePriorities = &prio;

        VkDeviceCreateInfo devCi{};
        devCi.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        devCi.queueCreateInfoCount = 1;
        devCi.pQueueCreateInfos = &qCi;

        if (createDev(physDev, &devCi, nullptr, &device) != VK_SUCCESS || device == VK_NULL_HANDLE) {
            msg = "SPIRV-Compute:CreateDeviceFailed";
            break;
        }

        destroyDev = reinterpret_cast<PFN_vkDestroyDevice>(getDevProc(device, "vkDestroyDevice"));
        destroyShader = reinterpret_cast<PFN_vkDestroyShaderModule>(getDevProc(device, "vkDestroyShaderModule"));
        destroyDsLayout = reinterpret_cast<PFN_vkDestroyDescriptorSetLayout>(getDevProc(device, "vkDestroyDescriptorSetLayout"));
        destroyPipeLayout = reinterpret_cast<PFN_vkDestroyPipelineLayout>(getDevProc(device, "vkDestroyPipelineLayout"));
        destroyPipe = reinterpret_cast<PFN_vkDestroyPipeline>(getDevProc(device, "vkDestroyPipeline"));
        destroyDsPool = reinterpret_cast<PFN_vkDestroyDescriptorPool>(getDevProc(device, "vkDestroyDescriptorPool"));
        destroyBuf = reinterpret_cast<PFN_vkDestroyBuffer>(getDevProc(device, "vkDestroyBuffer"));
        freeMem = reinterpret_cast<PFN_vkFreeMemory>(getDevProc(device, "vkFreeMemory"));
        destroyPool = reinterpret_cast<PFN_vkDestroyCommandPool>(getDevProc(device, "vkDestroyCommandPool"));
        destroyFnc = reinterpret_cast<PFN_vkDestroyFence>(getDevProc(device, "vkDestroyFence"));

        auto getQueue = reinterpret_cast<PFN_vkGetDeviceQueue>(getDevProc(device, "vkGetDeviceQueue"));
        auto createShader = reinterpret_cast<PFN_vkCreateShaderModule>(getDevProc(device, "vkCreateShaderModule"));
        auto createDsLayout = reinterpret_cast<PFN_vkCreateDescriptorSetLayout>(getDevProc(device, "vkCreateDescriptorSetLayout"));
        auto createPipeLayout = reinterpret_cast<PFN_vkCreatePipelineLayout>(getDevProc(device, "vkCreatePipelineLayout"));
        auto createCompPipes = reinterpret_cast<PFN_vkCreateComputePipelines>(getDevProc(device, "vkCreateComputePipelines"));
        auto createDsPool = reinterpret_cast<PFN_vkCreateDescriptorPool>(getDevProc(device, "vkCreateDescriptorPool"));
        auto allocDs = reinterpret_cast<PFN_vkAllocateDescriptorSets>(getDevProc(device, "vkAllocateDescriptorSets"));
        auto updateDs = reinterpret_cast<PFN_vkUpdateDescriptorSets>(getDevProc(device, "vkUpdateDescriptorSets"));
        auto createBuf = reinterpret_cast<PFN_vkCreateBuffer>(getDevProc(device, "vkCreateBuffer"));
        auto getBufReqs = reinterpret_cast<PFN_vkGetBufferMemoryRequirements>(getDevProc(device, "vkGetBufferMemoryRequirements"));
        auto allocMem = reinterpret_cast<PFN_vkAllocateMemory>(getDevProc(device, "vkAllocateMemory"));
        auto bindBufMem = reinterpret_cast<PFN_vkBindBufferMemory>(getDevProc(device, "vkBindBufferMemory"));
        auto mapMem = reinterpret_cast<PFN_vkMapMemory>(getDevProc(device, "vkMapMemory"));
        auto unmapMem = reinterpret_cast<PFN_vkUnmapMemory>(getDevProc(device, "vkUnmapMemory"));
        auto createPool = reinterpret_cast<PFN_vkCreateCommandPool>(getDevProc(device, "vkCreateCommandPool"));
        auto allocCmd = reinterpret_cast<PFN_vkAllocateCommandBuffers>(getDevProc(device, "vkAllocateCommandBuffers"));
        auto beginCmd = reinterpret_cast<PFN_vkBeginCommandBuffer>(getDevProc(device, "vkBeginCommandBuffer"));
        auto bindPipe = reinterpret_cast<PFN_vkCmdBindPipeline>(getDevProc(device, "vkCmdBindPipeline"));
        auto bindDs = reinterpret_cast<PFN_vkCmdBindDescriptorSets>(getDevProc(device, "vkCmdBindDescriptorSets"));
        auto dispatch = reinterpret_cast<PFN_vkCmdDispatch>(getDevProc(device, "vkCmdDispatch"));
        auto endCmd = reinterpret_cast<PFN_vkEndCommandBuffer>(getDevProc(device, "vkEndCommandBuffer"));
        auto createFnc = reinterpret_cast<PFN_vkCreateFence>(getDevProc(device, "vkCreateFence"));
        auto waitFnc = reinterpret_cast<PFN_vkWaitForFences>(getDevProc(device, "vkWaitForFences"));
        auto qSubmit = reinterpret_cast<PFN_vkQueueSubmit>(getDevProc(device, "vkQueueSubmit"));

        if (!getQueue || !createShader || !createDsLayout || !createPipeLayout || !createCompPipes ||
            !createDsPool || !allocDs || !updateDs || !createBuf || !getBufReqs || !allocMem ||
            !bindBufMem || !mapMem || !unmapMem || !createPool || !allocCmd || !beginCmd ||
            !bindPipe || !bindDs || !dispatch || !endCmd || !createFnc || !waitFnc || !qSubmit) {
            msg = "SPIRV-Compute:MissingDeviceProcs";
            break;
        }

        const uint32_t elemCount = 1024U;
        const VkDeviceSize bufBytes = elemCount * sizeof(uint32_t);

        VkBufferCreateInfo bufCi{};
        bufCi.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        bufCi.size = bufBytes;
        bufCi.usage = VK_BUFFER_USAGE_STORAGE_BUFFER_BIT;
        bufCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
        if (createBuf(device, &bufCi, nullptr, &storageBuf) != VK_SUCCESS) {
            msg = "SPIRV-Compute:CreateBufFailed";
            break;
        }

        VkPhysicalDeviceMemoryProperties memProps{};
        getMemProps(physDev, &memProps);
        VkMemoryRequirements memReq{};
        getBufReqs(device, storageBuf, &memReq);
        uint32_t memType = findVkMemoryType(
            memProps,
            memReq.memoryTypeBits,
            VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
        );
        if (memType == UINT32_MAX) {
            msg = "SPIRV-Compute:NoHostCoherentMem";
            break;
        }

        VkMemoryAllocateInfo memAi{};
        memAi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        memAi.allocationSize = memReq.size;
        memAi.memoryTypeIndex = memType;
        if (allocMem(device, &memAi, nullptr, &bufMem) != VK_SUCCESS) {
            msg = "SPIRV-Compute:AllocMemFailed";
            break;
        }
        bindBufMem(device, storageBuf, bufMem, 0);

        void* mapped = nullptr;
        if (mapMem(device, bufMem, 0, bufBytes, 0, &mapped) != VK_SUCCESS || !mapped) {
            msg = "SPIRV-Compute:MapInitFailed";
            break;
        }
        auto* u32Ptr = static_cast<uint32_t*>(mapped);
        for (uint32_t i = 0; i < elemCount; ++i) {
            u32Ptr[i] = i * 3U;
        }
        unmapMem(device, bufMem);

        VkShaderModuleCreateInfo smCi{};
        smCi.sType = VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO;
        smCi.codeSize = sizeof(kSpirvAddOneCompute);
        smCi.pCode = kSpirvAddOneCompute;
        VkResult smRes = createShader(device, &smCi, nullptr, &shaderMod);
        if (smRes != VK_SUCCESS || shaderMod == VK_NULL_HANDLE) {
            msg = "SPIRV-Compute:ShaderModErr(" + std::to_string(static_cast<int>(smRes)) + ")";
            break;
        }

        VkDescriptorSetLayoutBinding binding{};
        binding.binding = 0;
        binding.descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        binding.descriptorCount = 1;
        binding.stageFlags = VK_SHADER_STAGE_COMPUTE_BIT;

        VkDescriptorSetLayoutCreateInfo dslCi{};
        dslCi.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO;
        dslCi.bindingCount = 1;
        dslCi.pBindings = &binding;
        if (createDsLayout(device, &dslCi, nullptr, &dsLayout) != VK_SUCCESS) {
            msg = "SPIRV-Compute:DsLayoutFailed";
            break;
        }

        VkPipelineLayoutCreateInfo plCi{};
        plCi.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        plCi.setLayoutCount = 1;
        plCi.pSetLayouts = &dsLayout;
        if (createPipeLayout(device, &plCi, nullptr, &pipeLayout) != VK_SUCCESS) {
            msg = "SPIRV-Compute:PipeLayoutFailed";
            break;
        }

        VkComputePipelineCreateInfo cpCi{};
        cpCi.sType = VK_STRUCTURE_TYPE_COMPUTE_PIPELINE_CREATE_INFO;
        cpCi.stage.sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        cpCi.stage.stage = VK_SHADER_STAGE_COMPUTE_BIT;
        cpCi.stage.module = shaderMod;
        cpCi.stage.pName = "main";
        cpCi.layout = pipeLayout;
        VkResult cpRes = createCompPipes(device, VK_NULL_HANDLE, 1, &cpCi, nullptr, &pipeline);
        if (cpRes != VK_SUCCESS || pipeline == VK_NULL_HANDLE) {
            msg = "SPIRV-Compute:PipelineErr(" + std::to_string(static_cast<int>(cpRes)) + ")";
            break;
        }

        VkDescriptorPoolSize poolSize{};
        poolSize.type = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        poolSize.descriptorCount = 1;

        VkDescriptorPoolCreateInfo dpCi{};
        dpCi.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO;
        dpCi.maxSets = 1;
        dpCi.poolSizeCount = 1;
        dpCi.pPoolSizes = &poolSize;
        if (createDsPool(device, &dpCi, nullptr, &descPool) != VK_SUCCESS) {
            msg = "SPIRV-Compute:DescPoolFailed";
            break;
        }

        VkDescriptorSet descSet = VK_NULL_HANDLE;
        VkDescriptorSetAllocateInfo dsAi{};
        dsAi.sType = VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO;
        dsAi.descriptorPool = descPool;
        dsAi.descriptorSetCount = 1;
        dsAi.pSetLayouts = &dsLayout;
        if (allocDs(device, &dsAi, &descSet) != VK_SUCCESS) {
            msg = "SPIRV-Compute:AllocDsFailed";
            break;
        }

        VkDescriptorBufferInfo bufInfo{};
        bufInfo.buffer = storageBuf;
        bufInfo.offset = 0;
        bufInfo.range = bufBytes;

        VkWriteDescriptorSet writeDs{};
        writeDs.sType = VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET;
        writeDs.dstSet = descSet;
        writeDs.dstBinding = 0;
        writeDs.descriptorCount = 1;
        writeDs.descriptorType = VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
        writeDs.pBufferInfo = &bufInfo;
        updateDs(device, 1, &writeDs, 0, nullptr);

        VkCommandPoolCreateInfo poolCi{};
        poolCi.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        poolCi.queueFamilyIndex = qIdx;
        if (createPool(device, &poolCi, nullptr, &cmdPool) != VK_SUCCESS) {
            msg = "SPIRV-Compute:CmdPoolFailed";
            break;
        }

        VkCommandBuffer cmdBuf = VK_NULL_HANDLE;
        VkCommandBufferAllocateInfo cbAi{};
        cbAi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        cbAi.commandPool = cmdPool;
        cbAi.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        cbAi.commandBufferCount = 1;
        allocCmd(device, &cbAi, &cmdBuf);

        VkCommandBufferBeginInfo bInfo{};
        bInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        bInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        beginCmd(cmdBuf, &bInfo);
        bindPipe(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
        bindDs(cmdBuf, VK_PIPELINE_BIND_POINT_COMPUTE, pipeLayout, 0, 1, &descSet, 0, nullptr);
        dispatch(cmdBuf, elemCount, 1, 1);
        endCmd(cmdBuf);

        VkFenceCreateInfo fCi{};
        fCi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        createFnc(device, &fCi, nullptr, &fence);

        VkQueue q = VK_NULL_HANDLE;
        getQueue(device, qIdx, 0, &q);

        VkSubmitInfo sub{};
        sub.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        sub.commandBufferCount = 1;
        sub.pCommandBuffers = &cmdBuf;

        auto t0 = std::chrono::steady_clock::now();
        VkResult subRes = qSubmit(q, 1, &sub, fence);
        if (subRes == VK_SUCCESS) {
            waitFnc(device, 1, &fence, VK_TRUE, 3000000000ULL);
        }
        auto t1 = std::chrono::steady_clock::now();

        if (subRes != VK_SUCCESS) {
            msg = "SPIRV-Compute:SubmitErr(" + std::to_string(static_cast<int>(subRes)) + ")";
            break;
        }

        uint32_t matched = 0;
        mapped = nullptr;
        if (mapMem(device, bufMem, 0, bufBytes, 0, &mapped) == VK_SUCCESS && mapped) {
            auto* outPtr = static_cast<uint32_t*>(mapped);
            for (uint32_t i = 0; i < elemCount; ++i) {
                if (outPtr[i] == i * 3U + 1U) {
                    matched++;
                }
            }
            unmapMem(device, bufMem);
        }

        double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
        char out[256];
        std::snprintf(
            out,
            sizeof(out),
            "SPIRV-Compute:%s | Verified %u/%u elems (%.2f ms)",
            (matched == elemCount) ? "OK" : "MISMATCH",
            matched,
            elemCount,
            ms
        );
        msg = out;
    } while (false);

    if (device != VK_NULL_HANDLE) {
        if (fence != VK_NULL_HANDLE && destroyFnc) destroyFnc(device, fence, nullptr);
        if (cmdPool != VK_NULL_HANDLE && destroyPool) destroyPool(device, cmdPool, nullptr);
        if (descPool != VK_NULL_HANDLE && destroyDsPool) destroyDsPool(device, descPool, nullptr);
        if (pipeline != VK_NULL_HANDLE && destroyPipe) destroyPipe(device, pipeline, nullptr);
        if (pipeLayout != VK_NULL_HANDLE && destroyPipeLayout) destroyPipeLayout(device, pipeLayout, nullptr);
        if (dsLayout != VK_NULL_HANDLE && destroyDsLayout) destroyDsLayout(device, dsLayout, nullptr);
        if (shaderMod != VK_NULL_HANDLE && destroyShader) destroyShader(device, shaderMod, nullptr);
        if (storageBuf != VK_NULL_HANDLE && destroyBuf) destroyBuf(device, storageBuf, nullptr);
        if (bufMem != VK_NULL_HANDLE && freeMem) freeMem(device, bufMem, nullptr);
        if (destroyDev) destroyDev(device, nullptr);
    }
    if (destroyInst) destroyInst(instance, nullptr);
    dlclose(vkLib);
    return env->NewStringUTF(msg.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeTestFastmemTrap(JNIEnv* env, jobject /* thiz */) {
    std::lock_guard<std::mutex> lock(gFastmemMutex);

    long ps = sysconf(_SC_PAGESIZE);
    size_t pageSize = (ps > 0) ? static_cast<size_t>(ps) : 4096U;

    void* page = mmap(nullptr, pageSize, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (page == MAP_FAILED) {
        return env->NewStringUTF("FastmemTrap:MmapFailed");
    }

    gTrapPage = page;
    gTrapPageSize = pageSize;
    gTrapHitCount = 0;

    struct sigaction sa{};
    sa.sa_sigaction = fastmemSegvHandler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO;

    if (sigaction(SIGSEGV, &sa, &gOldSegvAction) != 0) {
        gTrapPage = nullptr;
        gTrapPageSize = 0;
        munmap(page, pageSize);
        return env->NewStringUTF("FastmemTrap:SigactionFailed");
    }

    volatile uint32_t* cell = static_cast<volatile uint32_t*>(page);
    *cell = 0x42C0FFEEU;
    uint32_t readBack = *cell;
    int hits = static_cast<int>(gTrapHitCount);

    sigaction(SIGSEGV, &gOldSegvAction, nullptr);
    gTrapPage = nullptr;
    gTrapPageSize = 0;
    munmap(page, pageSize);

    char out[256];
    std::snprintf(
        out,
        sizeof(out),
        "FastmemTrap:%s | SIGSEGV caught:%d | Unlocked & read 0x%08X",
        (hits > 0 && readBack == 0x42C0FFEEU) ? "OK" : "FAIL",
        hits,
        readBack
    );
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeRunVulkanMemoryBench(JNIEnv* env, jobject /* thiz */) {
    void* vkLib = dlopen("libvulkan.so", RTLD_NOW);
    if (!vkLib) return env->NewStringUTF("VRAMBench:NoLibVulkan");

    auto getInstProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vkLib, "vkGetInstanceProcAddr"));
    auto createInst = getInstProc ? reinterpret_cast<PFN_vkCreateInstance>(getInstProc(nullptr, "vkCreateInstance")) : nullptr;
    if (!createInst) {
        dlclose(vkLib);
        return env->NewStringUTF("VRAMBench:NoCreateInstance");
    }

    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "PGPS4-VRAMBench";
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instCi{};
    instCi.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instCi.pApplicationInfo = &appInfo;

    VkInstance instance = VK_NULL_HANDLE;
    if (createInst(&instCi, nullptr, &instance) != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        dlclose(vkLib);
        return env->NewStringUTF("VRAMBench:InstanceFailed");
    }

    auto destroyInst = reinterpret_cast<PFN_vkDestroyInstance>(getInstProc(instance, "vkDestroyInstance"));
    auto enumDevs = reinterpret_cast<PFN_vkEnumeratePhysicalDevices>(getInstProc(instance, "vkEnumeratePhysicalDevices"));
    auto getQProps = reinterpret_cast<PFN_vkGetPhysicalDeviceQueueFamilyProperties>(getInstProc(instance, "vkGetPhysicalDeviceQueueFamilyProperties"));
    auto getMemProps = reinterpret_cast<PFN_vkGetPhysicalDeviceMemoryProperties>(getInstProc(instance, "vkGetPhysicalDeviceMemoryProperties"));
    auto createDev = reinterpret_cast<PFN_vkCreateDevice>(getInstProc(instance, "vkCreateDevice"));
    auto getDevProc = reinterpret_cast<PFN_vkGetDeviceProcAddr>(getInstProc(instance, "vkGetDeviceProcAddr"));

    VkDevice device = VK_NULL_HANDLE;
    VkBuffer srcBuf = VK_NULL_HANDLE;
    VkBuffer dstBuf = VK_NULL_HANDLE;
    VkDeviceMemory srcMem = VK_NULL_HANDLE;
    VkDeviceMemory dstMem = VK_NULL_HANDLE;
    VkCommandPool cmdPool = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;

    PFN_vkDestroyDevice destroyDev = nullptr;
    PFN_vkDestroyBuffer destroyBuf = nullptr;
    PFN_vkFreeMemory freeMem = nullptr;
    PFN_vkDestroyCommandPool destroyPool = nullptr;
    PFN_vkDestroyFence destroyFnc = nullptr;

    std::string msg;
    do {
        if (!enumDevs || !getQProps || !getMemProps || !createDev || !getDevProc) {
            msg = "VRAMBench:MissingInstanceProcs";
            break;
        }
        uint32_t devCount = 0;
        enumDevs(instance, &devCount, nullptr);
        if (devCount == 0) {
            msg = "VRAMBench:NoDevice";
            break;
        }
        std::vector<VkPhysicalDevice> devs(devCount);
        enumDevs(instance, &devCount, devs.data());
        VkPhysicalDevice physDev = devs[0];

        uint32_t qCount = 0;
        getQProps(physDev, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        if (qCount > 0) getQProps(physDev, &qCount, qProps.data());
        uint32_t qIdx = UINT32_MAX;
        for (uint32_t i = 0; i < qCount; ++i) {
            if ((qProps[i].queueFlags & (VK_QUEUE_TRANSFER_BIT | VK_QUEUE_GRAPHICS_BIT)) != 0) {
                qIdx = i;
                break;
            }
        }
        if (qIdx == UINT32_MAX) {
            msg = "VRAMBench:NoTransferQueue";
            break;
        }

        float prio = 1.0f;
        VkDeviceQueueCreateInfo qCi{};
        qCi.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qCi.queueFamilyIndex = qIdx;
        qCi.queueCount = 1;
        qCi.pQueuePriorities = &prio;

        VkDeviceCreateInfo devCi{};
        devCi.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        devCi.queueCreateInfoCount = 1;
        devCi.pQueueCreateInfos = &qCi;

        if (createDev(physDev, &devCi, nullptr, &device) != VK_SUCCESS || device == VK_NULL_HANDLE) {
            msg = "VRAMBench:CreateDeviceFailed";
            break;
        }

        destroyDev = reinterpret_cast<PFN_vkDestroyDevice>(getDevProc(device, "vkDestroyDevice"));
        destroyBuf = reinterpret_cast<PFN_vkDestroyBuffer>(getDevProc(device, "vkDestroyBuffer"));
        freeMem = reinterpret_cast<PFN_vkFreeMemory>(getDevProc(device, "vkFreeMemory"));
        destroyPool = reinterpret_cast<PFN_vkDestroyCommandPool>(getDevProc(device, "vkDestroyCommandPool"));
        destroyFnc = reinterpret_cast<PFN_vkDestroyFence>(getDevProc(device, "vkDestroyFence"));

        auto getQueue = reinterpret_cast<PFN_vkGetDeviceQueue>(getDevProc(device, "vkGetDeviceQueue"));
        auto createBuf = reinterpret_cast<PFN_vkCreateBuffer>(getDevProc(device, "vkCreateBuffer"));
        auto getBufMemReqs = reinterpret_cast<PFN_vkGetBufferMemoryRequirements>(getDevProc(device, "vkGetBufferMemoryRequirements"));
        auto allocMem = reinterpret_cast<PFN_vkAllocateMemory>(getDevProc(device, "vkAllocateMemory"));
        auto bindBufMem = reinterpret_cast<PFN_vkBindBufferMemory>(getDevProc(device, "vkBindBufferMemory"));
        auto mapMem = reinterpret_cast<PFN_vkMapMemory>(getDevProc(device, "vkMapMemory"));
        auto unmapMem = reinterpret_cast<PFN_vkUnmapMemory>(getDevProc(device, "vkUnmapMemory"));
        auto createPool = reinterpret_cast<PFN_vkCreateCommandPool>(getDevProc(device, "vkCreateCommandPool"));
        auto allocCmd = reinterpret_cast<PFN_vkAllocateCommandBuffers>(getDevProc(device, "vkAllocateCommandBuffers"));
        auto beginCmd = reinterpret_cast<PFN_vkBeginCommandBuffer>(getDevProc(device, "vkBeginCommandBuffer"));
        auto cmdCopy = reinterpret_cast<PFN_vkCmdCopyBuffer>(getDevProc(device, "vkCmdCopyBuffer"));
        auto endCmd = reinterpret_cast<PFN_vkEndCommandBuffer>(getDevProc(device, "vkEndCommandBuffer"));
        auto createFnc = reinterpret_cast<PFN_vkCreateFence>(getDevProc(device, "vkCreateFence"));
        auto waitFnc = reinterpret_cast<PFN_vkWaitForFences>(getDevProc(device, "vkWaitForFences"));
        auto qSubmit = reinterpret_cast<PFN_vkQueueSubmit>(getDevProc(device, "vkQueueSubmit"));

        if (!getQueue || !createBuf || !getBufMemReqs || !allocMem || !bindBufMem || !mapMem || !unmapMem ||
            !createPool || !allocCmd || !beginCmd || !cmdCopy || !endCmd || !createFnc || !waitFnc || !qSubmit) {
            msg = "VRAMBench:MissingDeviceProcs";
            break;
        }

        const VkDeviceSize chunkBytes = 16ULL * 1024ULL * 1024ULL;
        const int repeatCopies = 4;

        VkPhysicalDeviceMemoryProperties memProps{};
        getMemProps(physDev, &memProps);

        VkBufferCreateInfo srcCi{};
        srcCi.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        srcCi.size = chunkBytes;
        srcCi.usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
        srcCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

        VkBufferCreateInfo dstCi{};
        dstCi.sType = VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO;
        dstCi.size = chunkBytes;
        dstCi.usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT;
        dstCi.sharingMode = VK_SHARING_MODE_EXCLUSIVE;

        if (createBuf(device, &srcCi, nullptr, &srcBuf) != VK_SUCCESS ||
            createBuf(device, &dstCi, nullptr, &dstBuf) != VK_SUCCESS) {
            msg = "VRAMBench:CreateBufferFailed";
            break;
        }

        VkMemoryRequirements srcReq{};
        VkMemoryRequirements dstReq{};
        getBufMemReqs(device, srcBuf, &srcReq);
        getBufMemReqs(device, dstBuf, &dstReq);

        uint32_t srcType = findVkMemoryType(memProps, srcReq.memoryTypeBits, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT);
        uint32_t dstType = findVkMemoryType(memProps, dstReq.memoryTypeBits, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        if (srcType == UINT32_MAX || dstType == UINT32_MAX) {
            msg = "VRAMBench:NoSuitableMemType";
            break;
        }

        VkMemoryAllocateInfo srcAi{};
        srcAi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        srcAi.allocationSize = srcReq.size;
        srcAi.memoryTypeIndex = srcType;

        VkMemoryAllocateInfo dstAi{};
        dstAi.sType = VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO;
        dstAi.allocationSize = dstReq.size;
        dstAi.memoryTypeIndex = dstType;

        if (allocMem(device, &srcAi, nullptr, &srcMem) != VK_SUCCESS ||
            allocMem(device, &dstAi, nullptr, &dstMem) != VK_SUCCESS) {
            msg = "VRAMBench:AllocMemFailed";
            break;
        }

        bindBufMem(device, srcBuf, srcMem, 0);
        bindBufMem(device, dstBuf, dstMem, 0);

        void* mapped = nullptr;
        if (mapMem(device, srcMem, 0, chunkBytes, 0, &mapped) == VK_SUCCESS && mapped != nullptr) {
            std::memset(mapped, 0x5A, static_cast<size_t>(chunkBytes));
            unmapMem(device, srcMem);
        }

        VkCommandPoolCreateInfo poolCi{};
        poolCi.sType = VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO;
        poolCi.queueFamilyIndex = qIdx;
        if (createPool(device, &poolCi, nullptr, &cmdPool) != VK_SUCCESS) {
            msg = "VRAMBench:CmdPoolFailed";
            break;
        }

        VkCommandBuffer cmdBuf = VK_NULL_HANDLE;
        VkCommandBufferAllocateInfo cbAi{};
        cbAi.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO;
        cbAi.commandPool = cmdPool;
        cbAi.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        cbAi.commandBufferCount = 1;
        allocCmd(device, &cbAi, &cmdBuf);

        VkCommandBufferBeginInfo bInfo{};
        bInfo.sType = VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO;
        bInfo.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
        beginCmd(cmdBuf, &bInfo);

        VkBufferCopy region{};
        region.srcOffset = 0;
        region.dstOffset = 0;
        region.size = chunkBytes;
        for (int i = 0; i < repeatCopies; ++i) {
            cmdCopy(cmdBuf, srcBuf, dstBuf, 1, &region);
        }
        endCmd(cmdBuf);

        VkFenceCreateInfo fCi{};
        fCi.sType = VK_STRUCTURE_TYPE_FENCE_CREATE_INFO;
        createFnc(device, &fCi, nullptr, &fence);

        VkQueue q = VK_NULL_HANDLE;
        getQueue(device, qIdx, 0, &q);

        VkSubmitInfo sub{};
        sub.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
        sub.commandBufferCount = 1;
        sub.pCommandBuffers = &cmdBuf;

        auto t0 = std::chrono::steady_clock::now();
        VkResult subRes = qSubmit(q, 1, &sub, fence);
        if (subRes == VK_SUCCESS) {
            waitFnc(device, 1, &fence, VK_TRUE, 3000000000ULL);
        }
        auto t1 = std::chrono::steady_clock::now();

        if (subRes != VK_SUCCESS) {
            msg = "VRAMBench:SubmitErr(" + std::to_string(static_cast<int>(subRes)) + ")";
            break;
        }

        double ms = std::chrono::duration<double, std::milli>(t1 - t0).count();
        double totalMb = static_cast<double>(chunkBytes * repeatCopies) / (1024.0 * 1024.0);
        double mbPerSec = (ms > 0.001) ? (totalMb / (ms / 1000.0)) : 0.0;

        char out[256];
        std::snprintf(out, sizeof(out), "VRAM Copy(64MB): %.1f MB/s (%.2f ms) | Staging->DeviceLocal OK", mbPerSec, ms);
        msg = out;
    } while (false);

    if (device != VK_NULL_HANDLE) {
        if (fence != VK_NULL_HANDLE && destroyFnc) destroyFnc(device, fence, nullptr);
        if (cmdPool != VK_NULL_HANDLE && destroyPool) destroyPool(device, cmdPool, nullptr);
        if (srcBuf != VK_NULL_HANDLE && destroyBuf) destroyBuf(device, srcBuf, nullptr);
        if (dstBuf != VK_NULL_HANDLE && destroyBuf) destroyBuf(device, dstBuf, nullptr);
        if (srcMem != VK_NULL_HANDLE && freeMem) freeMem(device, srcMem, nullptr);
        if (dstMem != VK_NULL_HANDLE && freeMem) freeMem(device, dstMem, nullptr);
        if (destroyDev) destroyDev(device, nullptr);
    }
    if (destroyInst) destroyInst(instance, nullptr);
    dlclose(vkLib);
    return env->NewStringUTF(msg.c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeMapGuestElfDryRun(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jPath
) {
    if (jPath == nullptr) return env->NewStringUTF("GuestLoader:PathNull");
    const char* path = env->GetStringUTFChars(jPath, nullptr);
    if (!path) return env->NewStringUTF("GuestLoader:PathOOM");

    std::string result;
    FILE* fp = std::fopen(path, "rb");
    if (!fp) {
        result = "GuestLoader:OpenFailed(e:" + std::to_string(errno) + ")";
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF(result.c_str());
    }

    std::fseek(fp, 0, SEEK_END);
    long fileSize = std::ftell(fp);
    std::fseek(fp, 0, SEEK_SET);

    size_t hdrReadSize = static_cast<size_t>(std::min<long>(fileSize > 0 ? fileSize : 0, 16384L));
    std::vector<uint8_t> hdr(hdrReadSize);
    size_t got = (hdrReadSize > 0) ? std::fread(hdr.data(), 1, hdrReadSize, fp) : 0;

    if (got < 64) {
        std::fclose(fp);
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF("GuestLoader:FileTooShort");
    }

    auto readU16 = [&](size_t off) -> uint16_t {
        return static_cast<uint16_t>(hdr[off]) | (static_cast<uint16_t>(hdr[off + 1]) << 8);
    };
    auto readU32 = [&](size_t off) -> uint32_t {
        return static_cast<uint32_t>(hdr[off]) |
            (static_cast<uint32_t>(hdr[off + 1]) << 8) |
            (static_cast<uint32_t>(hdr[off + 2]) << 16) |
            (static_cast<uint32_t>(hdr[off + 3]) << 24);
    };
    auto readU64 = [&](size_t off) -> uint64_t {
        return static_cast<uint64_t>(readU32(off)) | (static_cast<uint64_t>(readU32(off + 4)) << 32);
    };

    bool isSelf = (hdr[0] == 0x4F && hdr[1] == 0x15 && hdr[2] == 0x3D && hdr[3] == 0x1D);
    size_t elfOff = SIZE_MAX;
    if (hdr[0] == 0x7F && hdr[1] == 'E' && hdr[2] == 'L' && hdr[3] == 'F') {
        elfOff = 0;
    } else if (isSelf) {
        uint16_t segs = readU16(0x18);
        size_t guess = 0x20U + static_cast<size_t>(segs) * 0x20U;
        if (guess + 64 <= got && hdr[guess] == 0x7F && hdr[guess + 1] == 'E' && hdr[guess + 2] == 'L' && hdr[guess + 3] == 'F') {
            elfOff = guess;
        } else {
            for (size_t i = 0x20; i + 64 <= got; i += 4) {
                if (hdr[i] == 0x7F && hdr[i + 1] == 'E' && hdr[i + 2] == 'L' && hdr[i + 3] == 'F') {
                    elfOff = i;
                    break;
                }
            }
        }
    }

    if (elfOff == SIZE_MAX || elfOff + 64 > got || hdr[elfOff + 4] != 2) {
        std::fclose(fp);
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF("GuestLoader:NotElf64OrSelf");
    }

    uint64_t eEntry = readU64(elfOff + 24);
    uint64_t ePhoff = readU64(elfOff + 32);
    uint16_t ePhentsize = readU16(elfOff + 54);
    uint16_t ePhnum = readU16(elfOff + 56);

    struct LoadSeg {
        uint32_t flags;
        uint64_t offset;
        uint64_t vaddr;
        uint64_t filesz;
        uint64_t memsz;
    };
    std::vector<LoadSeg> loads;
    uint64_t minVa = UINT64_MAX;
    uint64_t maxVa = 0;

    if (ePhentsize >= 56 && ePhoff < got) {
        uint16_t count = std::min<uint16_t>(ePhnum, 48);
        for (uint16_t i = 0; i < count; ++i) {
            size_t pos = elfOff + static_cast<size_t>(ePhoff) + static_cast<size_t>(i) * ePhentsize;
            if (pos + 56 > got) break;
            uint32_t pType = readU32(pos);
            if (pType != 1U) continue;
            LoadSeg ls{};
            ls.flags = readU32(pos + 4);
            ls.offset = readU64(pos + 8);
            ls.vaddr = readU64(pos + 16);
            ls.filesz = readU64(pos + 32);
            ls.memsz = readU64(pos + 40);
            if (ls.memsz == 0) continue;
            if (ls.vaddr < minVa) minVa = ls.vaddr;
            if (ls.vaddr + ls.memsz > maxVa) maxVa = ls.vaddr + ls.memsz;
            loads.push_back(ls);
        }
    }

    if (loads.empty() || minVa == UINT64_MAX || maxVa <= minVa) {
        std::fclose(fp);
        env->ReleaseStringUTFChars(jPath, path);
        return env->NewStringUTF("GuestLoader:NoPtLoadSegments");
    }

    long ps = sysconf(_SC_PAGESIZE);
    uint64_t pageSize = (ps > 0) ? static_cast<uint64_t>(ps) : 4096ULL;
    uint64_t baseVa = minVa & ~(pageSize - 1ULL);
    uint64_t endVa = (maxVa + pageSize - 1ULL) & ~(pageSize - 1ULL);
    uint64_t span = endVa - baseVa;

    bool entryInExec = false;
    for (const auto& s : loads) {
        if (eEntry >= s.vaddr && eEntry < s.vaddr + s.memsz && (s.flags & 0x1U) != 0) {
            entryInExec = true;
            break;
        }
    }

    char out[512];
    const uint64_t maxRawMapBytes = 256ULL * 1024ULL * 1024ULL;
    if (!isSelf && span <= maxRawMapBytes) {
        void* arena = mmap(nullptr, static_cast<size_t>(span), PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
        if (arena == MAP_FAILED) {
            std::snprintf(out, sizeof(out), "GuestLoader:MmapArenaFailed(span=%lluB, e:%d)", static_cast<unsigned long long>(span), errno);
        } else {
            int copiedSegs = 0;
            int rxProtected = 0;
            for (const auto& s : loads) {
                uint64_t rel = s.vaddr - baseVa;
                if (s.filesz > 0 && rel + s.filesz <= span && static_cast<long>(s.offset + s.filesz) <= fileSize) {
                    std::fseek(fp, static_cast<long>(s.offset), SEEK_SET);
                    size_t n = std::fread(static_cast<uint8_t*>(arena) + rel, 1, static_cast<size_t>(s.filesz), fp);
                    if (n == static_cast<size_t>(s.filesz)) copiedSegs++;
                }
                if ((s.flags & 0x1U) != 0) {
                    uint64_t segStart = (rel) & ~(pageSize - 1ULL);
                    uint64_t segEnd = (rel + s.memsz + pageSize - 1ULL) & ~(pageSize - 1ULL);
                    if (segEnd <= span && mprotect(static_cast<uint8_t*>(arena) + segStart, static_cast<size_t>(segEnd - segStart), PROT_READ | PROT_EXEC) == 0) {
                        rxProtected++;
                    }
                }
            }
            munmap(arena, static_cast<size_t>(span));
            std::snprintf(
                out,
                sizeof(out),
                "GuestLoader(ELF64):OK | PT_LOAD:%zu (copied:%d, RX:%d) | Arena:%.2fMB | EntryInExec:%d",
                loads.size(),
                copiedSegs,
                rxProtected,
                static_cast<double>(span) / (1024.0 * 1024.0),
                entryInExec ? 1 : 0
            );
        }
    } else {
        void* arena = mmap(nullptr, static_cast<size_t>(span), PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
        bool reserved = (arena != MAP_FAILED);
        if (reserved) munmap(arena, static_cast<size_t>(span));
        std::snprintf(
            out,
            sizeof(out),
            "GuestLoader(%s):%s | PT_LOAD:%zu | Span:%.2fMB | EntryInExec:%d (VA reserve only)",
            isSelf ? "SELF" : "LargeELF",
            reserved ? "VA_OK" : "VA_FAIL",
            loads.size(),
            static_cast<double>(span) / (1024.0 * 1024.0),
            entryInExec ? 1 : 0
        );
    }

    std::fclose(fp);
    env->ReleaseStringUTFChars(jPath, path);
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT void JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeUpdatePadState(
    JNIEnv* /* env */,
    jobject /* thiz */,
    jint buttons,
    jint lx,
    jint ly,
    jint rx,
    jint ry,
    jint l2,
    jint r2
) {
    std::lock_guard<std::mutex> lock(gPadMutex);
    gPadState.buttons = static_cast<uint32_t>(buttons);
    gPadState.lx = static_cast<uint8_t>(std::clamp(static_cast<int>(lx), 0, 255));
    gPadState.ly = static_cast<uint8_t>(std::clamp(static_cast<int>(ly), 0, 255));
    gPadState.rx = static_cast<uint8_t>(std::clamp(static_cast<int>(rx), 0, 255));
    gPadState.ry = static_cast<uint8_t>(std::clamp(static_cast<int>(ry), 0, 255));
    gPadState.l2 = static_cast<uint8_t>(std::clamp(static_cast<int>(l2), 0, 255));
    gPadState.r2 = static_cast<uint8_t>(std::clamp(static_cast<int>(r2), 0, 255));
    gPadState.packetCount++;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeReadPadState(JNIEnv* env, jobject /* thiz */) {
    NativeOrbisPadPacket snap{};
    {
        std::lock_guard<std::mutex> lock(gPadMutex);
        snap = gPadState;
    }
    char out[256];
    std::snprintf(
        out,
        sizeof(out),
        "NativePad | mask=0x%08X | L(%u,%u) R(%u,%u) | L2:%u R2:%u | pkts:%llu",
        snap.buttons,
        static_cast<unsigned>(snap.lx),
        static_cast<unsigned>(snap.ly),
        static_cast<unsigned>(snap.rx),
        static_cast<unsigned>(snap.ry),
        static_cast<unsigned>(snap.l2),
        static_cast<unsigned>(snap.r2),
        static_cast<unsigned long long>(snap.packetCount)
    );
    return env->NewStringUTF(out);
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
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeTestGuestAddressSpace(JNIEnv* env, jobject /* thiz */) {
    long ps = sysconf(_SC_PAGESIZE);
    size_t pageSize = (ps > 0) ? static_cast<size_t>(ps) : 4096U;

    bool r512m = tryReserveVirtualBytes(512ULL * 1024ULL * 1024ULL);
    bool r2g = tryReserveVirtualBytes(2ULL * 1024ULL * 1024ULL * 1024ULL);
    bool r4g = tryReserveVirtualBytes(4ULL * 1024ULL * 1024ULL * 1024ULL);
    bool r8g = tryReserveVirtualBytes(8ULL * 1024ULL * 1024ULL * 1024ULL);

    bool va39 = tryHighVaHint(0x4000000000ULL, pageSize);
    bool va48 = tryHighVaHint(0x10000000000ULL, pageSize);
    const char* vaClass = va48 ? "48-bit (High VA OK)" : (va39 ? "39-bit (~512GB VA)" : "<39-bit VA");

    char buf[512];
    std::snprintf(
        buf,
        sizeof(buf),
        "Guest VA Reserve: 512M:%d | 2G:%d | 4G:%d | 8G:%d\nVA Space: %s",
        r512m ? 1 : 0,
        r2g ? 1 : 0,
        r4g ? 1 : 0,
        r8g ? 1 : 0,
        vaClass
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

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeStartVulkanLoop(
    JNIEnv* env,
    jobject /* thiz */,
    jobject jSurface
) {
    if (jSurface == nullptr) {
        return env->NewStringUTF("Loop:SurfaceNull");
    }
    stopVulkanLoopInternal();

    ANativeWindow* nativeWin = ANativeWindow_fromSurface(env, jSurface);
    if (!nativeWin) {
        return env->NewStringUTF("Loop:ANativeWindowFailed");
    }

    std::lock_guard<std::mutex> lock(gRenderLifecycleMutex);
    gRenderRunning.store(true);
    setRenderStats("RenderPass:Starting...");
    gRenderThread = std::thread(vulkanLoopWorker, nativeWin);
    return env->NewStringUTF("Loop:Started");
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeStopVulkanLoop(
    JNIEnv* env,
    jobject /* thiz */
) {
    stopVulkanLoopInternal();
    return env->NewStringUTF(getRenderStats().c_str());
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeGetVulkanLoopStats(
    JNIEnv* env,
    jobject /* thiz */
) {
    return env->NewStringUTF(getRenderStats().c_str());
}

// Dynamic AAudio ABI typedefs
struct AAudioStreamBuilder;
struct AAudioStream;
using PFN_AAudio_createStreamBuilder = int32_t (*)(AAudioStreamBuilder**);
using PFN_AAudioStreamBuilder_setDirection = void (*)(AAudioStreamBuilder*, int32_t);
using PFN_AAudioStreamBuilder_setSampleRate = void (*)(AAudioStreamBuilder*, int32_t);
using PFN_AAudioStreamBuilder_setChannelCount = void (*)(AAudioStreamBuilder*, int32_t);
using PFN_AAudioStreamBuilder_setFormat = void (*)(AAudioStreamBuilder*, int32_t);
using PFN_AAudioStreamBuilder_setPerformanceMode = void (*)(AAudioStreamBuilder*, int32_t);
using PFN_AAudioStreamBuilder_openStream = int32_t (*)(AAudioStreamBuilder*, AAudioStream**);
using PFN_AAudioStreamBuilder_delete = int32_t (*)(AAudioStreamBuilder*);
using PFN_AAudioStream_getSampleRate = int32_t (*)(AAudioStream*);
using PFN_AAudioStream_getChannelCount = int32_t (*)(AAudioStream*);
using PFN_AAudioStream_getFramesPerBurst = int32_t (*)(AAudioStream*);
using PFN_AAudioStream_getBufferCapacityInFrames = int32_t (*)(AAudioStream*);
using PFN_AAudioStream_getPerformanceMode = int32_t (*)(AAudioStream*);
using PFN_AAudioStream_requestStart = int32_t (*)(AAudioStream*);
using PFN_AAudioStream_write = int32_t (*)(AAudioStream*, const void*, int32_t, int64_t);
using PFN_AAudioStream_requestStop = int32_t (*)(AAudioStream*);
using PFN_AAudioStream_close = int32_t (*)(AAudioStream*);

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeTestAudioOut(
    JNIEnv* env,
    jobject /* thiz */,
    jboolean playTone
) {
    void* lib = dlopen("libaaudio.so", RTLD_NOW);
    if (!lib) {
        return env->NewStringUTF("AAudio:Unavailable (libaaudio.so missing)");
    }

    auto createBuilder = reinterpret_cast<PFN_AAudio_createStreamBuilder>(dlsym(lib, "AAudio_createStreamBuilder"));
    auto setDir = reinterpret_cast<PFN_AAudioStreamBuilder_setDirection>(dlsym(lib, "AAudioStreamBuilder_setDirection"));
    auto setRate = reinterpret_cast<PFN_AAudioStreamBuilder_setSampleRate>(dlsym(lib, "AAudioStreamBuilder_setSampleRate"));
    auto setCh = reinterpret_cast<PFN_AAudioStreamBuilder_setChannelCount>(dlsym(lib, "AAudioStreamBuilder_setChannelCount"));
    auto setFmt = reinterpret_cast<PFN_AAudioStreamBuilder_setFormat>(dlsym(lib, "AAudioStreamBuilder_setFormat"));
    auto setPerf = reinterpret_cast<PFN_AAudioStreamBuilder_setPerformanceMode>(dlsym(lib, "AAudioStreamBuilder_setPerformanceMode"));
    auto openStream = reinterpret_cast<PFN_AAudioStreamBuilder_openStream>(dlsym(lib, "AAudioStreamBuilder_openStream"));
    auto delBuilder = reinterpret_cast<PFN_AAudioStreamBuilder_delete>(dlsym(lib, "AAudioStreamBuilder_delete"));
    auto getRate = reinterpret_cast<PFN_AAudioStream_getSampleRate>(dlsym(lib, "AAudioStream_getSampleRate"));
    auto getCh = reinterpret_cast<PFN_AAudioStream_getChannelCount>(dlsym(lib, "AAudioStream_getChannelCount"));
    auto getBurst = reinterpret_cast<PFN_AAudioStream_getFramesPerBurst>(dlsym(lib, "AAudioStream_getFramesPerBurst"));
    auto getCap = reinterpret_cast<PFN_AAudioStream_getBufferCapacityInFrames>(dlsym(lib, "AAudioStream_getBufferCapacityInFrames"));
    auto getPerf = reinterpret_cast<PFN_AAudioStream_getPerformanceMode>(dlsym(lib, "AAudioStream_getPerformanceMode"));
    auto reqStart = reinterpret_cast<PFN_AAudioStream_requestStart>(dlsym(lib, "AAudioStream_requestStart"));
    auto writeFrames = reinterpret_cast<PFN_AAudioStream_write>(dlsym(lib, "AAudioStream_write"));
    auto reqStop = reinterpret_cast<PFN_AAudioStream_requestStop>(dlsym(lib, "AAudioStream_requestStop"));
    auto closeStream = reinterpret_cast<PFN_AAudioStream_close>(dlsym(lib, "AAudioStream_close"));

    if (!createBuilder || !openStream || !delBuilder || !closeStream || !getRate || !getCh || !getBurst || !getCap) {
        dlclose(lib);
        return env->NewStringUTF("AAudio:MissingSymbols");
    }

    AAudioStreamBuilder* builder = nullptr;
    if (createBuilder(&builder) != 0 || !builder) {
        dlclose(lib);
        return env->NewStringUTF("AAudio:BuilderFailed");
    }

    if (setDir) setDir(builder, 0);
    if (setRate) setRate(builder, 48000);
    if (setCh) setCh(builder, 2);
    if (setFmt) setFmt(builder, 1);
    if (setPerf) setPerf(builder, 12);

    AAudioStream* stream = nullptr;
    int32_t openRes = openStream(builder, &stream);
    if (openRes != 0 || !stream) {
        if (setPerf) setPerf(builder, 10);
        openRes = openStream(builder, &stream);
    }
    delBuilder(builder);

    if (openRes != 0 || !stream) {
        dlclose(lib);
        char b[128];
        std::snprintf(b, sizeof(b), "AAudio:OpenFailed(%d)", openRes);
        return env->NewStringUTF(b);
    }

    int32_t actualRate = getRate(stream);
    int32_t actualCh = getCh(stream);
    int32_t burst = getBurst(stream);
    int32_t cap = getCap(stream);
    int32_t perf = getPerf ? getPerf(stream) : -1;
    const char* perfName = (perf == 12) ? "LOW_LATENCY" : ((perf == 11) ? "POWER_SAVING" : "NORMAL");

    int32_t writtenTotal = 0;
    if (playTone == JNI_TRUE && reqStart && writeFrames && reqStop && actualRate > 0 && actualCh > 0) {
        if (reqStart(stream) == 0) {
            const int32_t totalFrames = actualRate / 4;
            const int32_t chunkFrames = 512;
            std::vector<int16_t> pcm(static_cast<size_t>(chunkFrames * actualCh), 0);
            const double twoPi = 6.283185307179586;
            int32_t frameCursor = 0;
            while (frameCursor < totalFrames) {
                int32_t n = (totalFrames - frameCursor < chunkFrames) ? (totalFrames - frameCursor) : chunkFrames;
                for (int32_t i = 0; i < n; ++i) {
                    double t = static_cast<double>(frameCursor + i) / static_cast<double>(actualRate);
                    int16_t sample = static_cast<int16_t>(std::sin(twoPi * 440.0 * t) * 4200.0);
                    for (int32_t c = 0; c < actualCh; ++c) {
                        pcm[static_cast<size_t>(i * actualCh + c)] = sample;
                    }
                }
                int32_t resW = writeFrames(stream, pcm.data(), n, 200000000LL);
                if (resW <= 0) break;
                writtenTotal += resW;
                frameCursor += n;
            }
            reqStop(stream);
        }
    }

    closeStream(stream);
    dlclose(lib);

    char out[256];
    if (playTone == JNI_TRUE) {
        std::snprintf(
            out,
            sizeof(out),
            "AAudio:OK | %dHz %dch | Burst:%d Cap:%d | %s | Played:%d frames",
            actualRate, actualCh, burst, cap, perfName, writtenTotal
        );
    } else {
        std::snprintf(
            out,
            sizeof(out),
            "AAudio:OK | %dHz %dch | Burst:%d Cap:%d | Mode:%s",
            actualRate, actualCh, burst, cap, perfName
        );
    }
    return env->NewStringUTF(out);
}
