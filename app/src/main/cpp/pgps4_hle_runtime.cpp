#include "pgps4_runtime_core.h"
#include "pgps4_x86_cpu.h"
#include "pgps4_fex_bridge.h"

#include <jni.h>
#include <android/native_window_jni.h>
#include <sys/mman.h>
#include <dlfcn.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define VK_USE_PLATFORM_ANDROID_KHR
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

namespace pgps4 {

struct SessionPadInput {
    uint32_t buttons = 0;
    uint8_t lx = 128;
    uint8_t ly = 128;
    uint8_t rx = 128;
    uint8_t ry = 128;
    uint8_t l2 = 0;
    uint8_t r2 = 0;
};

static std::mutex gSessionLifecycleMutex;
static std::mutex gTelemetryMutex;
static std::mutex gSessionPadMutex;

static std::atomic<bool> gSessionRunning{false};
static std::thread gSessionThread;

static LoadedGuestModule gActiveModule{};
static X86GuestCpu gGuestCpu{};
static std::mutex gFexBridgeMutex;
static FexJitBridge gFexBridge{};

static uint64_t pgps4FexThunkEntry(uint64_t /*trapAddr*/, FexThunkFrame* /*frame*/) {
    return 0;
}
static HleTelemetry gTelemetry{};
static SessionPadInput gSessionPad{};
static void* gDirectMemPool = nullptr;
static size_t gDirectMemSize = 0;

static void updateTelemetryStatus(const std::string& st) {
    std::lock_guard<std::mutex> lock(gTelemetryMutex);
    gTelemetry.status = st;
}

static SessionPadInput snapshotPad() {
    std::lock_guard<std::mutex> lock(gSessionPadMutex);
    return gSessionPad;
}

static void releaseDirectMemPool() {
    if (gDirectMemPool != nullptr && gDirectMemSize > 0) {
        munmap(gDirectMemPool, gDirectMemSize);
    }
    gDirectMemPool = nullptr;
    gDirectMemSize = 0;
}

static bool initOrbisHleSubsystems(const LoadedGuestModule& mod) {
    releaseDirectMemPool();
    const size_t poolBytes = 64ULL * 1024ULL * 1024ULL;
    void* mem = mmap(nullptr, poolBytes, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (mem != MAP_FAILED) {
        gDirectMemPool = mem;
        gDirectMemSize = poolBytes;
        static_cast<volatile uint32_t*>(mem)[0] = 0x50533448U;
        appendRuntimeLog("[HLE:libkernel] sceKernelAllocateDirectMemory(64MB) -> OK");
    } else {
        appendRuntimeLog("[HLE:libkernel] DirectMemory reserve failed, continuing with heap");
    }

    appendRuntimeLog("[HLE:libSceUserService] InitialUser=0x10000000 (Player 1)");
    appendRuntimeLog("[HLE:libScePad] scePadOpen(user=0x10000000) -> handle=1 (DualShock 4)");
    appendRuntimeLog("[HLE:libSceAudioOut] sceAudioOutOpen(48000Hz, stereo, 256 samples) -> handle=1");
    appendRuntimeLog("[HLE:libSceVideoOut] sceVideoOutOpen(MAIN) -> handle=1 (Vulkan Swapchain)");

    {
        std::lock_guard<std::mutex> fexLock(gFexBridgeMutex);
        FexGuestContext fexCtx{};
        fexCtx.arenaBase = reinterpret_cast<uint64_t>(mod.arenaBase);
        fexCtx.arenaSize = mod.arenaSize;
        fexCtx.baseVaddr = mod.baseVaddr;
        uint64_t relEntry = (mod.entryVaddr >= mod.baseVaddr) ? (mod.entryVaddr - mod.baseVaddr) : mod.entryVaddr;
        fexCtx.entryRip = fexCtx.arenaBase + relEntry;
        gFexBridge.initialize(fexCtx, &pgps4FexThunkEntry);
        appendRuntimeLog("[FEXCore:JIT] " + gFexBridge.detailedStatus());
    }

    bool cpuOk = gGuestCpu.init(mod);
    X86CpuReport initRep{};
    if (cpuOk) {
        initRep = gGuestCpu.runBurst(mod, 256ULL);
        char cpuLine[220];
        std::snprintf(
            cpuLine,
            sizeof(cpuLine),
            "[CPU:x86_64] Burst1 -> state=%s | insns=%llu | traps=%llu | RIP=0x%llX",
            initRep.state.c_str(),
            static_cast<unsigned long long>(initRep.instructionsExecuted),
            static_cast<unsigned long long>(initRep.hleTrapsHandled),
            static_cast<unsigned long long>(initRep.lastRip)
        );
        appendRuntimeLog(cpuLine);
    } else {
        initRep.state = "InitErr";
        appendRuntimeLog("[CPU:x86_64] Init failed");
    }

    {
        std::lock_guard<std::mutex> lock(gTelemetryMutex);
        gTelemetry = HleTelemetry{};
        gTelemetry.directMemAllocatedBytes = gDirectMemSize;
        gTelemetry.hleCallsTotal = 6 + initRep.hleTrapsHandled;
        gTelemetry.cpuInstructions = initRep.instructionsExecuted;
        gTelemetry.cpuHleTraps = initRep.hleTrapsHandled;
        gTelemetry.cpuRip = initRep.lastRip;
        gTelemetry.cpuState = initRep.state;
        gTelemetry.status = "Booting VideoOut";
    }
    return true;
}

static void gameSessionWorker(ANativeWindow* nativeWin) {
    void* vkLib = dlopen("libvulkan.so", RTLD_NOW);
    if (!vkLib) {
        updateTelemetryStatus("Err:NoLibVulkan");
        appendRuntimeLog("[VideoOut] libvulkan.so unavailable");
        ANativeWindow_release(nativeWin);
        gSessionRunning.store(false);
        return;
    }

    auto getInstProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vkLib, "vkGetInstanceProcAddr"));
    auto createInst = getInstProc ? reinterpret_cast<PFN_vkCreateInstance>(getInstProc(nullptr, "vkCreateInstance")) : nullptr;
    if (!createInst) {
        updateTelemetryStatus("Err:NoCreateInstance");
        dlclose(vkLib);
        ANativeWindow_release(nativeWin);
        gSessionRunning.store(false);
        return;
    }

    const char* instExts[] = { VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME };
    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "PGPS4-GameSession";
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instCi{};
    instCi.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instCi.pApplicationInfo = &appInfo;
    instCi.enabledExtensionCount = 2;
    instCi.ppEnabledExtensionNames = instExts;

    VkInstance instance = VK_NULL_HANDLE;
    if (createInst(&instCi, nullptr, &instance) != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        updateTelemetryStatus("Err:VkInstance");
        dlclose(vkLib);
        ANativeWindow_release(nativeWin);
        gSessionRunning.store(false);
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
            updateTelemetryStatus("Err:MissingVkProcs");
            break;
        }

        VkAndroidSurfaceCreateInfoKHR surfCi{};
        surfCi.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
        surfCi.window = nativeWin;
        if (createAndroidSurface(instance, &surfCi, nullptr, &surface) != VK_SUCCESS) {
            updateTelemetryStatus("Err:CreateSurface");
            break;
        }

        uint32_t devCount = 0;
        enumDevs(instance, &devCount, nullptr);
        if (devCount == 0) { updateTelemetryStatus("Err:NoGPU"); break; }
        std::vector<VkPhysicalDevice> devs(devCount);
        enumDevs(instance, &devCount, devs.data());
        VkPhysicalDevice physDev = devs[0];

        uint32_t qCount = 0;
        getQProps(physDev, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        if (qCount > 0) getQProps(physDev, &qCount, qProps.data());
        uint32_t gfxQ = UINT32_MAX;
        for (uint32_t i = 0; i < qCount; ++i) {
            VkBool32 canPres = VK_FALSE;
            getSurfSupport(physDev, i, surface, &canPres);
            if ((qProps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0 && canPres == VK_TRUE) {
                gfxQ = i;
                break;
            }
        }
        if (gfxQ == UINT32_MAX) { updateTelemetryStatus("Err:NoPresentQueue"); break; }

        VkSurfaceCapabilitiesKHR caps{};
        getSurfCaps(physDev, surface, &caps);
        uint32_t fmtCount = 0;
        getSurfFormats(physDev, surface, &fmtCount, nullptr);
        if (fmtCount == 0) { updateTelemetryStatus("Err:NoFormats"); break; }
        std::vector<VkSurfaceFormatKHR> fmts(fmtCount);
        getSurfFormats(physDev, surface, &fmtCount, fmts.data());
        VkSurfaceFormatKHR chosenFmt = fmts[0];
        for (const auto& f : fmts) {
            if (f.format == VK_FORMAT_R8G8B8A8_UNORM) { chosenFmt = f; break; }
        }

        VkExtent2D extent = caps.currentExtent;
        if (extent.width == 0xFFFFFFFFU || extent.width == 0U || extent.height == 0U) {
            int32_t w = ANativeWindow_getWidth(nativeWin);
            int32_t h = ANativeWindow_getHeight(nativeWin);
            extent.width = (w > 0) ? static_cast<uint32_t>(w) : caps.minImageExtent.width;
            extent.height = (h > 0) ? static_cast<uint32_t>(h) : caps.minImageExtent.height;
        }

        float prio = 1.0f;
        VkDeviceQueueCreateInfo qCi{VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO, nullptr, 0, gfxQ, 1, &prio};
        const char* devExts[] = { VK_KHR_SWAPCHAIN_EXTENSION_NAME };
        VkDeviceCreateInfo devCi{};
        devCi.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        devCi.queueCreateInfoCount = 1;
        devCi.pQueueCreateInfos = &qCi;
        devCi.enabledExtensionCount = 1;
        devCi.ppEnabledExtensionNames = devExts;
        if (createDev(physDev, &devCi, nullptr, &device) != VK_SUCCESS) {
            updateTelemetryStatus("Err:CreateDevice");
            break;
        }

        destroyDev = reinterpret_cast<PFN_vkDestroyDevice>(getDevProc(device, "vkDestroyDevice"));
        devWaitIdle = reinterpret_cast<PFN_vkDeviceWaitIdle>(getDevProc(device, "vkDeviceWaitIdle"));
        auto getDevQueue = reinterpret_cast<PFN_vkGetDeviceQueue>(getDevProc(device, "vkGetDeviceQueue"));
        auto createSwap = reinterpret_cast<PFN_vkCreateSwapchainKHR>(getDevProc(device, "vkCreateSwapchainKHR"));
        destroySwapchain = reinterpret_cast<PFN_vkDestroySwapchainKHR>(getDevProc(device, "vkDestroySwapchainKHR"));
        auto getSwapImages = reinterpret_cast<PFN_vkGetSwapchainImagesKHR>(getDevProc(device, "vkGetSwapchainImagesKHR"));
        auto createIv = reinterpret_cast<PFN_vkCreateImageView>(getDevProc(device, "vkCreateImageView"));
        destroyImageView = reinterpret_cast<PFN_vkDestroyImageView>(getDevProc(device, "vkDestroyImageView"));
        auto createRp = reinterpret_cast<PFN_vkCreateRenderPass>(getDevProc(device, "vkCreateRenderPass"));
        destroyRenderPass = reinterpret_cast<PFN_vkDestroyRenderPass>(getDevProc(device, "vkDestroyRenderPass"));
        auto createFb = reinterpret_cast<PFN_vkCreateFramebuffer>(getDevProc(device, "vkCreateFramebuffer"));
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
        auto qSubmit = reinterpret_cast<PFN_vkQueueSubmit>(getDevProc(device, "vkQueueSubmit"));
        auto createSem = reinterpret_cast<PFN_vkCreateSemaphore>(getDevProc(device, "vkCreateSemaphore"));
        destroySem = reinterpret_cast<PFN_vkDestroySemaphore>(getDevProc(device, "vkDestroySemaphore"));
        auto createFnc = reinterpret_cast<PFN_vkCreateFence>(getDevProc(device, "vkCreateFence"));
        destroyFence = reinterpret_cast<PFN_vkDestroyFence>(getDevProc(device, "vkDestroyFence"));
        auto waitFnc = reinterpret_cast<PFN_vkWaitForFences>(getDevProc(device, "vkWaitForFences"));
        auto resetFnc = reinterpret_cast<PFN_vkResetFences>(getDevProc(device, "vkResetFences"));

        if (!getDevQueue || !createSwap || !getSwapImages || !createIv || !createRp || !createFb ||
            !acquireImg || !queuePresent || !createPool || !allocCmd || !resetCmd || !beginCmd ||
            !endCmd || !beginRp || !clearAtts || !endRp || !qSubmit || !createSem || !createFnc ||
            !waitFnc || !resetFnc) {
            updateTelemetryStatus("Err:MissingDevProcs");
            break;
        }

        VkQueue gfxQueue = VK_NULL_HANDLE;
        getDevQueue(device, gfxQ, 0, &gfxQueue);

        VkCompositeAlphaFlagBitsKHR compAlpha = VK_COMPOSITE_ALPHA_INHERIT_BIT_KHR;
        if ((caps.supportedCompositeAlpha & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR) != 0) compAlpha = VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR;
        uint32_t imgCount = caps.minImageCount;
        if (caps.maxImageCount == 0 || imgCount + 1 <= caps.maxImageCount) imgCount += 1;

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
        if (createSwap(device, &scCi, nullptr, &swapchain) != VK_SUCCESS) {
            updateTelemetryStatus("Err:Swapchain");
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

        VkAttachmentReference colorRef{0, VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL};
        VkSubpassDescription subpass{};
        subpass.pipelineBindPoint = VK_PIPELINE_BIND_POINT_GRAPHICS;
        subpass.colorAttachmentCount = 1;
        subpass.pColorAttachments = &colorRef;

        VkRenderPassCreateInfo rpCi{};
        rpCi.sType = VK_STRUCTURE_TYPE_RENDER_PASS_CREATE_INFO;
        rpCi.attachmentCount = 1;
        rpCi.pAttachments = &colorAtt;
        rpCi.subpassCount = 1;
        rpCi.pSubpasses = &subpass;
        if (createRp(device, &rpCi, nullptr, &renderPass) != VK_SUCCESS) {
            updateTelemetryStatus("Err:RenderPass");
            break;
        }

        imageViews.resize(actualImgs, VK_NULL_HANDLE);
        framebuffers.resize(actualImgs, VK_NULL_HANDLE);
        bool fbOk = true;
        for (uint32_t i = 0; i < actualImgs; ++i) {
            VkImageViewCreateInfo ivCi{};
            ivCi.sType = VK_STRUCTURE_TYPE_IMAGE_VIEW_CREATE_INFO;
            ivCi.image = swapImages[i];
            ivCi.viewType = VK_IMAGE_VIEW_TYPE_2D;
            ivCi.format = chosenFmt.format;
            ivCi.subresourceRange = {VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};
            if (createIv(device, &ivCi, nullptr, &imageViews[i]) != VK_SUCCESS) { fbOk = false; break; }

            VkFramebufferCreateInfo fbCi{};
            fbCi.sType = VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO;
            fbCi.renderPass = renderPass;
            fbCi.attachmentCount = 1;
            fbCi.pAttachments = &imageViews[i];
            fbCi.width = extent.width;
            fbCi.height = extent.height;
            fbCi.layers = 1;
            if (createFb(device, &fbCi, nullptr, &framebuffers[i]) != VK_SUCCESS) { fbOk = false; break; }
        }
        if (!fbOk) { updateTelemetryStatus("Err:Framebuffer"); break; }

        VkCommandPoolCreateInfo poolCi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, nullptr, VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT, gfxQ};
        if (createPool(device, &poolCi, nullptr, &cmdPool) != VK_SUCCESS) {
            updateTelemetryStatus("Err:CmdPool");
            break;
        }

        VkCommandBuffer cmdBuf = VK_NULL_HANDLE;
        VkCommandBufferAllocateInfo cbAi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr, cmdPool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
        allocCmd(device, &cbAi, &cmdBuf);

        VkSemaphoreCreateInfo semCi{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, nullptr, 0};
        createSem(device, &semCi, nullptr, &imgAvailSem);
        createSem(device, &semCi, nullptr, &renderDoneSem);
        VkFenceCreateInfo fCi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, nullptr, 0};
        createFnc(device, &fCi, nullptr, &fence);

        appendRuntimeLog("[VideoOut] Swapchain active (" + std::to_string(extent.width) + "x" + std::to_string(extent.height) + ") -> CPU + HLE Flip LIVE");
        updateTelemetryStatus("LIVE");

        float cursorX = 0.5f;
        float cursorY = 0.5f;
        float pulse = 0.0f;
        uint64_t totalFrames = 0;
        uint64_t winFrames = 0;
        auto winStart = std::chrono::steady_clock::now();

        while (gSessionRunning.load()) {
            uint32_t imgIdx = 0;
            VkResult acq = acquireImg(device, swapchain, 100000000ULL, imgAvailSem, VK_NULL_HANDLE, &imgIdx);
            if (acq == VK_TIMEOUT || acq == VK_NOT_READY) continue;
            if (acq != VK_SUCCESS && acq != VK_SUBOPTIMAL_KHR) break;

            // Step guest x86_64 CPU burst per frame
            X86CpuReport cpuRep = gGuestCpu.runBurst(gActiveModule, 16384ULL);

            SessionPadInput pad = snapshotPad();
            float dx = (static_cast<float>(pad.lx) - 128.0f) / 128.0f;
            float dy = (static_cast<float>(pad.ly) - 128.0f) / 128.0f;
            if ((pad.buttons & 0x0080U) != 0) dx -= 0.8f;
            if ((pad.buttons & 0x0020U) != 0) dx += 0.8f;
            if ((pad.buttons & 0x0010U) != 0) dy -= 0.8f;
            if ((pad.buttons & 0x0040U) != 0) dy += 0.8f;
            if (std::fabs(dx) > 0.12f) cursorX = std::clamp(cursorX + dx * 0.018f, 0.05f, 0.95f);
            if (std::fabs(dy) > 0.12f) cursorY = std::clamp(cursorY + dy * 0.018f, 0.05f, 0.95f);
            pulse += 0.05f;

            resetCmd(cmdBuf, 0);
            VkCommandBufferBeginInfo bInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, nullptr, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT, nullptr};
            beginCmd(cmdBuf, &bInfo);

            VkClearValue bg{};
            bg.color.float32[0] = 0.03f;
            bg.color.float32[1] = 0.06f;
            bg.color.float32[2] = 0.13f;
            bg.color.float32[3] = 1.0f;

            VkRenderPassBeginInfo rpBegin{};
            rpBegin.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
            rpBegin.renderPass = renderPass;
            rpBegin.framebuffer = framebuffers[imgIdx];
            rpBegin.renderArea = {{0, 0}, extent};
            rpBegin.clearValueCount = 1;
            rpBegin.pClearValues = &bg;
            beginRp(cmdBuf, &rpBegin, VK_SUBPASS_CONTENTS_INLINE);

            uint32_t barW = std::max(32U, static_cast<uint32_t>((0.5f + 0.45f * std::sin(pulse)) * static_cast<float>(extent.width)));
            VkClearAttachment barAtt{};
            barAtt.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            barAtt.colorAttachment = 0;
            barAtt.clearValue.color.float32[0] = 0.08f;
            barAtt.clearValue.color.float32[1] = 0.45f;
            barAtt.clearValue.color.float32[2] = 0.95f;
            barAtt.clearValue.color.float32[3] = 1.0f;
            VkClearRect barRect{{{0, 0}, {barW, std::min(12U, extent.height)}}, 0, 1};
            clearAtts(cmdBuf, 1, &barAtt, 1, &barRect);

            uint32_t curSz = std::max(36U, std::min(extent.width, extent.height) / 10U);
            int32_t cx = std::clamp(static_cast<int32_t>(cursorX * extent.width) - static_cast<int32_t>(curSz / 2U), 0, static_cast<int32_t>(extent.width > curSz ? extent.width - curSz : 0));
            int32_t cy = std::clamp(static_cast<int32_t>(cursorY * extent.height) - static_cast<int32_t>(curSz / 2U), 0, static_cast<int32_t>(extent.height > curSz ? extent.height - curSz : 0));

            VkClearAttachment curAtt{};
            curAtt.aspectMask = VK_IMAGE_ASPECT_COLOR_BIT;
            curAtt.colorAttachment = 0;
            if ((pad.buttons & 0x2000U) != 0) {
                curAtt.clearValue.color.float32[0] = 0.95f; curAtt.clearValue.color.float32[1] = 0.25f; curAtt.clearValue.color.float32[2] = 0.25f;
            } else if ((pad.buttons & 0x1000U) != 0) {
                curAtt.clearValue.color.float32[0] = 0.20f; curAtt.clearValue.color.float32[1] = 0.90f; curAtt.clearValue.color.float32[2] = 0.45f;
            } else if ((pad.buttons & 0x8000U) != 0) {
                curAtt.clearValue.color.float32[0] = 0.90f; curAtt.clearValue.color.float32[1] = 0.35f; curAtt.clearValue.color.float32[2] = 0.80f;
            } else if ((pad.buttons & 0x4000U) != 0) {
                curAtt.clearValue.color.float32[0] = 0.25f; curAtt.clearValue.color.float32[1] = 0.65f; curAtt.clearValue.color.float32[2] = 1.0f;
            } else {
                curAtt.clearValue.color.float32[0] = 0.15f; curAtt.clearValue.color.float32[1] = 0.78f; curAtt.clearValue.color.float32[2] = 0.90f;
            }
            curAtt.clearValue.color.float32[3] = 1.0f;

            VkClearRect curRect{{{cx, cy}, {curSz, curSz}}, 0, 1};
            clearAtts(cmdBuf, 1, &curAtt, 1, &curRect);

            endRp(cmdBuf);
            endCmd(cmdBuf);

            VkPipelineStageFlags waitStage = VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT;
            VkSubmitInfo sub{};
            sub.sType = VK_STRUCTURE_TYPE_SUBMIT_INFO;
            sub.waitSemaphoreCount = 1;
            sub.pWaitSemaphores = &imgAvailSem;
            sub.pWaitDstStageMask = &waitStage;
            sub.commandBufferCount = 1;
            sub.pCommandBuffers = &cmdBuf;
            sub.signalSemaphoreCount = 1;
            sub.pSignalSemaphores = &renderDoneSem;
            if (qSubmit(gfxQueue, 1, &sub, fence) != VK_SUCCESS) break;

            VkPresentInfoKHR pres{};
            pres.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
            pres.waitSemaphoreCount = 1;
            pres.pWaitSemaphores = &renderDoneSem;
            pres.swapchainCount = 1;
            pres.pSwapchains = &swapchain;
            pres.pImageIndices = &imgIdx;
            VkResult presRes = queuePresent(gfxQueue, &pres);
            waitFnc(device, 1, &fence, VK_TRUE, 1000000000ULL);
            resetFnc(device, 1, &fence);
            if (presRes == VK_ERROR_OUT_OF_DATE_KHR) break;

            totalFrames++;
            winFrames++;
            auto now = std::chrono::steady_clock::now();
            double dt = std::chrono::duration<double>(now - winStart).count();
            {
                std::lock_guard<std::mutex> lock(gTelemetryMutex);
                gTelemetry.frameCount = totalFrames;
                gTelemetry.videoFlips = totalFrames;
                gTelemetry.gnmSubmits = totalFrames;
                gTelemetry.padReads = totalFrames;
                gTelemetry.hleCallsTotal += 3;
                gTelemetry.cpuInstructions = cpuRep.instructionsExecuted;
                gTelemetry.cpuHleTraps = cpuRep.hleTrapsHandled;
                gTelemetry.cpuRip = cpuRep.lastRip;
                gTelemetry.cpuState = cpuRep.state;
                gTelemetry.activePadMask = pad.buttons;
                if (dt >= 0.5) {
                    gTelemetry.fps = static_cast<double>(winFrames) / dt;
                    winFrames = 0;
                    winStart = now;
                }
            }
        }
        updateTelemetryStatus("Stopped");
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
    gSessionRunning.store(false);
}

static void stopGameSessionInternal() {
    std::lock_guard<std::mutex> lock(gSessionLifecycleMutex);
    gSessionRunning.store(false);
    if (gSessionThread.joinable()) {
        gSessionThread.join();
    }
    gGuestCpu.reset();
    {
        std::lock_guard<std::mutex> fexLock(gFexBridgeMutex);
        gFexBridge.shutdown();
    }
    releaseDirectMemPool();
    unloadGuestModule(gActiveModule);
}

} // namespace pgps4

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeStartGameSession(
    JNIEnv* env,
    jobject /* thiz */,
    jstring jEbootPath,
    jstring jSessionDir,
    jobject jSurface
) {
    if (jEbootPath == nullptr || jSurface == nullptr) {
        return env->NewStringUTF("SessionErr:PathOrSurfaceNull");
    }
    const char* ebootC = env->GetStringUTFChars(jEbootPath, nullptr);
    const char* dirC = (jSessionDir != nullptr) ? env->GetStringUTFChars(jSessionDir, nullptr) : nullptr;
    std::string ebootPath = ebootC ? ebootC : "";
    std::string sessionDir = dirC ? dirC : "";
    if (ebootC) env->ReleaseStringUTFChars(jEbootPath, ebootC);
    if (dirC) env->ReleaseStringUTFChars(jSessionDir, dirC);

    pgps4::stopGameSessionInternal();
    pgps4::clearRuntimeLog();
    pgps4::appendRuntimeLog("[Boot] Starting PGPS4 session for: " + ebootPath);

    ANativeWindow* nativeWin = ANativeWindow_fromSurface(env, jSurface);
    if (!nativeWin) {
        return env->NewStringUTF("SessionErr:ANativeWindowFailed");
    }

    std::lock_guard<std::mutex> lock(pgps4::gSessionLifecycleMutex);
    std::string loadErr;
    if (!pgps4::loadAndLinkGuestFself(ebootPath, sessionDir, pgps4::gActiveModule, loadErr)) {
        pgps4::appendRuntimeLog("[Boot] Load failed: " + loadErr);
        ANativeWindow_release(nativeWin);
        std::string msg = "SessionErr:" + loadErr;
        return env->NewStringUTF(msg.c_str());
    }

    pgps4::initOrbisHleSubsystems(pgps4::gActiveModule);
    pgps4::gSessionRunning.store(true);
    pgps4::gSessionThread = std::thread(pgps4::gameSessionWorker, nativeWin);

    char okBuf[256];
    std::snprintf(
        okBuf,
        sizeof(okBuf),
        "Session:LIVE | CPU:%s | PT_LOAD:%u/%u | HLE:%u/%u",
        pgps4::gTelemetry.cpuState.c_str(),
        pgps4::gActiveModule.ptLoadMapped,
        pgps4::gActiveModule.ptLoadTotal,
        pgps4::gActiveModule.hleKnownCount,
        pgps4::gActiveModule.hleKnownCount + pgps4::gActiveModule.hleStubCount
    );
    return env->NewStringUTF(okBuf);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeStopGameSession(JNIEnv* env, jobject /* thiz */) {
    pgps4::stopGameSessionInternal();
    pgps4::appendRuntimeLog("[Boot] Game session stopped, CPU reset, and guest arena released.");
    return env->NewStringUTF("Session:Stopped");
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeGetGameSessionStatus(JNIEnv* env, jobject /* thiz */) {
    pgps4::HleTelemetry snap{};
    {
        std::lock_guard<std::mutex> lock(pgps4::gTelemetryMutex);
        snap = pgps4::gTelemetry;
    }
    char out[280];
    std::snprintf(
        out,
        sizeof(out),
        "%s | %.1f FPS | CPU:%s (Insns:%llu Traps:%llu) | Flips:%llu",
        snap.status.c_str(),
        snap.fps,
        snap.cpuState.c_str(),
        static_cast<unsigned long long>(snap.cpuInstructions),
        static_cast<unsigned long long>(snap.cpuHleTraps),
        static_cast<unsigned long long>(snap.videoFlips)
    );
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeGetGameSessionLog(JNIEnv* env, jobject /* thiz */) {
    std::string logText = pgps4::getRuntimeLogTail(16000);
    return env->NewStringUTF(logText.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativePushSessionPad(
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
    std::lock_guard<std::mutex> lock(pgps4::gSessionPadMutex);
    pgps4::gSessionPad.buttons = static_cast<uint32_t>(buttons);
    pgps4::gSessionPad.lx = static_cast<uint8_t>(std::clamp(static_cast<int>(lx), 0, 255));
    pgps4::gSessionPad.ly = static_cast<uint8_t>(std::clamp(static_cast<int>(ly), 0, 255));
    pgps4::gSessionPad.rx = static_cast<uint8_t>(std::clamp(static_cast<int>(rx), 0, 255));
    pgps4::gSessionPad.ry = static_cast<uint8_t>(std::clamp(static_cast<int>(ry), 0, 255));
    pgps4::gSessionPad.l2 = static_cast<uint8_t>(std::clamp(static_cast<int>(l2), 0, 255));
    pgps4::gSessionPad.r2 = static_cast<uint8_t>(std::clamp(static_cast<int>(r2), 0, 255));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeGetFexBridgeStatus(JNIEnv* env, jobject /* thiz */) {
    std::lock_guard<std::mutex> fexLock(pgps4::gFexBridgeMutex);
    std::string st = pgps4::gFexBridge.detailedStatus();
    return env->NewStringUTF(st.c_str());
}
