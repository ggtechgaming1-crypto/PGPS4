#include <jni.h>
#include <sys/mman.h>
#include <signal.h>
#include <unistd.h>
#include <dlfcn.h>
#include <cstdio>
#include <cstdint>
#include <chrono>
#include <mutex>
#include <string>
#include <vector>

#define VK_NO_PROTOTYPES
#include <vulkan/vulkan.h>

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

static uint32_t findVkMemTypeAdv(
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

// Minimal SPIR-V 1.0 Compute Shader: data[gl_GlobalInvocationID.x] += 1u
static const uint32_t kSpirvAddOneCompute[] = {
    0x07230203U, 0x00010000U, 0x00000000U, 25U, 0x00000000U,
    (2U << 16) | 17U, 1U,
    (3U << 16) | 14U, 0U, 1U,
    (6U << 16) | 15U, 5U, 4U, 0x6E69616DU, 0x00000000U, 13U,
    (6U << 16) | 16U, 4U, 17U, 1U, 1U, 1U,
    (4U << 16) | 71U, 13U, 11U, 28U,
    (4U << 16) | 71U, 7U, 6U, 4U,
    (5U << 16) | 72U, 8U, 0U, 35U, 0U,
    (3U << 16) | 71U, 8U, 3U,
    (4U << 16) | 71U, 10U, 34U, 0U,
    (4U << 16) | 71U, 10U, 33U, 0U,
    (2U << 16) | 19U, 2U,
    (3U << 16) | 33U, 3U, 2U,
    (4U << 16) | 21U, 6U, 32U, 0U,
    (3U << 16) | 29U, 7U, 6U,
    (3U << 16) | 30U, 8U, 7U,
    (4U << 16) | 32U, 9U, 2U, 8U,
    (4U << 16) | 59U, 9U, 10U, 2U,
    (4U << 16) | 23U, 11U, 6U, 3U,
    (4U << 16) | 32U, 12U, 1U, 11U,
    (4U << 16) | 59U, 12U, 13U, 1U,
    (4U << 16) | 32U, 14U, 1U, 6U,
    (4U << 16) | 32U, 15U, 2U, 6U,
    (4U << 16) | 21U, 16U, 32U, 1U,
    (4U << 16) | 43U, 16U, 17U, 0U,
    (4U << 16) | 43U, 6U, 18U, 0U,
    (4U << 16) | 43U, 6U, 19U, 1U,
    (5U << 16) | 54U, 2U, 4U, 0U, 3U,
    (2U << 16) | 248U, 5U,
    (5U << 16) | 65U, 14U, 20U, 13U, 18U,
    (4U << 16) | 61U, 6U, 21U, 20U,
    (6U << 16) | 65U, 15U, 22U, 10U, 17U, 21U,
    (4U << 16) | 61U, 6U, 23U, 22U,
    (5U << 16) | 128U, 6U, 24U, 23U, 19U,
    (3U << 16) | 62U, 22U, 24U,
    (1U << 16) | 253U,
    (1U << 16) | 56U
};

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
        uint32_t memType = findVkMemTypeAdv(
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
