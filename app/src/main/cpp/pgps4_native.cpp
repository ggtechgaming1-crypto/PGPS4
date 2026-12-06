#include <jni.h>
#include <android/native_window_jni.h>
#include <sys/utsname.h>
#include <sys/statvfs.h>
#include <sys/mman.h>
#include <unistd.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <errno.h>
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

// Global state for continuous Vulkan render loop
static std::mutex gRenderLifecycleMutex;
static std::mutex gRenderStatsMutex;
static std::atomic<bool> gRenderRunning{false};
static std::thread gRenderThread;
static std::string gRenderStats = "Loop:Idle";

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
    appInfo.pApplicationName = "PGPS4-Loop";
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
    VkCommandPool cmdPool = VK_NULL_HANDLE;
    VkSemaphore imgAvailSem = VK_NULL_HANDLE;
    VkSemaphore renderDoneSem = VK_NULL_HANDLE;
    VkFence fence = VK_NULL_HANDLE;

    PFN_vkDestroyDevice destroyDev = nullptr;
    PFN_vkDeviceWaitIdle devWaitIdle = nullptr;
    PFN_vkDestroySwapchainKHR destroySwapchain = nullptr;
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
        if ((caps.supportedUsageFlags & VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0) {
            setRenderStats("LoopErr:NoTransferDst");
            break;
        }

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
        auto acquireImg = reinterpret_cast<PFN_vkAcquireNextImageKHR>(getDevProc(device, "vkAcquireNextImageKHR"));
        auto queuePresent = reinterpret_cast<PFN_vkQueuePresentKHR>(getDevProc(device, "vkQueuePresentKHR"));
        auto createPool = reinterpret_cast<PFN_vkCreateCommandPool>(getDevProc(device, "vkCreateCommandPool"));
        destroyCmdPool = reinterpret_cast<PFN_vkDestroyCommandPool>(getDevProc(device, "vkDestroyCommandPool"));
        auto allocCmd = reinterpret_cast<PFN_vkAllocateCommandBuffers>(getDevProc(device, "vkAllocateCommandBuffers"));
        auto resetCmd = reinterpret_cast<PFN_vkResetCommandBuffer>(getDevProc(device, "vkResetCommandBuffer"));
        auto beginCmd = reinterpret_cast<PFN_vkBeginCommandBuffer>(getDevProc(device, "vkBeginCommandBuffer"));
        auto endCmd = reinterpret_cast<PFN_vkEndCommandBuffer>(getDevProc(device, "vkEndCommandBuffer"));
        auto cmdBarrier = reinterpret_cast<PFN_vkCmdPipelineBarrier>(getDevProc(device, "vkCmdPipelineBarrier"));
        auto cmdClear = reinterpret_cast<PFN_vkCmdClearColorImage>(getDevProc(device, "vkCmdClearColorImage"));
        auto queueSubmit = reinterpret_cast<PFN_vkQueueSubmit>(getDevProc(device, "vkQueueSubmit"));
        auto createSem = reinterpret_cast<PFN_vkCreateSemaphore>(getDevProc(device, "vkCreateSemaphore"));
        destroySem = reinterpret_cast<PFN_vkDestroySemaphore>(getDevProc(device, "vkDestroySemaphore"));
        auto createFnc = reinterpret_cast<PFN_vkCreateFence>(getDevProc(device, "vkCreateFence"));
        destroyFence = reinterpret_cast<PFN_vkDestroyFence>(getDevProc(device, "vkDestroyFence"));
        auto waitFnc = reinterpret_cast<PFN_vkWaitForFences>(getDevProc(device, "vkWaitForFences"));
        auto resetFnc = reinterpret_cast<PFN_vkResetFences>(getDevProc(device, "vkResetFences"));

        if (!getDevQueue || !createSwap || !getSwapImages || !acquireImg || !queuePresent ||
            !createPool || !allocCmd || !resetCmd || !beginCmd || !endCmd || !cmdBarrier ||
            !cmdClear || !queueSubmit || !createSem || !createFnc || !waitFnc || !resetFnc) {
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
        scCi.imageUsage = VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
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
        fenceCi.flags = 0;
        createFnc(device, &fenceCi, nullptr, &fence);

        VkImageSubresourceRange range{};
        range.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
        range.baseMipLevel = 0;
        range.levelCount = 1;
        range.baseArrayLayer = 0;
        range.layerCount = 1;

        uint64_t totalFrames = 0;
        uint64_t windowFrames = 0;
        auto windowStart = std::chrono::steady_clock::now();
        float phase = 0.0f;

        setRenderStats("Loop:Running (" + std::to_string(extent.width) + "x" + std::to_string(extent.height) + ")");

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

            VkImageMemoryBarrier toClear{};
            toClear.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            toClear.oldLayout = VK_IMAGE_LAYOUT_UNDEFINED;
            toClear.newLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
            toClear.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            toClear.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            toClear.image = swapImages[imgIdx];
            toClear.subresourceRange = range;
            toClear.srcAccessMask = 0;
            toClear.dstAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
            cmdBarrier(cmdBuf, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0, nullptr, 1, &toClear);

            phase += 0.045f;
            VkClearColorValue clearVal{};
            clearVal.float32[0] = 0.12f + 0.10f * std::sin(phase);
            clearVal.float32[1] = 0.35f + 0.25f * std::sin(phase + 2.0f);
            clearVal.float32[2] = 0.55f + 0.30f * std::sin(phase + 4.0f);
            clearVal.float32[3] = 1.0f;
            cmdClear(cmdBuf, swapImages[imgIdx], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, &clearVal, 1, &range);

            VkImageMemoryBarrier toPresent{};
            toPresent.sType = VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER;
            toPresent.oldLayout = VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
            toPresent.newLayout = VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
            toPresent.srcQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            toPresent.dstQueueFamilyIndex = VK_QUEUE_FAMILY_IGNORED;
            toPresent.image = swapImages[imgIdx];
            toPresent.subresourceRange = range;
            toPresent.srcAccessMask = VK_ACCESS_TRANSFER_WRITE_BIT;
            toPresent.dstAccessMask = 0;
            cmdBarrier(cmdBuf, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT, 0, 0, nullptr, 0, nullptr, 1, &toPresent);
            endCmd(cmdBuf);

            VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_TRANSFER_BIT;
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
                    "Loop:LIVE | %.1f FPS (%.2fms) | Frames:%llu | %ux%u FIFO",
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
            "Loop:Stopped | TotalFrames:%llu | %ux%u",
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
        if (swapchain != VK_NULL_HANDLE && destroySwapchain) destroySwapchain(device, swapchain, nullptr);
        if (destroyDev) destroyDev(device, nullptr);
    }
    if (surface != VK_NULL_HANDLE && destroySurface) destroySurface(instance, surface, nullptr);
    if (destroyInst) destroyInst(instance, nullptr);
    dlclose(vkLib);
    ANativeWindow_release(nativeWin);
    gRenderRunning.store(false);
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
    setRenderStats("Loop:Starting...");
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

// Dynamic AAudio ABI typedefs (compatible across all Android minSdk levels)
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

    if (setDir) setDir(builder, 0);      // AAUDIO_DIRECTION_OUTPUT
    if (setRate) setRate(builder, 48000); // PS4 sceAudioOut standard 48kHz
    if (setCh) setCh(builder, 2);        // Stereo
    if (setFmt) setFmt(builder, 1);      // AAUDIO_FORMAT_PCM_I16
    if (setPerf) setPerf(builder, 12);   // AAUDIO_PERFORMANCE_MODE_LOW_LATENCY

    AAudioStream* stream = nullptr;
    int32_t openRes = openStream(builder, &stream);
    if (openRes != 0 || !stream) {
        if (setPerf) setPerf(builder, 10); // Fallback AAUDIO_PERFORMANCE_MODE_NONE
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
            const int32_t totalFrames = actualRate / 4; // 250ms short test beep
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
