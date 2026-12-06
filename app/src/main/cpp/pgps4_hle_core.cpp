#include <jni.h>
#include <sys/mman.h>
#include <pthread.h>
#include <time.h>
#include <unistd.h>
#include <cstdio>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

struct HleWorkerArgs {
    pthread_mutex_t mutex;
    int counter;
};

static void* hlePthreadWorker(void* raw) {
    auto* args = static_cast<HleWorkerArgs*>(raw);
    for (int i = 0; i < 1000; ++i) {
        pthread_mutex_lock(&args->mutex);
        args->counter += 1;
        pthread_mutex_unlock(&args->mutex);
    }
    return nullptr;
}

static uint64_t monotonicUs() {
    struct timespec ts{};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint64_t>(ts.tv_sec) * 1000000ULL +
           static_cast<uint64_t>(ts.tv_nsec) / 1000ULL;
}

static uint32_t makePm4Type3(uint8_t opcode, uint16_t payloadWords) {
    uint32_t countField = (payloadWords > 0U) ? static_cast<uint32_t>(payloadWords - 1U) : 0U;
    return (3U << 30) | ((countField & 0x3FFFU) << 16) | (static_cast<uint32_t>(opcode) << 8);
}

static void pushPm4Packet(std::vector<uint32_t>& stream, uint8_t opcode, const std::vector<uint32_t>& payload) {
    stream.push_back(makePm4Type3(opcode, static_cast<uint16_t>(payload.size())));
    for (uint32_t w : payload) {
        stream.push_back(w);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeRunHleKernelTest(JNIEnv* env, jobject /* thiz */) {
    // 1. Direct Memory (sceKernelAllocateDirectMemory / MapDirectMemory simulation)
    const size_t directBytes = 16ULL * 1024ULL * 1024ULL;
    bool directMemOk = false;
    void* directPtr = mmap(nullptr, directBytes, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (directPtr != MAP_FAILED) {
        auto* words = static_cast<volatile uint32_t*>(directPtr);
        words[0] = 0x5053344DU; // "PS4M"
        words[(directBytes / sizeof(uint32_t)) - 1] = 0xCAFEBABEU;
        if (words[0] == 0x5053344DU && words[(directBytes / sizeof(uint32_t)) - 1] == 0xCAFEBABEU) {
            directMemOk = true;
        }
        munmap(directPtr, directBytes);
    }

    // 2. High-res timer + usleep (sceKernelGetProcessTime / sceKernelUsleep)
    uint64_t t0 = monotonicUs();
    usleep(2000);
    uint64_t t1 = monotonicUs();
    uint64_t sleepDeltaUs = (t1 >= t0) ? (t1 - t0) : 0ULL;
    bool timerOk = (sleepDeltaUs >= 1500ULL && sleepDeltaUs < 100000ULL);

    // 3. Pthread + Mutex (scePthreadCreate / scePthreadMutex)
    HleWorkerArgs args{};
    pthread_mutex_init(&args.mutex, nullptr);
    args.counter = 0;

    pthread_t th1{};
    pthread_t th2{};
    bool pthreadOk = false;
    if (pthread_create(&th1, nullptr, hlePthreadWorker, &args) == 0 &&
        pthread_create(&th2, nullptr, hlePthreadWorker, &args) == 0) {
        pthread_join(th1, nullptr);
        pthread_join(th2, nullptr);
        pthreadOk = (args.counter == 2000);
    }
    pthread_mutex_destroy(&args.mutex);

    bool allOk = directMemOk && timerOk && pthreadOk;
    char out[256];
    std::snprintf(
        out,
        sizeof(out),
        "HLE-Kernel:%s | DirectMem16M:%s | Usleep(2ms):%lluus | Pthread(2x1k):%s",
        allOk ? "OK" : "WARN",
        directMemOk ? "OK" : "FAIL",
        static_cast<unsigned long long>(sleepDeltaUs),
        pthreadOk ? "OK" : "FAIL"
    );
    return env->NewStringUTF(out);
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_ggtech_pgps4_NativeRuntimeBridge_nativeRunGnmPm4DecoderTest(JNIEnv* env, jobject /* thiz */) {
    // Build a real AMD GCN / PS4 GNM PM4 Type-3 command stream
    std::vector<uint32_t> cmd;
    pushPm4Packet(cmd, 0x10, {0x00000000U});                                           // IT_NOP
    pushPm4Packet(cmd, 0x69, {0x00000204U, 0x00000001U, 0x3F800000U});                 // IT_SET_CONTEXT_REG
    pushPm4Packet(cmd, 0x76, {0x00000008U, 0x00001000U, 0x00000000U});                 // IT_SET_SH_REG
    pushPm4Packet(cmd, 0x2D, {0x00000003U, 0x00000001U});                              // IT_DRAW_INDEX_AUTO (3 verts)
    pushPm4Packet(cmd, 0x27, {0x00000006U, 0x00200000U, 0x00000000U, 6U, 1U});         // IT_DRAW_INDEX_2 (6 indices)
    pushPm4Packet(cmd, 0x15, {16U, 16U, 1U, 0x00000001U});                             // IT_DISPATCH_DIRECT
    pushPm4Packet(cmd, 0x47, {0x00000028U, 0x00400000U, 0x00000000U, 1U, 0U});         // IT_EVENT_WRITE_EOP

    size_t cursor = 0;
    int pkts = 0;
    int regWrites = 0;
    int draws = 0;
    int dispatches = 0;
    int eops = 0;
    int malformed = 0;

    while (cursor < cmd.size()) {
        uint32_t hdr = cmd[cursor++];
        uint32_t pktType = (hdr >> 30) & 0x3U;
        if (pktType != 3U) {
            malformed++;
            break;
        }
        uint32_t payloadWords = ((hdr >> 16) & 0x3FFFU) + 1U;
        uint8_t opcode = static_cast<uint8_t>((hdr >> 8) & 0xFFU);
        if (cursor + payloadWords > cmd.size()) {
            malformed++;
            break;
        }

        switch (opcode) {
            case 0x69: // IT_SET_CONTEXT_REG
            case 0x76: // IT_SET_SH_REG
                regWrites++;
                break;
            case 0x2D: // IT_DRAW_INDEX_AUTO
            case 0x27: // IT_DRAW_INDEX_2
                draws++;
                break;
            case 0x15: // IT_DISPATCH_DIRECT
                dispatches++;
                break;
            case 0x47: // IT_EVENT_WRITE_EOP
                eops++;
                break;
            default:
                break;
        }

        cursor += payloadWords;
        pkts++;
    }

    bool ok = (malformed == 0 && cursor == cmd.size() && pkts == 7 && draws == 2 && dispatches == 1 && eops == 1);
    char out[256];
    std::snprintf(
        out,
        sizeof(out),
        "GNM-PM4:%s | Pkts:%d | Regs:%d | Draws:%d | Disp:%d | EOP:%d | Words:%zu/%zu",
        ok ? "OK" : "FAIL",
        pkts,
        regWrites,
        draws,
        dispatches,
        eops,
        cursor,
        cmd.size()
    );
    return env->NewStringUTF(out);
}
