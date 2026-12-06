#include <jni.h>
#include <android/native_window_jni.h>
#include <dlfcn.h>
#include <cstdio>
#include <cstdint>
#include <string>
#include <vector>

#define VK_USE_PLATFORM_ANDROID_KHR
#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

// SPIR-V 1.0 Vertex Shader: 3-vertex RGB triangle from gl_VertexIndex
static const uint32_t kSpirvVertTri[] = {
    0x07230203U, 0x00010000U, 0x00000000U, 46U, 0x00000000U,
    (2U << 16) | 17U, 1U,
    (3U << 16) | 14U, 0U, 1U,
    (8U << 16) | 15U, 0U, 4U, 0x6E69616DU, 0x00000000U, 12U, 15U, 18U,
    (5U << 16) | 72U, 10U, 0U, 11U, 0U,
    (3U << 16) | 71U, 10U, 2U,
    (4U << 16) | 71U, 15U, 11U, 42U,
    (4U << 16) | 71U, 18U, 30U, 0U,
    (2U << 16) | 19U, 2U,
    (3U << 16) | 33U, 3U, 2U,
    (3U << 16) | 22U, 6U, 32U,
    (4U << 16) | 23U, 7U, 6U, 4U,
    (4U << 16) | 21U, 8U, 32U, 1U,
    (4U << 16) | 21U, 9U, 32U, 0U,
    (3U << 16) | 30U, 10U, 7U,
    (4U << 16) | 32U, 11U, 3U, 10U,
    (4U << 16) | 59U, 11U, 12U, 3U,
    (4U << 16) | 32U, 13U, 3U, 7U,
    (4U << 16) | 32U, 14U, 1U, 8U,
    (4U << 16) | 59U, 14U, 15U, 1U,
    (4U << 16) | 59U, 13U, 18U, 3U,
    (4U << 16) | 43U, 8U, 19U, 0U,
    (4U << 16) | 43U, 9U, 20U, 3U,
    (4U << 16) | 28U, 21U, 7U, 20U,
    (4U << 16) | 32U, 22U, 7U, 21U,
    (4U << 16) | 32U, 23U, 7U, 7U,
    (4U << 16) | 43U, 6U, 24U, 0x00000000U,
    (4U << 16) | 43U, 6U, 25U, 0x3F800000U,
    (4U << 16) | 43U, 6U, 26U, 0x3F400000U,
    (4U << 16) | 43U, 6U, 27U, 0xBF400000U,
    (4U << 16) | 43U, 6U, 28U, 0x3E4CCCCDU,
    (4U << 16) | 43U, 6U, 29U, 0x3F000000U,
    (7U << 16) | 44U, 7U, 30U, 24U, 27U, 24U, 25U,
    (7U << 16) | 44U, 7U, 31U, 26U, 26U, 24U, 25U,
    (7U << 16) | 44U, 7U, 32U, 27U, 26U, 24U, 25U,
    (6U << 16) | 44U, 21U, 33U, 30U, 31U, 32U,
    (7U << 16) | 44U, 7U, 34U, 25U, 28U, 28U, 25U,
    (7U << 16) | 44U, 7U, 35U, 28U, 25U, 29U, 25U,
    (7U << 16) | 44U, 7U, 36U, 28U, 29U, 25U, 25U,
    (6U << 16) | 44U, 21U, 37U, 34U, 35U, 36U,
    (5U << 16) | 54U, 2U, 4U, 0U, 3U,
    (2U << 16) | 248U, 5U,
    (4U << 16) | 59U, 22U, 38U, 7U,
    (4U << 16) | 59U, 22U, 39U, 7U,
    (3U << 16) | 62U, 38U, 33U,
    (3U << 16) | 62U, 39U, 37U,
    (4U << 16) | 61U, 8U, 40U, 15U,
    (5U << 16) | 65U, 23U, 41U, 38U, 40U,
    (4U << 16) | 61U, 7U, 42U, 41U,
    (5U << 16) | 65U, 13U, 43U, 12U, 19U,
    (3U << 16) | 62U, 43U, 42U,
    (5U << 16) | 65U, 23U, 44U, 39U, 40U,
    (4U << 16) | 61U, 7U, 45U, 44U,
    (3U << 16) | 62U, 18U, 45U,
    (1U << 16) | 253U,
    (1U << 16) | 56U
};

// SPIR-V 1.0 Fragment Shader: outputs interpolated location 0 color
static const uint32_t kSpirvFragTri[] = {
    0x07230203U, 0x00010000U, 0x00000000U, 14U, 0x00000000U,
    (2U << 16) | 17U, 1U,
    (3U << 16) | 14U, 0U, 1U,
    (7U << 16) | 15U, 4U, 4U, 0x6E69616DU, 0x00000000U, 9U, 11U,
    (3U << 16) | 16U, 4U, 7U,
    (4U << 16) | 71U, 9U, 30U, 0U,
    (4U << 16) | 71U, 11U, 30U, 0U,
    (2U << 16) | 19U, 2U,
    (3U << 16) | 33U, 3U, 2U,
    (3U << 16) | 22U, 6U, 32U,
    (4U << 16) | 23U, 7U, 6U, 4U,
    (4U << 16) | 32U, 8U, 1U, 7U,
    (4U << 16) | 59U, 8U, 9U, 1U,
    (4U << 16) | 32U, 10U, 3U, 7U,
    (4U << 16) | 59U, 10U, 11U, 3U,
    (5U << 16) | 54U, 2U, 4U, 0U, 3U,
    (2U << 16) | 248U, 5U,
    (4U << 16) | 61U, 7U, 12U, 9U,
    (3U << 16) | 62U, 11U, 12U,
    (1U << 16) | 253U,
    (1U << 16) | 56U
};

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeRunGcnShaderDecoderTest(JNIEnv* env, jobject /* thiz */) {
    // Authentic AMD GCN (PS4 GFX7) binary microcode stream:
    // 1. s_load_dwordx4 (SMRD, 32-bit): bits 31..27 = 0x18 -> 0xC0800300
    // 2. s_waitcnt lgkmcnt(0) (SOPP, 32-bit): 0xBF8C007F
    // 3. v_add_f32 (VOP2, 32-bit): bit 31 = 0 -> 0x06000201
    // 4. v_mad_f32 (VOP3, 64-bit): bits 31..26 = 0x34 -> 2 words
    // 5. buffer_load_format_xyzw (MUBUF, 64-bit): bits 31..26 = 0x38 -> 2 words
    // 6. exp pos0 (EXP, 64-bit): bits 31..26 = 0x3E -> 2 words
    // 7. s_endpgm (SOPP, 32-bit): 0xBF810000
    const uint32_t gcnBin[] = {
        0xC0800300U,
        0xBF8C007FU,
        0x06000201U,
        0xD2800000U, 0x00020100U,
        0xE00C0000U, 0x80000000U,
        0xF80008CFU, 0x03020100U,
        0xBF810000U
    };
    const size_t wordCount = sizeof(gcnBin) / sizeof(gcnBin[0]);

    size_t i = 0;
    int totalOps = 0;
    int ops32 = 0;
    int ops64 = 0;
    int sopOps = 0;
    int vopOps = 0;
    int memOps = 0;
    int expOps = 0;
    int sawEndPgm = 0;

    while (i < wordCount) {
        uint32_t w0 = gcnBin[i];
        if ((w0 & 0x80000000U) == 0U) {
            // VOP2 (32-bit)
            vopOps++;
            ops32++;
            i += 1;
        } else if ((w0 & 0xFE000000U) == 0x7E000000U || (w0 & 0xFE000000U) == 0x7C000000U) {
            // VOP1 / VOPC (32-bit)
            vopOps++;
            ops32++;
            i += 1;
        } else if ((w0 & 0xFF800000U) == 0xBF800000U) {
            // SOPP (32-bit)
            sopOps++;
            ops32++;
            uint8_t op = static_cast<uint8_t>((w0 >> 16) & 0x7FU);
            if (op == 1U) sawEndPgm = 1; // s_endpgm
            i += 1;
        } else if ((w0 & 0xF8000000U) == 0xC0000000U) {
            // SMRD (32-bit scalar memory)
            memOps++;
            ops32++;
            i += 1;
        } else if ((w0 & 0xFC000000U) == 0xD0000000U) {
            // VOP3 (64-bit)
            vopOps++;
            ops64++;
            i += 2;
        } else if ((w0 & 0xFC000000U) == 0xE0000000U) {
            // MUBUF (64-bit)
            memOps++;
            ops64++;
            i += 2;
        } else if ((w0 & 0xFC000000U) == 0xF8000000U) {
            // EXP (64-bit)
            expOps++;
            ops64++;
            i += 2;
        } else {
            sopOps++;
            ops32++;
            i += 1;
        }
        totalOps++;
        if (sawEndPgm) break;
    }

    bool ok = (totalOps == 7 && ops32 == 4 && ops64 == 3 && sawEndPgm == 1 && i == wordCount);
    char out[256];
    std::snprintf(
        out,
        sizeof(out),
        "GCN-ISA:%s | Ops:%d (32b:%d 64b:%d) | VOP:%d SOP:%d MEM:%d EXP:%d | ENDPGM:%d",
        ok ? "OK" : "FAIL",
        totalOps, ops32, ops64, vopOps, sopOps, memOps, expOps, sawEndPgm
    );
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeRunVulkanGraphicsTriangleTest(
    JNIEnv* env,
    jobject /* thiz */,
    jobject jSurface
) {
    if (jSurface == nullptr) return env->NewStringUTF("VkTri:SurfaceNull");
    ANativeWindow* nativeWin = ANativeWindow_fromSurface(env, jSurface);
    if (!nativeWin) return env->NewStringUTF("VkTri:ANativeWindowFailed");

    void* vkLib = dlopen("libvulkan.so", RTLD_NOW);
    if (!vkLib) {
        ANativeWindow_release(nativeWin);
        return env->NewStringUTF("VkTri:NoLibVulkan");
    }

    auto getInstProc = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(vkLib, "vkGetInstanceProcAddr"));
    auto createInst = getInstProc ? reinterpret_cast<PFN_vkCreateInstance>(getInstProc(nullptr, "vkCreateInstance")) : nullptr;
    if (!createInst) {
        dlclose(vkLib);
        ANativeWindow_release(nativeWin);
        return env->NewStringUTF("VkTri:NoCreateInstance");
    }

    const char* instExts[] = { VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_ANDROID_SURFACE_EXTENSION_NAME };
    VkApplicationInfo appInfo{};
    appInfo.sType = VK_STRUCTURE_TYPE_APPLICATION_INFO;
    appInfo.pApplicationName = "PGPS4-GfxTri";
    appInfo.apiVersion = VK_API_VERSION_1_1;

    VkInstanceCreateInfo instCi{};
    instCi.sType = VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO;
    instCi.pApplicationInfo = &appInfo;
    instCi.enabledExtensionCount = 2;
    instCi.ppEnabledExtensionNames = instExts;

    VkInstance instance = VK_NULL_HANDLE;
    if (createInst(&instCi, nullptr, &instance) != VK_SUCCESS || instance == VK_NULL_HANDLE) {
        dlclose(vkLib);
        ANativeWindow_release(nativeWin);
        return env->NewStringUTF("VkTri:InstanceFailed");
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
    VkShaderModule vertMod = VK_NULL_HANDLE;
    VkShaderModule fragMod = VK_NULL_HANDLE;
    VkPipelineLayout pipeLayout = VK_NULL_HANDLE;
    VkPipeline gfxPipeline = VK_NULL_HANDLE;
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
    PFN_vkDestroyShaderModule destroyShader = nullptr;
    PFN_vkDestroyPipelineLayout destroyPipeLayout = nullptr;
    PFN_vkDestroyPipeline destroyPipeline = nullptr;
    PFN_vkDestroyCommandPool destroyCmdPool = nullptr;
    PFN_vkDestroySemaphore destroySem = nullptr;
    PFN_vkDestroyFence destroyFence = nullptr;

    std::string msg;
    do {
        if (!createAndroidSurface || !destroySurface || !enumDevs || !getQProps ||
            !getSurfSupport || !getSurfCaps || !getSurfFormats || !createDev || !getDevProc) {
            msg = "VkTri:MissingInstProcs";
            break;
        }

        VkAndroidSurfaceCreateInfoKHR surfCi{};
        surfCi.sType = VK_STRUCTURE_TYPE_ANDROID_SURFACE_CREATE_INFO_KHR;
        surfCi.window = nativeWin;
        if (createAndroidSurface(instance, &surfCi, nullptr, &surface) != VK_SUCCESS) {
            msg = "VkTri:SurfaceFailed";
            break;
        }

        uint32_t devCount = 0;
        enumDevs(instance, &devCount, nullptr);
        if (devCount == 0) { msg = "VkTri:NoDevice"; break; }
        std::vector<VkPhysicalDevice> devs(devCount);
        enumDevs(instance, &devCount, devs.data());
        VkPhysicalDevice physDev = devs[0];

        uint32_t qCount = 0;
        getQProps(physDev, &qCount, nullptr);
        std::vector<VkQueueFamilyProperties> qProps(qCount);
        if (qCount > 0) getQProps(physDev, &qCount, qProps.data());
        uint32_t gfxQ = UINT32_MAX;
        for (uint32_t i = 0; i < qCount; ++i) {
            VkBool32 canPresent = VK_FALSE;
            getSurfSupport(physDev, i, surface, &canPresent);
            if ((qProps[i].queueFlags & VK_QUEUE_GRAPHICS_BIT) != 0 && canPresent == VK_TRUE) {
                gfxQ = i;
                break;
            }
        }
        if (gfxQ == UINT32_MAX) { msg = "VkTri:NoPresentQueue"; break; }

        VkSurfaceCapabilitiesKHR caps{};
        getSurfCaps(physDev, surface, &caps);
        uint32_t fmtCount = 0;
        getSurfFormats(physDev, surface, &fmtCount, nullptr);
        if (fmtCount == 0) { msg = "VkTri:NoFormats"; break; }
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
        VkDeviceQueueCreateInfo qCi{};
        qCi.sType = VK_STRUCTURE_TYPE_DEVICE_QUEUE_CREATE_INFO;
        qCi.queueFamilyIndex = gfxQ;
        qCi.queueCount = 1;
        qCi.pQueuePriorities = &prio;

        const char* devExts[] = { VK_KHR_SWAPCHAIN_EXTENSION_NAME };
        VkDeviceCreateInfo devCi{};
        devCi.sType = VK_STRUCTURE_TYPE_DEVICE_CREATE_INFO;
        devCi.queueCreateInfoCount = 1;
        devCi.pQueueCreateInfos = &qCi;
        devCi.enabledExtensionCount = 1;
        devCi.ppEnabledExtensionNames = devExts;
        if (createDev(physDev, &devCi, nullptr, &device) != VK_SUCCESS) { msg = "VkTri:CreateDevFailed"; break; }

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
        auto createShader = reinterpret_cast<PFN_vkCreateShaderModule>(getDevProc(device, "vkCreateShaderModule"));
        destroyShader = reinterpret_cast<PFN_vkDestroyShaderModule>(getDevProc(device, "vkDestroyShaderModule"));
        auto createPl = reinterpret_cast<PFN_vkCreatePipelineLayout>(getDevProc(device, "vkCreatePipelineLayout"));
        destroyPipeLayout = reinterpret_cast<PFN_vkDestroyPipelineLayout>(getDevProc(device, "vkDestroyPipelineLayout"));
        auto createGfxPipes = reinterpret_cast<PFN_vkCreateGraphicsPipelines>(getDevProc(device, "vkCreateGraphicsPipelines"));
        destroyPipeline = reinterpret_cast<PFN_vkDestroyPipeline>(getDevProc(device, "vkDestroyPipeline"));
        auto acquireImg = reinterpret_cast<PFN_vkAcquireNextImageKHR>(getDevProc(device, "vkAcquireNextImageKHR"));
        auto queuePresent = reinterpret_cast<PFN_vkQueuePresentKHR>(getDevProc(device, "vkQueuePresentKHR"));
        auto createPool = reinterpret_cast<PFN_vkCreateCommandPool>(getDevProc(device, "vkCreateCommandPool"));
        destroyCmdPool = reinterpret_cast<PFN_vkDestroyCommandPool>(getDevProc(device, "vkDestroyCommandPool"));
        auto allocCmd = reinterpret_cast<PFN_vkAllocateCommandBuffers>(getDevProc(device, "vkAllocateCommandBuffers"));
        auto beginCmd = reinterpret_cast<PFN_vkBeginCommandBuffer>(getDevProc(device, "vkBeginCommandBuffer"));
        auto beginRp = reinterpret_cast<PFN_vkCmdBeginRenderPass>(getDevProc(device, "vkCmdBeginRenderPass"));
        auto bindPipe = reinterpret_cast<PFN_vkCmdBindPipeline>(getDevProc(device, "vkCmdBindPipeline"));
        auto cmdDraw = reinterpret_cast<PFN_vkCmdDraw>(getDevProc(device, "vkCmdDraw"));
        auto endRp = reinterpret_cast<PFN_vkCmdEndRenderPass>(getDevProc(device, "vkCmdEndRenderPass"));
        auto endCmd = reinterpret_cast<PFN_vkEndCommandBuffer>(getDevProc(device, "vkEndCommandBuffer"));
        auto qSubmit = reinterpret_cast<PFN_vkQueueSubmit>(getDevProc(device, "vkQueueSubmit"));
        auto createSem = reinterpret_cast<PFN_vkCreateSemaphore>(getDevProc(device, "vkCreateSemaphore"));
        destroySem = reinterpret_cast<PFN_vkDestroySemaphore>(getDevProc(device, "vkDestroySemaphore"));
        auto createFnc = reinterpret_cast<PFN_vkCreateFence>(getDevProc(device, "vkCreateFence"));
        destroyFence = reinterpret_cast<PFN_vkDestroyFence>(getDevProc(device, "vkDestroyFence"));
        auto waitFnc = reinterpret_cast<PFN_vkWaitForFences>(getDevProc(device, "vkWaitForFences"));

        if (!getDevQueue || !createSwap || !getSwapImages || !createIv || !createRp || !createFb ||
            !createShader || !createPl || !createGfxPipes || !acquireImg || !queuePresent ||
            !createPool || !allocCmd || !beginCmd || !beginRp || !bindPipe || !cmdDraw ||
            !endRp || !endCmd || !qSubmit || !createSem || !createFnc || !waitFnc) {
            msg = "VkTri:MissingDevProcs";
            break;
        }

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
        if (createSwap(device, &scCi, nullptr, &swapchain) != VK_SUCCESS) { msg = "VkTri:SwapchainFailed"; break; }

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
        if (createRp(device, &rpCi, nullptr, &renderPass) != VK_SUCCESS) { msg = "VkTri:RenderPassFailed"; break; }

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
        if (!fbOk) { msg = "VkTri:FramebufferFailed"; break; }

        VkShaderModuleCreateInfo vsCi{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, nullptr, 0, sizeof(kSpirvVertTri), kSpirvVertTri};
        VkShaderModuleCreateInfo fsCi{VK_STRUCTURE_TYPE_SHADER_MODULE_CREATE_INFO, nullptr, 0, sizeof(kSpirvFragTri), kSpirvFragTri};
        if (createShader(device, &vsCi, nullptr, &vertMod) != VK_SUCCESS ||
            createShader(device, &fsCi, nullptr, &fragMod) != VK_SUCCESS) {
            msg = "VkTri:ShaderModuleFailed";
            break;
        }

        VkPipelineLayoutCreateInfo plCi{};
        plCi.sType = VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO;
        if (createPl(device, &plCi, nullptr, &pipeLayout) != VK_SUCCESS) { msg = "VkTri:PipeLayoutFailed"; break; }

        VkPipelineShaderStageCreateInfo stages[2]{};
        stages[0].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
        stages[0].module = vertMod;
        stages[0].pName = "main";
        stages[1].sType = VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO;
        stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
        stages[1].module = fragMod;
        stages[1].pName = "main";

        VkPipelineVertexInputStateCreateInfo viState{};
        viState.sType = VK_STRUCTURE_TYPE_PIPELINE_VERTEX_INPUT_STATE_CREATE_INFO;

        VkPipelineInputAssemblyStateCreateInfo iaState{};
        iaState.sType = VK_STRUCTURE_TYPE_PIPELINE_INPUT_ASSEMBLY_STATE_CREATE_INFO;
        iaState.topology = VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST;

        VkViewport vp{0.0f, 0.0f, static_cast<float>(extent.width), static_cast<float>(extent.height), 0.0f, 1.0f};
        VkRect2D scissor{{0, 0}, extent};
        VkPipelineViewportStateCreateInfo vpState{};
        vpState.sType = VK_STRUCTURE_TYPE_PIPELINE_VIEWPORT_STATE_CREATE_INFO;
        vpState.viewportCount = 1;
        vpState.pViewports = &vp;
        vpState.scissorCount = 1;
        vpState.pScissors = &scissor;

        VkPipelineRasterizationStateCreateInfo rast{};
        rast.sType = VK_STRUCTURE_TYPE_PIPELINE_RASTERIZATION_STATE_CREATE_INFO;
        rast.polygonMode = VK_POLYGON_MODE_FILL;
        rast.cullMode = VK_CULL_MODE_NONE;
        rast.frontFace = VK_FRONT_FACE_CLOCKWISE;
        rast.lineWidth = 1.0f;

        VkPipelineMultisampleStateCreateInfo ms{};
        ms.sType = VK_STRUCTURE_TYPE_PIPELINE_MULTISAMPLE_STATE_CREATE_INFO;
        ms.rasterizationSamples = VK_SAMPLE_COUNT_1_BIT;

        VkPipelineColorBlendAttachmentState cbAtt{};
        cbAtt.colorWriteMask = VK_COLOR_COMPONENT_R_BIT | VK_COLOR_COMPONENT_G_BIT | VK_COLOR_COMPONENT_B_BIT | VK_COLOR_COMPONENT_A_BIT;
        VkPipelineColorBlendStateCreateInfo cb{};
        cb.sType = VK_STRUCTURE_TYPE_PIPELINE_COLOR_BLEND_STATE_CREATE_INFO;
        cb.attachmentCount = 1;
        cb.pAttachments = &cbAtt;

        VkGraphicsPipelineCreateInfo gpCi{};
        gpCi.sType = VK_STRUCTURE_TYPE_GRAPHICS_PIPELINE_CREATE_INFO;
        gpCi.stageCount = 2;
        gpCi.pStages = stages;
        gpCi.pVertexInputState = &viState;
        gpCi.pInputAssemblyState = &iaState;
        gpCi.pViewportState = &vpState;
        gpCi.pRasterizationState = &rast;
        gpCi.pMultisampleState = &ms;
        gpCi.pColorBlendState = &cb;
        gpCi.layout = pipeLayout;
        gpCi.renderPass = renderPass;
        gpCi.subpass = 0;

        VkResult pipeRes = createGfxPipes(device, VK_NULL_HANDLE, 1, &gpCi, nullptr, &gfxPipeline);
        if (pipeRes != VK_SUCCESS || gfxPipeline == VK_NULL_HANDLE) {
            msg = "VkTri:GfxPipelineErr(" + std::to_string(static_cast<int>(pipeRes)) + ")";
            break;
        }

        VkCommandPoolCreateInfo poolCi{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO, nullptr, 0, gfxQ};
        if (createPool(device, &poolCi, nullptr, &cmdPool) != VK_SUCCESS) { msg = "VkTri:CmdPoolFailed"; break; }

        VkCommandBuffer cmdBuf = VK_NULL_HANDLE;
        VkCommandBufferAllocateInfo cbAi{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO, nullptr, cmdPool, VK_COMMAND_BUFFER_LEVEL_PRIMARY, 1};
        allocCmd(device, &cbAi, &cmdBuf);

        VkSemaphoreCreateInfo semCi{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, nullptr, 0};
        createSem(device, &semCi, nullptr, &imgAvailSem);
        createSem(device, &semCi, nullptr, &renderDoneSem);
        VkFenceCreateInfo fCi{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO, nullptr, 0};
        createFnc(device, &fCi, nullptr, &fence);

        uint32_t imgIdx = 0;
        VkResult acqRes = acquireImg(device, swapchain, 2000000000ULL, imgAvailSem, VK_NULL_HANDLE, &imgIdx);
        if (acqRes != VK_SUCCESS && acqRes != VK_SUBOPTIMAL_KHR) { msg = "VkTri:AcquireFailed"; break; }

        VkCommandBufferBeginInfo bInfo{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO, nullptr, VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT, nullptr};
        beginCmd(cmdBuf, &bInfo);

        VkClearValue clearCol{};
        clearCol.color.float32[0] = 0.05f;
        clearCol.color.float32[1] = 0.07f;
        clearCol.color.float32[2] = 0.12f;
        clearCol.color.float32[3] = 1.0f;

        VkRenderPassBeginInfo rpBegin{};
        rpBegin.sType = VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO;
        rpBegin.renderPass = renderPass;
        rpBegin.framebuffer = framebuffers[imgIdx];
        rpBegin.renderArea = {{0, 0}, extent};
        rpBegin.clearValueCount = 1;
        rpBegin.pClearValues = &clearCol;

        beginRp(cmdBuf, &rpBegin, VK_SUBPASS_CONTENTS_INLINE);
        bindPipe(cmdBuf, VK_PIPELINE_BIND_POINT_GRAPHICS, gfxPipeline);
        cmdDraw(cmdBuf, 3, 1, 0, 0);
        endRp(cmdBuf);
        endCmd(cmdBuf);

        VkQueue q = VK_NULL_HANDLE;
        getDevQueue(device, gfxQ, 0, &q);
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

        if (qSubmit(q, 1, &sub, fence) != VK_SUCCESS) { msg = "VkTri:SubmitFailed"; break; }

        VkPresentInfoKHR pres{};
        pres.sType = VK_STRUCTURE_TYPE_PRESENT_INFO_KHR;
        pres.waitSemaphoreCount = 1;
        pres.pWaitSemaphores = &renderDoneSem;
        pres.swapchainCount = 1;
        pres.pSwapchains = &swapchain;
        pres.pImageIndices = &imgIdx;
        VkResult presRes = queuePresent(q, &pres);
        waitFnc(device, 1, &fence, VK_TRUE, 2000000000ULL);
        if (devWaitIdle) devWaitIdle(device);

        char okBuf[256];
        std::snprintf(
            okBuf,
            sizeof(okBuf),
            "VkGfxPipeline:OK | Drawn SPIR-V RGB Triangle (3 verts, pres=%d) | %ux%u",
            static_cast<int>(presRes), extent.width, extent.height
        );
        msg = okBuf;
    } while (false);

    if (device != VK_NULL_HANDLE) {
        if (devWaitIdle) devWaitIdle(device);
        if (fence != VK_NULL_HANDLE && destroyFence) destroyFence(device, fence, nullptr);
        if (imgAvailSem != VK_NULL_HANDLE && destroySem) destroySem(device, imgAvailSem, nullptr);
        if (renderDoneSem != VK_NULL_HANDLE && destroySem) destroySem(device, renderDoneSem, nullptr);
        if (cmdPool != VK_NULL_HANDLE && destroyCmdPool) destroyCmdPool(device, cmdPool, nullptr);
        if (gfxPipeline != VK_NULL_HANDLE && destroyPipeline) destroyPipeline(device, gfxPipeline, nullptr);
        if (pipeLayout != VK_NULL_HANDLE && destroyPipeLayout) destroyPipeLayout(device, pipeLayout, nullptr);
        if (vertMod != VK_NULL_HANDLE && destroyShader) destroyShader(device, vertMod, nullptr);
        if (fragMod != VK_NULL_HANDLE && destroyShader) destroyShader(device, fragMod, nullptr);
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
    return env->NewStringUTF(msg.c_str());
}
