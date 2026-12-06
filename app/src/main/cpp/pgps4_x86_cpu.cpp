#include "pgps4_x86_cpu.h"

#include <sys/mman.h>
#include <cstdio>
#include <cstring>
#include <cmath>

namespace pgps4 {

X86GuestCpu::~X86GuestCpu() {
    reset();
}

void X86GuestCpu::reset() {
    if (stackBase != nullptr) {
        munmap(stackBase, kGuestStackSize);
        stackBase = nullptr;
    }
    if (tlsBase != nullptr) {
        munmap(tlsBase, kGuestTlsSize);
        tlsBase = nullptr;
    }
    if (heapBase != nullptr) {
        munmap(heapBase, kGuestHeapSize);
        heapBase = nullptr;
    }
    heapVaddrLow = 0;
    heapVaddrHigh = 0;
    heapCursor = 0;
    std::memset(ripHistory, 0, sizeof(ripHistory));
    ripHistIdx = 0;
    lastLoggedTrap.clear();
    uniqueTrapsLogged = 0;
    std::memset(regs, 0, sizeof(regs));
    std::memset(xmm, 0, sizeof(xmm));
    rip = 0;
    rflags = 0x202ULL;
    fsBase = 0;
    stackVaddrLow = 0;
    stackVaddrHigh = 0;
    tlsVaddrLow = 0;
    tlsVaddrHigh = 0;
    totalInsns = 0;
    totalTraps = 0;
    totalSyscalls = 0;
    initialized = false;
    halted = false;
    haltReason.clear();
}

bool X86GuestCpu::init(const LoadedGuestModule& mod) {
    reset();
    if (!mod.loaded || mod.arenaBase == nullptr || mod.arenaSize == 0) {
        return false;
    }

    void* st = mmap(nullptr, kGuestStackSize, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (st == MAP_FAILED) return false;

    void* tls = mmap(nullptr, kGuestTlsSize, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (tls == MAP_FAILED) {
        munmap(st, kGuestStackSize);
        return false;
    }

    stackBase = st;
    stackVaddrLow = reinterpret_cast<uint64_t>(st);
    stackVaddrHigh = stackVaddrLow + kGuestStackSize;

    void* hp = mmap(nullptr, kGuestHeapSize, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_NORESERVE, -1, 0);
    if (hp == MAP_FAILED) {
        munmap(tls, kGuestTlsSize);
        munmap(st, kGuestStackSize);
        return false;
    }
    heapBase = hp;
    heapVaddrLow = reinterpret_cast<uint64_t>(hp);
    heapVaddrHigh = heapVaddrLow + kGuestHeapSize;
    heapCursor = heapVaddrLow + 0x1000ULL;

    tlsBase = tls;
    tlsVaddrLow = reinterpret_cast<uint64_t>(tls);
    tlsVaddrHigh = tlsVaddrLow + kGuestTlsSize;
    // Place FS base in middle of TLS block so both negative (TLS vars) and positive (TCB/canary) offsets work
    fsBase = tlsVaddrLow + (kGuestTlsSize / 2ULL);

    // Initialize Orbis TCB self-pointer at fs:[0x0] and stack canary at fs:[0x28]
    uint64_t canary = 0x504750533443414EULL;
    std::memcpy(reinterpret_cast<uint8_t*>(fsBase), &fsBase, 8);
    std::memcpy(reinterpret_cast<uint8_t*>(fsBase + 0x28ULL), &canary, 8);

    // Copy PT_TLS template if present
    if (mod.tlsFileSize > 0 && mod.tlsFileSize < (kGuestTlsSize / 2ULL) && mod.tlsVaddr >= mod.baseVaddr) {
        uint64_t tlsOff = mod.tlsVaddr - mod.baseVaddr;
        if (tlsOff + mod.tlsFileSize <= mod.arenaSize) {
            uint64_t dst = fsBase - ((mod.tlsMemSize + 15ULL) & ~15ULL);
            if (dst >= tlsVaddrLow) {
                std::memcpy(reinterpret_cast<uint8_t*>(dst),
                            static_cast<uint8_t*>(mod.arenaBase) + tlsOff,
                            static_cast<size_t>(mod.tlsFileSize));
            }
        }
    }

    uint64_t runtimeBase = reinterpret_cast<uint64_t>(mod.arenaBase);
    rip = runtimeBase + (mod.entryVaddr - mod.baseVaddr);
    regs[4] = (stackVaddrHigh - 0x200ULL) & ~0xFULL; // RSP
    regs[5] = regs[4];                                // RBP

    // Prepare Orbis entry args on stack: [argc=1, argv[0]="eboot.bin", NULL]
    uint64_t argStrAddr = stackVaddrHigh - 0x40ULL;
    const char* progName = "eboot.bin";
    std::memcpy(reinterpret_cast<char*>(argStrAddr), progName, 10);
    uint64_t entryArgsAddr = stackVaddrHigh - 0x100ULL;
    uint64_t argcVal = 1;
    uint64_t nullVal = 0;
    std::memcpy(reinterpret_cast<uint8_t*>(entryArgsAddr), &argcVal, 8);
    std::memcpy(reinterpret_cast<uint8_t*>(entryArgsAddr + 8), &argStrAddr, 8);
    std::memcpy(reinterpret_cast<uint8_t*>(entryArgsAddr + 16), &nullVal, 8);
    regs[7] = entryArgsAddr; // RDI = entry args

    push64(mod, kExitSentinelRip);
    initialized = true;

    char buf[240];
    std::snprintf(
        buf,
        sizeof(buf),
        "[CPU:x86_64] Init OK | RIP=0x%llX (VA 0x%llX) | RSP=0x%llX | FS=0x%llX",
        static_cast<unsigned long long>(rip),
        static_cast<unsigned long long>(mod.entryVaddr),
        static_cast<unsigned long long>(regs[4]),
        static_cast<unsigned long long>(fsBase)
    );
    appendRuntimeLog(buf);
    return true;
}

uint8_t* X86GuestCpu::translatePtr(const LoadedGuestModule& mod, uint64_t addr, size_t len) const {
    if (len == 0) return nullptr;
    uint64_t arenaLo = reinterpret_cast<uint64_t>(mod.arenaBase);
    uint64_t arenaHi = arenaLo + mod.arenaSize;
    if (addr >= arenaLo && addr + len <= arenaHi && addr + len >= addr) {
        return reinterpret_cast<uint8_t*>(addr);
    }
    if (addr >= stackVaddrLow && addr + len <= stackVaddrHigh && addr + len >= addr) {
        return reinterpret_cast<uint8_t*>(addr);
    }
    if (addr >= tlsVaddrLow && addr + len <= tlsVaddrHigh && addr + len >= addr) {
        return reinterpret_cast<uint8_t*>(addr);
    }
    if (addr >= heapVaddrLow && addr + len <= heapVaddrHigh && addr + len >= addr) {
        return reinterpret_cast<uint8_t*>(addr);
    }
    if (addr >= mod.baseVaddr && (addr - mod.baseVaddr) + len <= mod.arenaSize) {
        return static_cast<uint8_t*>(mod.arenaBase) + (addr - mod.baseVaddr);
    }
    return nullptr;
}

bool X86GuestCpu::readMem(const LoadedGuestModule& mod, uint64_t addr, void* dst, size_t len) const {
    uint8_t* p = translatePtr(mod, addr, len);
    if (!p) return false;
    std::memcpy(dst, p, len);
    return true;
}

bool X86GuestCpu::writeMem(const LoadedGuestModule& mod, uint64_t addr, const void* src, size_t len) const {
    uint8_t* p = translatePtr(mod, addr, len);
    if (!p) return false;
    std::memcpy(p, src, len);
    return true;
}

bool X86GuestCpu::push64(const LoadedGuestModule& mod, uint64_t val) {
    regs[4] -= 8ULL;
    return writeMem(mod, regs[4], &val, 8);
}

bool X86GuestCpu::pop64(const LoadedGuestModule& mod, uint64_t& outVal) {
    if (!readMem(mod, regs[4], &outVal, 8)) return false;
    regs[4] += 8ULL;
    return true;
}

uint64_t X86GuestCpu::allocGuestHeap(uint64_t size, uint64_t align) {
    if (heapBase == nullptr) return 0;
    if (size == 0) size = 16ULL;
    if (align < 16ULL) align = 16ULL;
    uint64_t aligned = (heapCursor + (align - 1ULL)) & ~(align - 1ULL);
    if (aligned + size > heapVaddrHigh || aligned + size < aligned) return 0;
    heapCursor = aligned + size;
    return aligned;
}

uint64_t X86GuestCpu::readReg(uint8_t idx, int size, bool hasRex) const {
    if (size == 1) {
        if (!hasRex && idx >= 4 && idx <= 7) {
            return (regs[idx - 4] >> 8) & 0xFFULL; // AH, CH, DH, BH
        }
        return regs[idx & 15] & 0xFFULL;
    }
    if (size == 2) return regs[idx & 15] & 0xFFFFULL;
    if (size == 4) return regs[idx & 15] & 0xFFFFFFFFULL;
    return regs[idx & 15];
}

void X86GuestCpu::writeReg(uint8_t idx, int size, bool hasRex, uint64_t val) {
    if (size == 1) {
        if (!hasRex && idx >= 4 && idx <= 7) {
            uint8_t r = idx - 4;
            regs[r] = (regs[r] & ~0xFF00ULL) | ((val & 0xFFULL) << 8);
        } else {
            regs[idx & 15] = (regs[idx & 15] & ~0xFFULL) | (val & 0xFFULL);
        }
    } else if (size == 2) {
        regs[idx & 15] = (regs[idx & 15] & ~0xFFFFULL) | (val & 0xFFFFULL);
    } else if (size == 4) {
        // 32-bit writes zero-extend to 64-bit in x86_64
        regs[idx & 15] = val & 0xFFFFFFFFULL;
    } else {
        regs[idx & 15] = val;
    }
}

static uint64_t sizeMask(int size) {
    if (size == 1) return 0xFFULL;
    if (size == 2) return 0xFFFFULL;
    if (size == 4) return 0xFFFFFFFFULL;
    return 0xFFFFFFFFFFFFFFFFULL;
}

static uint64_t signBit(int size) {
    return 1ULL << (size * 8 - 1);
}

void X86GuestCpu::updateFlagsAdd(uint64_t a, uint64_t b, uint64_t res, int size) {
    uint64_t m = sizeMask(size);
    uint64_t sb = signBit(size);
    a &= m; b &= m; res &= m;
    rflags &= ~(0x1ULL | 0x40ULL | 0x80ULL | 0x800ULL);
    if (res == 0) rflags |= 0x40ULL;
    if ((res & sb) != 0) rflags |= 0x80ULL;
    if (res < a) rflags |= 0x1ULL;
    if (((~(a ^ b) & (a ^ res)) & sb) != 0) rflags |= 0x800ULL;
}

void X86GuestCpu::updateFlagsSub(uint64_t a, uint64_t b, uint64_t res, int size) {
    uint64_t m = sizeMask(size);
    uint64_t sb = signBit(size);
    a &= m; b &= m; res &= m;
    rflags &= ~(0x1ULL | 0x40ULL | 0x80ULL | 0x800ULL);
    if (res == 0) rflags |= 0x40ULL;
    if ((res & sb) != 0) rflags |= 0x80ULL;
    if (a < b) rflags |= 0x1ULL;
    if ((((a ^ b) & (a ^ res)) & sb) != 0) rflags |= 0x800ULL;
}

void X86GuestCpu::updateFlagsLogic(uint64_t res, int size) {
    uint64_t m = sizeMask(size);
    uint64_t sb = signBit(size);
    res &= m;
    rflags &= ~(0x1ULL | 0x40ULL | 0x80ULL | 0x800ULL);
    if (res == 0) rflags |= 0x40ULL;
    if ((res & sb) != 0) rflags |= 0x80ULL;
}

bool X86GuestCpu::evalCondition(uint8_t cc) const {
    bool cf = (rflags & 0x1ULL) != 0;
    bool zf = (rflags & 0x40ULL) != 0;
    bool sf = (rflags & 0x80ULL) != 0;
    bool of = (rflags & 0x800ULL) != 0;
    switch (cc & 0xFU) {
        case 0x0: return of;
        case 0x1: return !of;
        case 0x2: return cf;
        case 0x3: return !cf;
        case 0x4: return zf;
        case 0x5: return !zf;
        case 0x6: return cf || zf;
        case 0x7: return !cf && !zf;
        case 0x8: return sf;
        case 0x9: return !sf;
        case 0xC: return sf != of;
        case 0xD: return sf == of;
        case 0xE: return zf || (sf != of);
        case 0xF: return !zf && (sf == of);
        default: return false;
    }
}

bool X86GuestCpu::handleHleTrampoline(const LoadedGuestModule& mod) {
    uint32_t slotIdx = static_cast<uint32_t>((rip - kHleTrampolineBase) / 16ULL);
    totalTraps++;

    std::string fnName = "unknown_slot_" + std::to_string(slotIdx);
    if (slotIdx >= 1 && (slotIdx - 1) < mod.importSlots.size()) {
        fnName = mod.importSlots[slotIdx - 1].resolvedName;
    }

    uint64_t retVal = 0;
    if (fnName == "malloc") {
        retVal = allocGuestHeap(regs[7], 16ULL);
    } else if (fnName == "calloc") {
        retVal = allocGuestHeap(regs[7] * regs[6], 16ULL);
    } else if (fnName == "sceVideoOutOpen" || fnName == "scePadOpen" || fnName == "sceAudioOutOpen") {
        retVal = 1;
    } else if (fnName == "sceKernelGetProcessTime") {
        retVal = totalInsns * 10ULL;
    }

    if (fnName != lastLoggedTrap && uniqueTrapsLogged < 48) {
        lastLoggedTrap = fnName;
        uniqueTrapsLogged++;
        char buf[240];
        std::snprintf(
            buf,
            sizeof(buf),
            "[HLE:Trap #%llu] %s(rdi=0x%llX, rsi=0x%llX) -> 0x%llX",
            static_cast<unsigned long long>(totalTraps),
            fnName.c_str(),
            static_cast<unsigned long long>(regs[7]),
            static_cast<unsigned long long>(regs[6]),
            static_cast<unsigned long long>(retVal)
        );
        appendRuntimeLog(buf);
    }

    regs[0] = retVal;
    uint64_t retAddr = 0;
    if (!pop64(mod, retAddr)) return false;
    rip = retAddr;
    return true;
}

bool X86GuestCpu::handleOrbisSyscall() {
    totalSyscalls++;
    uint64_t sysNo = regs[0];
    if (totalSyscalls <= 16) {
        char buf[180];
        std::snprintf(
            buf,
            sizeof(buf),
            "[Orbis:Syscall #%llu] num=%llu (rdi=0x%llX, rsi=0x%llX) -> 0",
            static_cast<unsigned long long>(totalSyscalls),
            static_cast<unsigned long long>(sysNo),
            static_cast<unsigned long long>(regs[7]),
            static_cast<unsigned long long>(regs[6])
        );
        appendRuntimeLog(buf);
    }
    regs[0] = 0;
    rflags &= ~0x1ULL; // Clear CF (FreeBSD/Orbis syscall success)
    return true;
}

X86CpuReport X86GuestCpu::runBurst(const LoadedGuestModule& mod, uint64_t maxInstructions) {
    X86CpuReport rep{};
    if (!initialized) {
        rep.state = "Uninit";
        rep.stopReason = "CPU not initialized";
        return rep;
    }
    if (halted) {
        rep.state = "Paused";
        rep.stopReason = haltReason;
        rep.instructionsExecuted = totalInsns;
        rep.hleTrapsHandled = totalTraps;
        rep.syscallsHandled = totalSyscalls;
        rep.lastRip = rip;
        return rep;
    }

    uint64_t stepCount = 0;
    while (stepCount < maxInstructions) {
        if (rip == kExitSentinelRip) {
            halted = true;
            haltReason = "Entry returned cleanly (RAX=" + std::to_string(regs[0]) + ")";
            rep.state = "Exited";
            rep.stopReason = haltReason;
            break;
        }
        if (rip >= kHleTrampolineBase && rip < kHleTrampolineEnd) {
            if (!handleHleTrampoline(mod)) {
                halted = true;
                haltReason = "Stack pop failed at HLE trampoline";
                rep.state = "TrapErr";
                rep.stopReason = haltReason;
                break;
            }
            stepCount++;
            totalInsns++;
            continue;
        }

        ripHistory[ripHistIdx++ & 7U] = rip;
        uint8_t code[16]{};
        if (!readMem(mod, rip, code, 15)) {
            if (!readMem(mod, rip, code, 1)) {
                char buf[128];
                std::snprintf(buf, sizeof(buf), "Fetch fault @0x%llX", static_cast<unsigned long long>(rip));
                halted = true;
                haltReason = buf;
                rep.state = "Fault";
                rep.stopReason = haltReason;
                appendRuntimeLog("[CPU:x86_64] " + haltReason);
            uint64_t rBase = reinterpret_cast<uint64_t>(mod.arenaBase);
            std::string trace = "[CPU:TraceVA]";
            for (uint32_t k = 6; k >= 1; --k) {
                uint64_t h = ripHistory[(ripHistIdx - k) & 7U];
                char tb[32];
                uint64_t va = (h >= rBase && h < rBase + mod.arenaSize) ? (h - rBase + mod.baseVaddr) : h;
                std::snprintf(tb, sizeof(tb), " 0x%llX", static_cast<unsigned long long>(va));
                trace += tb;
            }
            appendRuntimeLog(trace);
                break;
            }
        }

        size_t pos = 0;
        bool hasRex = false, rexW = false, rexR = false, rexX = false, rexB = false;
        bool has66 = false;
        bool hasFs = false;
        uint8_t repPrefix = 0;

        while (pos < 8) {
            uint8_t b = code[pos];
            if (b == 0x66) { has66 = true; pos++; }
            else if (b == 0xF2 || b == 0xF3) { repPrefix = b; pos++; }
            else if (b == 0x64) { hasFs = true; pos++; }
            else if (b == 0x65 || b == 0x2E || b == 0x3E || b == 0xF0 || b == 0x67) { pos++; }
            else if ((b & 0xF0) == 0x40) {
                hasRex = true;
                rexW = (b & 0x08) != 0;
                rexR = (b & 0x04) != 0;
                rexX = (b & 0x02) != 0;
                rexB = (b & 0x01) != 0;
                pos++;
            } else {
                break;
            }
        }

        int opSize = rexW ? 8 : (has66 ? 2 : 4);
        uint8_t op = code[pos++];
        bool handled = true;
        uint64_t nextRip = rip + pos;

        auto decodeModRm = [&](uint8_t modrm, uint64_t& outEa, uint8_t& outReg, bool& isMem) {
            uint8_t m = (modrm >> 6) & 3;
            outReg = ((modrm >> 3) & 7) | (rexR ? 8 : 0);
            uint8_t rm = (modrm & 7) | (rexB ? 8 : 0);
            if (m == 3) {
                isMem = false;
                outEa = rm;
                return;
            }
            isMem = true;
            uint64_t ea = 0;
            bool ripRel = false;
            if ((rm & 7) == 4) { // SIB
                uint8_t sib = code[pos++];
                uint8_t scale = 1U << ((sib >> 6) & 3);
                uint8_t idx = ((sib >> 3) & 7) | (rexX ? 8 : 0);
                uint8_t base = (sib & 7) | (rexB ? 8 : 0);
                if (m == 0 && (base & 7) == 5) {
                    int32_t d32 = 0;
                    std::memcpy(&d32, code + pos, 4);
                    pos += 4;
                    ea = static_cast<uint64_t>(static_cast<int64_t>(d32));
                } else {
                    ea = regs[base];
                }
                if (idx != 4) ea += regs[idx] * scale;
            } else if (m == 0 && (rm & 7) == 5) {
                ripRel = true;
            } else {
                ea = regs[rm];
            }

            if (m == 1) {
                int8_t d8 = static_cast<int8_t>(code[pos++]);
                ea += static_cast<int64_t>(d8);
            } else if (m == 2 || ripRel) {
                int32_t d32 = 0;
                std::memcpy(&d32, code + pos, 4);
                pos += 4;
                if (ripRel) ea = (rip + pos) + static_cast<int64_t>(d32);
                else ea += static_cast<int64_t>(d32);
            }
            if (hasFs) ea += fsBase;
            outEa = ea;
        };

        auto readRm = [&](bool isMem, uint64_t ea, int sz) -> uint64_t {
            if (!isMem) return readReg(static_cast<uint8_t>(ea), sz, hasRex);
            uint64_t v = 0;
            readMem(mod, ea, &v, static_cast<size_t>(sz));
            return v & sizeMask(sz);
        };

        auto writeRm = [&](bool isMem, uint64_t ea, int sz, uint64_t v) {
            if (!isMem) writeReg(static_cast<uint8_t>(ea), sz, hasRex, v);
            else writeMem(mod, ea, &v, static_cast<size_t>(sz));
        };

        auto execAlu = [&](uint8_t aluOp, uint64_t a, uint64_t b, int sz, bool& doWrite) -> uint64_t {
            doWrite = true;
            uint64_t res = 0;
            switch (aluOp & 7) {
                case 0: res = a + b; updateFlagsAdd(a, b, res, sz); break; // ADD
                case 1: res = a | b; updateFlagsLogic(res, sz); break;     // OR
                case 2: { uint64_t c = (rflags & 1ULL); res = a + b + c; updateFlagsAdd(a, b + c, res, sz); break; } // ADC
                case 3: { uint64_t c = (rflags & 1ULL); res = a - b - c; updateFlagsSub(a, b + c, res, sz); break; } // SBB
                case 4: res = a & b; updateFlagsLogic(res, sz); break;     // AND
                case 5: res = a - b; updateFlagsSub(a, b, res, sz); break; // SUB
                case 6: res = a ^ b; updateFlagsLogic(res, sz); break;     // XOR
                case 7: res = a - b; updateFlagsSub(a, b, res, sz); doWrite = false; break; // CMP
            }
            return res & sizeMask(sz);
        };

        if (op == 0x90 && !rexB) { // NOP
            nextRip = rip + pos;
        } else if (op >= 0x90 && op <= 0x97) { // XCHG rAX, r
            uint8_t r = (op - 0x90) | (rexB ? 8 : 0);
            uint64_t a = readReg(0, opSize, hasRex);
            uint64_t b = readReg(r, opSize, hasRex);
            writeReg(0, opSize, hasRex, b);
            writeReg(r, opSize, hasRex, a);
            nextRip = rip + pos;
        } else if (op == 0x98) { // CBW / CWDE / CDQE
            if (rexW) regs[0] = static_cast<uint64_t>(static_cast<int64_t>(static_cast<int32_t>(regs[0])));
            else if (has66) writeReg(0, 2, hasRex, static_cast<uint64_t>(static_cast<int16_t>(static_cast<int8_t>(regs[0]))));
            else regs[0] = static_cast<uint64_t>(static_cast<uint32_t>(static_cast<int32_t>(static_cast<int16_t>(regs[0]))));
            nextRip = rip + pos;
        } else if (op == 0x86 || op == 0x87) { // XCHG r/m, r
            int sz = (op == 0x86) ? 1 : opSize;
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
            decodeModRm(modrm, ea, reg, isMem);
            uint64_t a = readRm(isMem, ea, sz);
            uint64_t b = readReg(reg, sz, hasRex);
            writeRm(isMem, ea, sz, b);
            writeReg(reg, sz, hasRex, a);
            nextRip = rip + pos;
        } else if (op == 0x99) { // CDQ / CQO
            if (rexW) regs[2] = (static_cast<int64_t>(regs[0]) < 0) ? 0xFFFFFFFFFFFFFFFFULL : 0ULL;
            else regs[2] = (static_cast<int32_t>(regs[0]) < 0) ? 0xFFFFFFFFULL : 0ULL;
            nextRip = rip + pos;
        } else if (op == 0xC9) { // LEAVE
            regs[4] = regs[5];
            pop64(mod, regs[5]);
            nextRip = rip + pos;
        } else if (op >= 0x50 && op <= 0x57) { // PUSH r64
            uint8_t r = (op - 0x50) | (rexB ? 8 : 0);
            push64(mod, regs[r]);
            nextRip = rip + pos;
        } else if (op >= 0x58 && op <= 0x5F) { // POP r64
            uint8_t r = (op - 0x58) | (rexB ? 8 : 0);
            pop64(mod, regs[r]);
            nextRip = rip + pos;
        } else if (op == 0x68 || op == 0x6A) { // PUSH imm32/imm8
            int64_t imm = 0;
            if (op == 0x6A) imm = static_cast<int8_t>(code[pos++]);
            else { int32_t i32 = 0; std::memcpy(&i32, code + pos, 4); pos += 4; imm = i32; }
            push64(mod, static_cast<uint64_t>(imm));
            nextRip = rip + pos;
        } else if (op >= 0xB0 && op <= 0xB7) { // MOV r8, imm8
            uint8_t r = (op - 0xB0) | (rexB ? 8 : 0);
            writeReg(r, 1, hasRex, code[pos++]);
            nextRip = rip + pos;
        } else if (op >= 0xB8 && op <= 0xBF) { // MOV r, imm
            uint8_t r = (op - 0xB8) | (rexB ? 8 : 0);
            uint64_t imm = 0;
            std::memcpy(&imm, code + pos, static_cast<size_t>(opSize));
            pos += static_cast<size_t>(opSize);
            writeReg(r, opSize, hasRex, imm);
            nextRip = rip + pos;
        } else if ((op & 0xC0) == 0x00 && (op & 7) <= 5) {
            // Standard ALU group: ADD(00..05), OR(08..0D), ADC(10..15), SBB(18..1D), AND(20..25), SUB(28..2D), XOR(30..35), CMP(38..3D)
            uint8_t aluOp = (op >> 3) & 7;
            uint8_t sub = op & 7;
            int sz = (sub == 0 || sub == 2 || sub == 4) ? 1 : opSize;
            bool doWrite = true;
            if (sub == 0 || sub == 1) { // r/m, r
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint64_t res = execAlu(aluOp, readRm(isMem, ea, sz), readReg(reg, sz, hasRex), sz, doWrite);
                if (doWrite) writeRm(isMem, ea, sz, res);
            } else if (sub == 2 || sub == 3) { // r, r/m
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint64_t res = execAlu(aluOp, readReg(reg, sz, hasRex), readRm(isMem, ea, sz), sz, doWrite);
                if (doWrite) writeReg(reg, sz, hasRex, res);
            } else { // AL/RAX, imm
                int immSz = (sz == 8) ? 4 : sz;
                uint64_t imm = 0;
                if (immSz == 1) imm = code[pos++];
                else if (immSz == 2) { uint16_t v = 0; std::memcpy(&v, code + pos, 2); pos += 2; imm = v; }
                else { int32_t v = 0; std::memcpy(&v, code + pos, 4); pos += 4; imm = static_cast<uint64_t>(static_cast<int64_t>(v)); }
                uint64_t res = execAlu(aluOp, readReg(0, sz, hasRex), imm, sz, doWrite);
                if (doWrite) writeReg(0, sz, hasRex, res);
            }
            nextRip = rip + pos;
        } else if (op == 0x80 || op == 0x81 || op == 0x83) { // ALU r/m, imm
            int sz = (op == 0x80) ? 1 : opSize;
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t subop = 0; bool isMem = false;
            decodeModRm(modrm, ea, subop, isMem);
            uint64_t imm = 0;
            if (op == 0x80 || op == 0x83) {
                imm = static_cast<uint64_t>(static_cast<int64_t>(static_cast<int8_t>(code[pos++])));
            } else {
                int immSz = (sz == 8) ? 4 : sz;
                if (immSz == 2) { uint16_t v = 0; std::memcpy(&v, code + pos, 2); pos += 2; imm = v; }
                else { int32_t v = 0; std::memcpy(&v, code + pos, 4); pos += 4; imm = static_cast<uint64_t>(static_cast<int64_t>(v)); }
            }
            bool doWrite = true;
            uint64_t res = execAlu(subop & 7, readRm(isMem, ea, sz), imm, sz, doWrite);
            if (doWrite) writeRm(isMem, ea, sz, res);
            nextRip = rip + pos;
        } else if (op == 0x84 || op == 0x85) { // TEST r/m, r
            int sz = (op == 0x84) ? 1 : opSize;
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
            decodeModRm(modrm, ea, reg, isMem);
            updateFlagsLogic(readRm(isMem, ea, sz) & readReg(reg, sz, hasRex), sz);
            nextRip = rip + pos;
        } else if (op == 0xA8 || op == 0xA9) { // TEST AL/RAX, imm
            int sz = (op == 0xA8) ? 1 : opSize;
            int immSz = (sz == 8) ? 4 : sz;
            uint64_t imm = 0;
            if (immSz == 1) imm = code[pos++];
            else if (immSz == 2) { uint16_t v = 0; std::memcpy(&v, code + pos, 2); pos += 2; imm = v; }
            else { int32_t v = 0; std::memcpy(&v, code + pos, 4); pos += 4; imm = static_cast<uint64_t>(static_cast<int64_t>(v)); }
            updateFlagsLogic(readReg(0, sz, hasRex) & imm, sz);
            nextRip = rip + pos;
        } else if (op == 0x88 || op == 0x89 || op == 0x8A || op == 0x8B || op == 0x8D || op == 0x63) {
            int sz = (op == 0x88 || op == 0x8A) ? 1 : opSize;
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
            decodeModRm(modrm, ea, reg, isMem);
            if (op == 0x88 || op == 0x89) writeRm(isMem, ea, sz, readReg(reg, sz, hasRex));
            else if (op == 0x8A || op == 0x8B) writeReg(reg, sz, hasRex, readRm(isMem, ea, sz));
            else if (op == 0x8D) writeReg(reg, opSize, hasRex, ea); // LEA
            else if (op == 0x63) { // MOVSXD r64, r/m32
                int32_t v32 = static_cast<int32_t>(readRm(isMem, ea, 4));
                writeReg(reg, opSize, hasRex, static_cast<uint64_t>(static_cast<int64_t>(v32)));
            }
            nextRip = rip + pos;
        } else if (op == 0xC6 || op == 0xC7) { // MOV r/m, imm
            int sz = (op == 0xC6) ? 1 : opSize;
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t subop = 0; bool isMem = false;
            decodeModRm(modrm, ea, subop, isMem);
            int immSz = (sz == 8) ? 4 : sz;
            uint64_t imm = 0;
            if (immSz == 1) imm = code[pos++];
            else if (immSz == 2) { uint16_t v = 0; std::memcpy(&v, code + pos, 2); pos += 2; imm = v; }
            else { int32_t v = 0; std::memcpy(&v, code + pos, 4); pos += 4; imm = static_cast<uint64_t>(static_cast<int64_t>(v)); }
            writeRm(isMem, ea, sz, imm);
            nextRip = rip + pos;
        } else if (op == 0xC0 || op == 0xC1 || op == 0xD0 || op == 0xD1 || op == 0xD2 || op == 0xD3) {
            // Shifts: SHL(4), SHR(5), SAR(7)
            int sz = (op == 0xC0 || op == 0xD0 || op == 0xD2) ? 1 : opSize;
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t subop = 0; bool isMem = false;
            decodeModRm(modrm, ea, subop, isMem);
            uint8_t cnt = 1;
            if (op == 0xC0 || op == 0xC1) cnt = code[pos++];
            else if (op == 0xD2 || op == 0xD3) cnt = static_cast<uint8_t>(regs[1] & 0xFFULL);
            cnt &= (sz == 8) ? 63U : 31U;
            uint64_t val = readRm(isMem, ea, sz);
            uint64_t res = val;
            switch (subop & 7) {
                case 4: res = val << cnt; break;
                case 5: res = val >> cnt; break;
                case 7: {
                    int shift = 64 - sz * 8;
                    int64_t sval = static_cast<int64_t>(val << shift) >> shift;
                    res = static_cast<uint64_t>(sval >> cnt);
                    break;
                }
                default: handled = false; break;
            }
            if (handled) {
                writeRm(isMem, ea, sz, res);
                if (cnt > 0) updateFlagsLogic(res, sz);
            }
            nextRip = rip + pos;
        } else if (op == 0x69 || op == 0x6B) { // IMUL r, r/m, imm
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
            decodeModRm(modrm, ea, reg, isMem);
            int64_t imm = 0;
            if (op == 0x6B) imm = static_cast<int8_t>(code[pos++]);
            else { int32_t v = 0; std::memcpy(&v, code + pos, 4); pos += 4; imm = v; }
            int64_t a = static_cast<int64_t>(readRm(isMem, ea, opSize));
            writeReg(reg, opSize, hasRex, static_cast<uint64_t>(a * imm));
            nextRip = rip + pos;
        } else if (op == 0xF6 || op == 0xF7) { // TEST/NOT/NEG/MUL/IMUL/DIV
            int sz = (op == 0xF6) ? 1 : opSize;
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t subop = 0; bool isMem = false;
            decodeModRm(modrm, ea, subop, isMem);
            uint64_t val = readRm(isMem, ea, sz);
            switch (subop & 7) {
                case 0: case 1: { // TEST r/m, imm
                    int immSz = (sz == 8) ? 4 : sz;
                    uint64_t imm = 0;
                    if (immSz == 1) imm = code[pos++];
                    else if (immSz == 2) { uint16_t v = 0; std::memcpy(&v, code + pos, 2); pos += 2; imm = v; }
                    else { int32_t v = 0; std::memcpy(&v, code + pos, 4); pos += 4; imm = static_cast<uint64_t>(static_cast<int64_t>(v)); }
                    updateFlagsLogic(val & imm, sz);
                    break;
                }
                case 2: writeRm(isMem, ea, sz, ~val); break; // NOT
                case 3: { uint64_t r = 0ULL - val; writeRm(isMem, ea, sz, r); updateFlagsSub(0, val, r, sz); break; } // NEG
                case 4: { // MUL
                    __uint128_t prod = static_cast<__uint128_t>(readReg(0, sz, hasRex)) * static_cast<__uint128_t>(val);
                    if (sz == 1) writeReg(0, 2, hasRex, static_cast<uint64_t>(prod));
                    else {
                        writeReg(0, sz, hasRex, static_cast<uint64_t>(prod));
                        writeReg(2, sz, hasRex, static_cast<uint64_t>(prod >> (sz * 8)));
                    }
                    break;
                }
                case 5: { // IMUL (1-operand)
                    auto sext = [&](uint64_t v) -> __int128 {
                        if (sz == 1) return static_cast<int8_t>(v);
                        if (sz == 2) return static_cast<int16_t>(v);
                        if (sz == 4) return static_cast<int32_t>(v);
                        return static_cast<int64_t>(v);
                    };
                    __int128 prod = sext(readReg(0, sz, hasRex)) * sext(val);
                    if (sz == 1) writeReg(0, 2, hasRex, static_cast<uint64_t>(prod));
                    else {
                        writeReg(0, sz, hasRex, static_cast<uint64_t>(prod));
                        writeReg(2, sz, hasRex, static_cast<uint64_t>(static_cast<__uint128_t>(prod) >> (sz * 8)));
                    }
                    break;
                }
                case 6: { // DIV
                    if (val == 0) {
                        writeReg(0, sz, hasRex, 0);
                        if (sz > 1) writeReg(2, sz, hasRex, 0);
                    } else if (sz == 1) {
                        uint16_t num = static_cast<uint16_t>(regs[0] & 0xFFFFULL);
                        uint8_t q = static_cast<uint8_t>(num / val);
                        uint8_t r = static_cast<uint8_t>(num % val);
                        regs[0] = (regs[0] & ~0xFFFFULL) | static_cast<uint64_t>(q) | (static_cast<uint64_t>(r) << 8);
                    } else {
                        __uint128_t num = (static_cast<__uint128_t>(readReg(2, sz, hasRex)) << (sz * 8)) | readReg(0, sz, hasRex);
                        uint64_t q = static_cast<uint64_t>(num / val);
                        uint64_t r = static_cast<uint64_t>(num % val);
                        writeReg(0, sz, hasRex, q);
                        writeReg(2, sz, hasRex, r);
                    }
                    break;
                }
                case 7: { // IDIV
                    int64_t sdiv = (sz == 1) ? static_cast<int8_t>(val) : (sz == 2) ? static_cast<int16_t>(val) : (sz == 4) ? static_cast<int32_t>(val) : static_cast<int64_t>(val);
                    if (sdiv == 0) {
                        writeReg(0, sz, hasRex, 0);
                        if (sz > 1) writeReg(2, sz, hasRex, 0);
                    } else if (sz == 1) {
                        int16_t num = static_cast<int16_t>(regs[0] & 0xFFFFULL);
                        uint8_t q = static_cast<uint8_t>(num / sdiv);
                        uint8_t r = static_cast<uint8_t>(num % sdiv);
                        regs[0] = (regs[0] & ~0xFFFFULL) | static_cast<uint64_t>(q) | (static_cast<uint64_t>(r) << 8);
                    } else {
                        __int128 hi = (sz == 2) ? static_cast<int16_t>(readReg(2, 2, hasRex)) : (sz == 4) ? static_cast<int32_t>(readReg(2, 4, hasRex)) : static_cast<int64_t>(readReg(2, 8, hasRex));
                        __int128 num = (hi << (sz * 8)) | static_cast<__uint128_t>(readReg(0, sz, hasRex));
                        uint64_t q = static_cast<uint64_t>(num / sdiv);
                        uint64_t r = static_cast<uint64_t>(num % sdiv);
                        writeReg(0, sz, hasRex, q);
                        writeReg(2, sz, hasRex, r);
                    }
                    break;
                }
                default: handled = false; break;
            }
            nextRip = rip + pos;
        } else if (op == 0xA4 || op == 0xA5 || op == 0xAA || op == 0xAB) {
            // REP MOVS / STOS (critical for CRT0 .bss zeroing and memcpy)
            int sz = (op == 0xA4 || op == 0xAA) ? 1 : opSize;
            uint64_t count = (repPrefix == 0xF3) ? regs[1] : 1ULL;
            uint64_t step = (rflags & 0x400ULL) ? static_cast<uint64_t>(-sz) : static_cast<uint64_t>(sz);
            if (count > 1048576ULL) count = 1048576ULL;
            for (uint64_t i = 0; i < count; ++i) {
                if (op == 0xA4 || op == 0xA5) {
                    uint64_t v = 0;
                    if (!readMem(mod, regs[6], &v, static_cast<size_t>(sz))) break;
                    if (!writeMem(mod, regs[7], &v, static_cast<size_t>(sz))) break;
                    regs[6] += step;
                    regs[7] += step;
                } else {
                    uint64_t v = regs[0];
                    if (!writeMem(mod, regs[7], &v, static_cast<size_t>(sz))) break;
                    regs[7] += step;
                }
            }
            if (repPrefix == 0xF3) regs[1] = 0;
            nextRip = rip + pos;
        } else if (op == 0xE8) { // CALL rel32
            int32_t rel = 0;
            std::memcpy(&rel, code + pos, 4);
            pos += 4;
            nextRip = rip + pos;
            push64(mod, nextRip);
            nextRip += static_cast<int64_t>(rel);
        } else if (op == 0xE9) { // JMP rel32
            int32_t rel = 0;
            std::memcpy(&rel, code + pos, 4);
            pos += 4;
            nextRip = (rip + pos) + static_cast<int64_t>(rel);
        } else if (op == 0xEB) { // JMP rel8
            int8_t rel = static_cast<int8_t>(code[pos++]);
            nextRip = (rip + pos) + static_cast<int64_t>(rel);
        } else if (op >= 0x70 && op <= 0x7F) { // Jcc rel8
            int8_t rel = static_cast<int8_t>(code[pos++]);
            nextRip = rip + pos;
            if (evalCondition(op - 0x70)) nextRip += static_cast<int64_t>(rel);
        } else if (op == 0xC3) { // RET
            uint64_t retAddr = 0;
            if (!pop64(mod, retAddr)) {
                halted = true;
                haltReason = "RET pop failed";
                rep.state = "StackErr";
                rep.stopReason = haltReason;
                break;
            }
            nextRip = retAddr;
        } else if (op == 0xFE || op == 0xFF) {
            uint8_t modrm = code[pos++];
            uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
            decodeModRm(modrm, ea, reg, isMem);
            uint8_t sub = reg & 7;
            nextRip = rip + pos;
            if (sub == 0 || sub == 1) {
                int sz = (op == 0xFF) ? opSize : 1;
                uint64_t v = readRm(isMem, ea, sz);
                uint64_t res = (sub == 0) ? (v + 1ULL) : (v - 1ULL);
                uint64_t oldCf = rflags & 1ULL;
                if (sub == 0) updateFlagsAdd(v, 1ULL, res, sz);
                else updateFlagsSub(v, 1ULL, res, sz);
                rflags = (rflags & ~1ULL) | oldCf;
                writeRm(isMem, ea, sz, res);
            } else if (sub == 2) {
                uint64_t targetVa = readRm(isMem, ea, 8);
                uint64_t rBase = reinterpret_cast<uint64_t>(mod.arenaBase);
                uint64_t retVa = (nextRip >= rBase && nextRip < rBase + mod.arenaSize) ? (nextRip - rBase + mod.baseVaddr) : nextRip;
                if (!push64(mod, retVa)) {
                    handled = false;
                } else if (targetVa < 0x1000ULL) {
                    uint64_t dummy = 0;
                    pop64(mod, dummy);
                    regs[0] = 0;
                } else if (targetVa >= mod.baseVaddr && targetVa < mod.baseVaddr + mod.arenaSize) {
                    nextRip = rBase + (targetVa - mod.baseVaddr);
                } else {
                    nextRip = targetVa;
                }
            } else if (sub == 4) {
                uint64_t targetVa = readRm(isMem, ea, 8);
                uint64_t rBase = reinterpret_cast<uint64_t>(mod.arenaBase);
                if (targetVa < 0x1000ULL) {
                    uint64_t retVa = 0;
                    if (pop64(mod, retVa) && retVa >= mod.baseVaddr && retVa < mod.baseVaddr + mod.arenaSize) {
                        nextRip = rBase + (retVa - mod.baseVaddr);
                    } else {
                        handled = false;
                    }
                } else if (targetVa >= mod.baseVaddr && targetVa < mod.baseVaddr + mod.arenaSize) {
                    nextRip = rBase + (targetVa - mod.baseVaddr);
                } else {
                    nextRip = targetVa;
                }
            } else if (sub == 6) {
                uint64_t val = readRm(isMem, ea, has66 ? 2 : 8);
                if (!push64(mod, val)) handled = false;
            } else {
                handled = false;
            }
        } else if (op == 0xC4 || op == 0xC5) {
            // AVX / VEX 2-byte (C5) & 3-byte (C4) decoder (AMD Jaguar / PS4)
            bool vexR = false, vexX = false, vexB = false, vexW = false;
            uint8_t vexMap = 1;
            uint8_t vexVvvv = 0;
            uint8_t vexPp = 0;
            if (op == 0xC5) {
                uint8_t b1 = code[pos++];
                vexR = (b1 & 0x80U) == 0;
                vexVvvv = static_cast<uint8_t>((~(b1 >> 3)) & 0x0FU);
                vexPp = static_cast<uint8_t>(b1 & 0x03U);
                vexMap = 1;
            } else {
                uint8_t b1 = code[pos++];
                uint8_t b2 = code[pos++];
                vexR = (b1 & 0x80U) == 0;
                vexX = (b1 & 0x40U) == 0;
                vexB = (b1 & 0x20U) == 0;
                vexMap = static_cast<uint8_t>(b1 & 0x1FU);
                vexW = (b2 & 0x80U) != 0;
                vexVvvv = static_cast<uint8_t>((~(b2 >> 3)) & 0x0FU);
                vexPp = static_cast<uint8_t>(b2 & 0x03U);
            }
            rexR = vexR; rexX = vexX; rexB = vexB; rexW = vexW;
            hasRex = true;
            uint8_t vop = code[pos++];

            auto getF32 = [&](uint8_t r, int lane = 0) -> float {
                float v = 0.0f;
                std::memcpy(&v, reinterpret_cast<const uint8_t*>(xmm[r & 15]) + lane * 4, 4);
                return v;
            };
            auto setF32 = [&](uint8_t r, float v, int lane = 0) {
                std::memcpy(reinterpret_cast<uint8_t*>(xmm[r & 15]) + lane * 4, &v, 4);
            };
            auto getF64 = [&](uint8_t r, int lane = 0) -> double {
                double v = 0.0;
                std::memcpy(&v, reinterpret_cast<const uint8_t*>(xmm[r & 15]) + lane * 8, 8);
                return v;
            };
            auto setF64 = [&](uint8_t r, double v, int lane = 0) {
                std::memcpy(reinterpret_cast<uint8_t*>(xmm[r & 15]) + lane * 8, &v, 8);
            };

            if (vexMap == 1 && vop == 0x77) { // VZEROUPPER / VZEROALL
                nextRip = rip + pos;
            } else if (vexMap == 1) {
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint8_t dst = reg & 15;
                uint8_t src1 = vexVvvv & 15;
                nextRip = rip + pos;

                if (vop == 0x10 || vop == 0x11 || vop == 0x28 || vop == 0x29 || vop == 0x6F || vop == 0x7F) {
                    bool isStore = (vop == 0x11 || vop == 0x29 || vop == 0x7F);
                    if (vexPp == 2 && (vop == 0x10 || vop == 0x11)) { // VMOVSS
                        if (isStore) {
                            if (isMem) writeMem(mod, ea, xmm[dst], 4);
                            else { xmm[ea & 15][0] = (xmm[src1][0] & ~0xFFFFFFFFULL) | (xmm[dst][0] & 0xFFFFFFFFULL); xmm[ea & 15][1] = xmm[src1][1]; }
                        } else {
                            if (isMem) { xmm[dst][0] = 0; xmm[dst][1] = 0; readMem(mod, ea, xmm[dst], 4); }
                            else { xmm[dst][0] = (xmm[src1][0] & ~0xFFFFFFFFULL) | (xmm[ea & 15][0] & 0xFFFFFFFFULL); xmm[dst][1] = xmm[src1][1]; }
                        }
                    } else if (vexPp == 3 && (vop == 0x10 || vop == 0x11)) { // VMOVSD
                        if (isStore) {
                            if (isMem) writeMem(mod, ea, xmm[dst], 8);
                            else { xmm[ea & 15][0] = xmm[dst][0]; xmm[ea & 15][1] = xmm[src1][1]; }
                        } else {
                            if (isMem) { xmm[dst][0] = 0; xmm[dst][1] = 0; readMem(mod, ea, xmm[dst], 8); }
                            else { xmm[dst][0] = xmm[ea & 15][0]; xmm[dst][1] = xmm[src1][1]; }
                        }
                    } else { // 128-bit VMOVAPS/UPS/APD/UPD/DQA/DQU
                        if (isStore) {
                            if (isMem) writeMem(mod, ea, xmm[dst], 16);
                            else std::memcpy(xmm[ea & 15], xmm[dst], 16);
                        } else {
                            if (isMem) readMem(mod, ea, xmm[dst], 16);
                            else std::memcpy(xmm[dst], xmm[ea & 15], 16);
                        }
                    }
                } else if (vop == 0x6E || vop == 0x7E) { // VMOVD / VMOVQ
                    int sz = vexW ? 8 : 4;
                    if (vop == 0x6E) {
                        uint64_t v = readRm(isMem, ea, sz);
                        xmm[dst][0] = v; xmm[dst][1] = 0;
                    } else if (vexPp == 2) { // VMOVQ xmm, xmm/m64
                        uint64_t v = 0;
                        if (isMem) readMem(mod, ea, &v, 8); else v = xmm[ea & 15][0];
                        xmm[dst][0] = v; xmm[dst][1] = 0;
                    } else { // VMOVD/Q r/m, xmm
                        writeRm(isMem, ea, sz, xmm[dst][0]);
                    }
                } else if (vop == 0x2A) { // VCVTSI2SS (pp=2) / VCVTSI2SD (pp=3)
                    int sz = vexW ? 8 : 4;
                    uint64_t raw = readRm(isMem, ea, sz);
                    int64_t iv = vexW ? static_cast<int64_t>(raw) : static_cast<int64_t>(static_cast<int32_t>(raw));
                    std::memcpy(xmm[dst], xmm[src1], 16);
                    if (vexPp == 2) setF32(dst, static_cast<float>(iv), 0);
                    else setF64(dst, static_cast<double>(iv), 0);
                } else if (vop == 0x2C || vop == 0x2D) { // VCVTTSS2SI / VCVTTSD2SI
                    int sz = vexW ? 8 : 4;
                    int64_t iv = 0;
                    if (vexPp == 2) {
                        float fv = 0.0f;
                        if (isMem) readMem(mod, ea, &fv, 4); else fv = getF32(ea & 15, 0);
                        iv = static_cast<int64_t>(fv);
                    } else {
                        double dv = 0.0;
                        if (isMem) readMem(mod, ea, &dv, 8); else dv = getF64(ea & 15, 0);
                        iv = static_cast<int64_t>(dv);
                    }
                    writeReg(reg, sz, true, static_cast<uint64_t>(iv));
                } else if (vop == 0x5A) { // VCVTSS2SD (pp=2) / VCVTSD2SS (pp=3)
                    std::memcpy(xmm[dst], xmm[src1], 16);
                    if (vexPp == 2) {
                        float fv = 0.0f;
                        if (isMem) readMem(mod, ea, &fv, 4); else fv = getF32(ea & 15, 0);
                        setF64(dst, static_cast<double>(fv), 0);
                    } else {
                        double dv = 0.0;
                        if (isMem) readMem(mod, ea, &dv, 8); else dv = getF64(ea & 15, 0);
                        setF32(dst, static_cast<float>(dv), 0);
                    }
                } else if (vop == 0x58 || vop == 0x5C || vop == 0x59 || vop == 0x5E || vop == 0x51 || vop == 0x5D || vop == 0x5F) {
                    // VADD(58), VSUB(5C), VMUL(59), VDIV(5E), VSQRT(51), VMIN(5D), VMAX(5F)
                    auto applyF64 = [&](double a, double b) -> double {
                        if (vop == 0x58) return a + b;
                        if (vop == 0x5C) return a - b;
                        if (vop == 0x59) return a * b;
                        if (vop == 0x5E) return (b != 0.0) ? (a / b) : 0.0;
                        if (vop == 0x51) return std::sqrt(b);
                        if (vop == 0x5D) return (a < b) ? a : b;
                        return (a > b) ? a : b;
                    };
                    if (vexPp == 2) { // Scalar float (SS)
                        float b = 0.0f;
                        if (isMem) readMem(mod, ea, &b, 4); else b = getF32(ea & 15, 0);
                        std::memcpy(xmm[dst], xmm[src1], 16);
                        setF32(dst, static_cast<float>(applyF64(getF32(src1, 0), b)), 0);
                    } else if (vexPp == 3) { // Scalar double (SD)
                        double b = 0.0;
                        if (isMem) readMem(mod, ea, &b, 8); else b = getF64(ea & 15, 0);
                        std::memcpy(xmm[dst], xmm[src1], 16);
                        setF64(dst, applyF64(getF64(src1, 0), b), 0);
                    } else if (vexPp == 0) { // Packed 4x float (PS)
                        float b[4]{};
                        if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);
                        for (int k = 0; k < 4; ++k) setF32(dst, static_cast<float>(applyF64(getF32(src1, k), b[k])), k);
                    } else { // Packed 2x double (PD)
                        double b[2]{};
                        if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);
                        for (int k = 0; k < 2; ++k) setF64(dst, applyF64(getF64(src1, k), b[k]), k);
                    }
                } else if (vop == 0x54 || vop == 0x56 || vop == 0x57 || vop == 0xEF) { // VAND/VOR/VXOR/VPXOR
                    uint64_t b[2]{};
                    if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);
                    if (vop == 0x54) { xmm[dst][0] = xmm[src1][0] & b[0]; xmm[dst][1] = xmm[src1][1] & b[1]; }
                    else if (vop == 0x56) { xmm[dst][0] = xmm[src1][0] | b[0]; xmm[dst][1] = xmm[src1][1] | b[1]; }
                    else { xmm[dst][0] = xmm[src1][0] ^ b[0]; xmm[dst][1] = xmm[src1][1] ^ b[1]; }
                } else if (vop == 0x2E || vop == 0x2F) { // VUCOMISS/SD, VCOMISS/SD
                    double a = 0.0, b = 0.0;
                    if (vexPp == 0) {
                        a = getF32(dst, 0);
                        float fb = 0.0f;
                        if (isMem) readMem(mod, ea, &fb, 4); else fb = getF32(ea & 15, 0);
                        b = fb;
                    } else {
                        a = getF64(dst, 0);
                        if (isMem) readMem(mod, ea, &b, 8); else b = getF64(ea & 15, 0);
                    }
                    rflags &= ~(0x1ULL | 0x4ULL | 0x40ULL | 0x80ULL | 0x800ULL);
                    if (std::isnan(a) || std::isnan(b)) rflags |= (0x1ULL | 0x4ULL | 0x40ULL);
                    else if (a == b) rflags |= 0x40ULL;
                    else if (a < b) rflags |= 0x1ULL;
                } else if (vop == 0xFC || vop == 0xFD || vop == 0xFE || vop == 0xD4 ||
                           vop == 0xF8 || vop == 0xF9 || vop == 0xFA || vop == 0xFB ||
                           vop == 0xDB || vop == 0xDF || vop == 0xEB ||
                           vop == 0x74 || vop == 0x75 || vop == 0x76 ||
                           vop == 0x64 || vop == 0x65 || vop == 0x66) {
                    // Packed Integer ALU / Compare: VPADD/VPSUB/VPAND/VPANDN/VPOR/VPCMPEQ/VPCMPGT
                    uint8_t a[16]{}, b[16]{}, r[16]{};
                    std::memcpy(a, xmm[src1], 16);
                    if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);
                    if (vop == 0xDB) { for (int i = 0; i < 16; ++i) r[i] = a[i] & b[i]; }
                    else if (vop == 0xDF) { for (int i = 0; i < 16; ++i) r[i] = (~a[i]) & b[i]; }
                    else if (vop == 0xEB) { for (int i = 0; i < 16; ++i) r[i] = a[i] | b[i]; }
                    else if (vop == 0xFC || vop == 0xF8 || vop == 0x74 || vop == 0x64) {
                        for (int i = 0; i < 16; ++i) {
                            if (vop == 0xFC) r[i] = static_cast<uint8_t>(a[i] + b[i]);
                            else if (vop == 0xF8) r[i] = static_cast<uint8_t>(a[i] - b[i]);
                            else if (vop == 0x74) r[i] = (a[i] == b[i]) ? 0xFF : 0x00;
                            else r[i] = (static_cast<int8_t>(a[i]) > static_cast<int8_t>(b[i])) ? 0xFF : 0x00;
                        }
                    } else if (vop == 0xFD || vop == 0xF9 || vop == 0x75 || vop == 0x65) {
                        for (int i = 0; i < 8; ++i) {
                            uint16_t av, bv, rv;
                            std::memcpy(&av, a + i * 2, 2); std::memcpy(&bv, b + i * 2, 2);
                            if (vop == 0xFD) rv = static_cast<uint16_t>(av + bv);
                            else if (vop == 0xF9) rv = static_cast<uint16_t>(av - bv);
                            else if (vop == 0x75) rv = (av == bv) ? 0xFFFF : 0;
                            else rv = (static_cast<int16_t>(av) > static_cast<int16_t>(bv)) ? 0xFFFF : 0;
                            std::memcpy(r + i * 2, &rv, 2);
                        }
                    } else if (vop == 0xFE || vop == 0xFA || vop == 0x76 || vop == 0x66) {
                        for (int i = 0; i < 4; ++i) {
                            uint32_t av, bv, rv;
                            std::memcpy(&av, a + i * 4, 4); std::memcpy(&bv, b + i * 4, 4);
                            if (vop == 0xFE) rv = av + bv;
                            else if (vop == 0xFA) rv = av - bv;
                            else if (vop == 0x76) rv = (av == bv) ? 0xFFFFFFFFU : 0;
                            else rv = (static_cast<int32_t>(av) > static_cast<int32_t>(bv)) ? 0xFFFFFFFFU : 0;
                            std::memcpy(r + i * 4, &rv, 4);
                        }
                    } else { // VPADDQ (D4) / VPSUBQ (FB)
                        for (int i = 0; i < 2; ++i) {
                            uint64_t av, bv, rv;
                            std::memcpy(&av, a + i * 8, 8); std::memcpy(&bv, b + i * 8, 8);
                            rv = (vop == 0xD4) ? (av + bv) : (av - bv);
                            std::memcpy(r + i * 8, &rv, 8);
                        }
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0xD7) { // VPMOVMSKB r32, xmm
                    uint8_t b[16]{};
                    std::memcpy(b, xmm[ea & 15], 16);
                    uint32_t mask = 0;
                    for (int i = 0; i < 16; ++i) if (b[i] & 0x80U) mask |= (1U << i);
                    writeReg(reg, 4, true, mask);
                } else if (vop == 0x70) { // VPSHUFD (pp=1) / VPSHUFHW (pp=2) / VPSHUFLW (pp=3)
                    uint8_t imm8 = code[pos++];
                    nextRip = rip + pos;
                    uint8_t b[16]{}, r[16]{};
                    if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);
                    if (vexPp == 1) {
                        for (int i = 0; i < 4; ++i) std::memcpy(r + i * 4, b + ((imm8 >> (i * 2)) & 3) * 4, 4);
                    } else if (vexPp == 2) {
                        std::memcpy(r, b, 8);
                        for (int i = 0; i < 4; ++i) std::memcpy(r + 8 + i * 2, b + 8 + ((imm8 >> (i * 2)) & 3) * 2, 2);
                    } else {
                        std::memcpy(r + 8, b + 8, 8);
                        for (int i = 0; i < 4; ++i) std::memcpy(r + i * 2, b + ((imm8 >> (i * 2)) & 3) * 2, 2);
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0xC6) { // VSHUFPS / VSHUFPD
                    uint8_t imm8 = code[pos++];
                    nextRip = rip + pos;
                    uint8_t a[16]{}, b[16]{}, r[16]{};
                    std::memcpy(a, xmm[src1], 16);
                    if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);
                    if (vexPp == 0) {
                        std::memcpy(r + 0, a + ((imm8 >> 0) & 3) * 4, 4);
                        std::memcpy(r + 4, a + ((imm8 >> 2) & 3) * 4, 4);
                        std::memcpy(r + 8, b + ((imm8 >> 4) & 3) * 4, 4);
                        std::memcpy(r + 12, b + ((imm8 >> 6) & 3) * 4, 4);
                    } else {
                        std::memcpy(r + 0, a + ((imm8 >> 0) & 1) * 8, 8);
                        std::memcpy(r + 8, b + ((imm8 >> 1) & 1) * 8, 8);
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x60 || vop == 0x61 || vop == 0x62 || vop == 0x6C ||
                           vop == 0x68 || vop == 0x69 || vop == 0x6A || vop == 0x6D) {
                    // VPUNPCKL/H BW/WD/DQ/QDQ
                    uint8_t a[16]{}, b[16]{}, r[16]{};
                    std::memcpy(a, xmm[src1], 16);
                    if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);
                    bool hi = (vop == 0x68 || vop == 0x69 || vop == 0x6A || vop == 0x6D);
                    int elem = (vop == 0x60 || vop == 0x68) ? 1 : (vop == 0x61 || vop == 0x69) ? 2 : (vop == 0x62 || vop == 0x6A) ? 4 : 8;
                    int base = hi ? 8 : 0;
                    int pairs = 8 / elem;
                    for (int i = 0; i < pairs; ++i) {
                        std::memcpy(r + i * 2 * elem, a + base + i * elem, elem);
                        std::memcpy(r + (i * 2 + 1) * elem, b + base + i * elem, elem);
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x71 || vop == 0x72 || vop == 0x73) {
                    // Packed shifts by imm8: VPSRL/VPSRA/VPSLL W/D/Q & VPSRLDQ/VPSLLDQ
                    uint8_t imm8 = code[pos++];
                    nextRip = rip + pos;
                    uint8_t sub = reg & 7;
                    uint8_t b[16]{}, r[16]{};
                    std::memcpy(b, xmm[ea & 15], 16);
                    if (vop == 0x73 && (sub == 3 || sub == 7)) { // byte shift DQ
                        int sh = (imm8 > 16) ? 16 : imm8;
                        if (sub == 3) { if (sh < 16) std::memcpy(r, b + sh, 16 - sh); }
                        else { if (sh < 16) std::memcpy(r + sh, b, 16 - sh); }
                    } else if (vop == 0x71) { // 16-bit
                        for (int i = 0; i < 8; ++i) {
                            uint16_t v = 0, rv = 0; std::memcpy(&v, b + i * 2, 2);
                            if (imm8 < 16) {
                                if (sub == 2) rv = v >> imm8;
                                else if (sub == 4) rv = static_cast<uint16_t>(static_cast<int16_t>(v) >> imm8);
                                else if (sub == 6) rv = v << imm8;
                            }
                            std::memcpy(r + i * 2, &rv, 2);
                        }
                    } else if (vop == 0x72) { // 32-bit
                        for (int i = 0; i < 4; ++i) {
                            uint32_t v = 0, rv = 0; std::memcpy(&v, b + i * 4, 4);
                            if (imm8 < 32) {
                                if (sub == 2) rv = v >> imm8;
                                else if (sub == 4) rv = static_cast<uint32_t>(static_cast<int32_t>(v) >> imm8);
                                else if (sub == 6) rv = v << imm8;
                            }
                            std::memcpy(r + i * 4, &rv, 4);
                        }
                    } else { // 64-bit
                        for (int i = 0; i < 2; ++i) {
                            uint64_t v = 0, rv = 0; std::memcpy(&v, b + i * 8, 8);
                            if (imm8 < 64) {
                                if (sub == 2) rv = v >> imm8;
                                else if (sub == 6) rv = v << imm8;
                            }
                            std::memcpy(r + i * 8, &rv, 8);
                        }
                    }
                    std::memcpy(xmm[src1], r, 16);
                } else {
                    handled = false;
                }
            } else if (vexMap == 2) {
                // VEX Map 2 (0F 38): VPSHUFB, VPTEST, VPABS, VPMOVSX/ZX, VPMIN/MAX, VPMULLD
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint8_t dst = reg & 15;
                uint8_t src1 = vexVvvv & 15;
                nextRip = rip + pos;

                uint8_t a[16]{}, b[16]{}, r[16]{};
                std::memcpy(a, xmm[src1], 16);
                if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);

                if (vop == 0x00) { // VPSHUFB
                    for (int i = 0; i < 16; ++i) r[i] = (b[i] & 0x80U) ? 0 : a[b[i] & 0x0FU];
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x17) { // VPTEST
                    uint64_t d0 = xmm[dst][0], d1 = xmm[dst][1];
                    uint64_t b0 = 0, b1 = 0;
                    std::memcpy(&b0, b, 8); std::memcpy(&b1, b + 8, 8);
                    rflags &= ~(0x1ULL | 0x40ULL | 0x80ULL | 0x800ULL);
                    if (((d0 & b0) | (d1 & b1)) == 0) rflags |= 0x40ULL;
                    if ((((~d0) & b0) | ((~d1) & b1)) == 0) rflags |= 0x1ULL;
                } else if (vop == 0x1C || vop == 0x1D || vop == 0x1E) { // VPABSB/W/D
                    if (vop == 0x1C) {
                        for (int i = 0; i < 16; ++i) { int8_t v = static_cast<int8_t>(b[i]); r[i] = static_cast<uint8_t>(v < 0 ? -v : v); }
                    } else if (vop == 0x1D) {
                        for (int i = 0; i < 8; ++i) { int16_t v; std::memcpy(&v, b + i * 2, 2); uint16_t rv = static_cast<uint16_t>(v < 0 ? -v : v); std::memcpy(r + i * 2, &rv, 2); }
                    } else {
                        for (int i = 0; i < 4; ++i) { int32_t v; std::memcpy(&v, b + i * 4, 4); uint32_t rv = static_cast<uint32_t>(v < 0 ? -v : v); std::memcpy(r + i * 4, &rv, 4); }
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x40) { // VPMULLD
                    for (int i = 0; i < 4; ++i) {
                        int32_t av, bv; std::memcpy(&av, a + i * 4, 4); std::memcpy(&bv, b + i * 4, 4);
                        uint32_t rv = static_cast<uint32_t>(av * bv);
                        std::memcpy(r + i * 4, &rv, 4);
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop >= 0x38 && vop <= 0x3F) { // VPMIN/VPMAX SB/SD/UW/UD
                    if (vop == 0x38 || vop == 0x3C) {
                        for (int i = 0; i < 16; ++i) { int8_t av = a[i], bv = b[i]; r[i] = static_cast<uint8_t>((vop == 0x38) ? (av < bv ? av : bv) : (av > bv ? av : bv)); }
                    } else if (vop == 0x3A || vop == 0x3E) {
                        for (int i = 0; i < 8; ++i) { uint16_t av, bv; std::memcpy(&av, a + i * 2, 2); std::memcpy(&bv, b + i * 2, 2); uint16_t rv = (vop == 0x3A) ? (av < bv ? av : bv) : (av > bv ? av : bv); std::memcpy(r + i * 2, &rv, 2); }
                    } else if (vop == 0x39 || vop == 0x3D) {
                        for (int i = 0; i < 4; ++i) { int32_t av, bv; std::memcpy(&av, a + i * 4, 4); std::memcpy(&bv, b + i * 4, 4); int32_t rv = (vop == 0x39) ? (av < bv ? av : bv) : (av > bv ? av : bv); std::memcpy(r + i * 4, &rv, 4); }
                    } else {
                        for (int i = 0; i < 4; ++i) { uint32_t av, bv; std::memcpy(&av, a + i * 4, 4); std::memcpy(&bv, b + i * 4, 4); uint32_t rv = (vop == 0x3B) ? (av < bv ? av : bv) : (av > bv ? av : bv); std::memcpy(r + i * 4, &rv, 4); }
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if ((vop >= 0x20 && vop <= 0x25) || (vop >= 0x30 && vop <= 0x35)) {
                    // VPMOVSX* (20..25) / VPMOVZX* (30..35)
                    bool sgn = (vop < 0x30);
                    uint8_t kind = vop & 0x0FU;
                    if (kind == 0) { for (int i = 0; i < 8; ++i) { int16_t rv = sgn ? static_cast<int8_t>(b[i]) : b[i]; std::memcpy(r + i * 2, &rv, 2); } }
                    else if (kind == 1) { for (int i = 0; i < 4; ++i) { int32_t rv = sgn ? static_cast<int8_t>(b[i]) : b[i]; std::memcpy(r + i * 4, &rv, 4); } }
                    else if (kind == 2) { for (int i = 0; i < 2; ++i) { int64_t rv = sgn ? static_cast<int8_t>(b[i]) : b[i]; std::memcpy(r + i * 8, &rv, 8); } }
                    else if (kind == 3) { for (int i = 0; i < 4; ++i) { uint16_t v; std::memcpy(&v, b + i * 2, 2); int32_t rv = sgn ? static_cast<int16_t>(v) : v; std::memcpy(r + i * 4, &rv, 4); } }
                    else if (kind == 4) { for (int i = 0; i < 2; ++i) { uint16_t v; std::memcpy(&v, b + i * 2, 2); int64_t rv = sgn ? static_cast<int16_t>(v) : v; std::memcpy(r + i * 8, &rv, 8); } }
                    else { for (int i = 0; i < 2; ++i) { uint32_t v; std::memcpy(&v, b + i * 4, 4); int64_t rv = sgn ? static_cast<int32_t>(v) : v; std::memcpy(r + i * 8, &rv, 8); } }
                    std::memcpy(xmm[dst], r, 16);
                } else {
                    handled = false;
                }
            } else if (vexMap == 3) {
                // VEX Map 3 (0F 3A): VPBLENDVB, VBLENDVPS/PD, VBLENDPS/PD/W, VPALIGNR, VROUND, VPEXTR/VPINSR
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint8_t imm8 = code[pos++];
                uint8_t dst = reg & 15;
                uint8_t src1 = vexVvvv & 15;
                nextRip = rip + pos;

                uint8_t a[16]{}, b[16]{}, r[16]{};
                std::memcpy(a, xmm[src1], 16);
                if (isMem) readMem(mod, ea, b, 16); else std::memcpy(b, xmm[ea & 15], 16);

                if (vop == 0x4C) { // VPBLENDVB xmm, xmm, xmm/m128, xmm(imm8>>4)
                    uint8_t m[16]{};
                    std::memcpy(m, xmm[(imm8 >> 4) & 15], 16);
                    for (int i = 0; i < 16; ++i) r[i] = (m[i] & 0x80U) ? b[i] : a[i];
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x4A || vop == 0x4B) { // VBLENDVPS / VBLENDVPD
                    uint8_t m[16]{};
                    std::memcpy(m, xmm[(imm8 >> 4) & 15], 16);
                    if (vop == 0x4A) {
                        for (int i = 0; i < 4; ++i) std::memcpy(r + i * 4, (m[i * 4 + 3] & 0x80U) ? (b + i * 4) : (a + i * 4), 4);
                    } else {
                        for (int i = 0; i < 2; ++i) std::memcpy(r + i * 8, (m[i * 8 + 7] & 0x80U) ? (b + i * 8) : (a + i * 8), 8);
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x0C || vop == 0x0D || vop == 0x0E) { // VBLENDPS / VBLENDPD / VPBLENDW
                    if (vop == 0x0C) {
                        for (int i = 0; i < 4; ++i) std::memcpy(r + i * 4, ((imm8 >> i) & 1) ? (b + i * 4) : (a + i * 4), 4);
                    } else if (vop == 0x0D) {
                        for (int i = 0; i < 2; ++i) std::memcpy(r + i * 8, ((imm8 >> i) & 1) ? (b + i * 8) : (a + i * 8), 8);
                    } else {
                        for (int i = 0; i < 8; ++i) std::memcpy(r + i * 2, ((imm8 >> i) & 1) ? (b + i * 2) : (a + i * 2), 2);
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x0F) { // VPALIGNR
                    uint8_t cat[32]{};
                    std::memcpy(cat, b, 16);
                    std::memcpy(cat + 16, a, 16);
                    if (imm8 < 32) {
                        int n = std::min<int>(16, 32 - imm8);
                        std::memcpy(r, cat + imm8, n);
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x08 || vop == 0x09 || vop == 0x0A || vop == 0x0B) { // VROUNDPS/PD/SS/SD
                    auto rnd = [&](double v) -> double {
                        switch (imm8 & 3) {
                            case 1: return std::floor(v);
                            case 2: return std::ceil(v);
                            case 3: return std::trunc(v);
                            default: return std::nearbyint(v);
                        }
                    };
                    if (vop == 0x08) {
                        for (int i = 0; i < 4; ++i) { float fv; std::memcpy(&fv, b + i * 4, 4); fv = static_cast<float>(rnd(fv)); std::memcpy(r + i * 4, &fv, 4); }
                    } else if (vop == 0x09) {
                        for (int i = 0; i < 2; ++i) { double dv; std::memcpy(&dv, b + i * 8, 8); dv = rnd(dv); std::memcpy(r + i * 8, &dv, 8); }
                    } else if (vop == 0x0A) {
                        std::memcpy(r, a, 16);
                        float fv; std::memcpy(&fv, b, 4); fv = static_cast<float>(rnd(fv)); std::memcpy(r, &fv, 4);
                    } else {
                        std::memcpy(r, a, 16);
                        double dv; std::memcpy(&dv, b, 8); dv = rnd(dv); std::memcpy(r, &dv, 8);
                    }
                    std::memcpy(xmm[dst], r, 16);
                } else if (vop == 0x14 || vop == 0x15 || vop == 0x16 || vop == 0x17) { // VPEXTRB/W/D/Q, VEXTRACTPS
                    uint8_t s[16]{};
                    std::memcpy(s, xmm[dst], 16);
                    if (vop == 0x14) { uint8_t v = s[imm8 & 15]; writeRm(isMem, ea, isMem ? 1 : 4, v); }
                    else if (vop == 0x15) { uint16_t v; std::memcpy(&v, s + (imm8 & 7) * 2, 2); writeRm(isMem, ea, isMem ? 2 : 4, v); }
                    else if (vop == 0x16 && vexW) { uint64_t v; std::memcpy(&v, s + (imm8 & 1) * 8, 8); writeRm(isMem, ea, 8, v); }
                    else { uint32_t v; std::memcpy(&v, s + (imm8 & 3) * 4, 4); writeRm(isMem, ea, 4, v); }
                } else if (vop == 0x20 || vop == 0x22) { // VPINSRB / VPINSRD / VPINSRQ
                    std::memcpy(r, a, 16);
                    if (vop == 0x20) { r[imm8 & 15] = static_cast<uint8_t>(readRm(isMem, ea, 1)); }
                    else if (vexW) { uint64_t v = readRm(isMem, ea, 8); std::memcpy(r + (imm8 & 1) * 8, &v, 8); }
                    else { uint32_t v = static_cast<uint32_t>(readRm(isMem, ea, 4)); std::memcpy(r + (imm8 & 3) * 4, &v, 4); }
                    std::memcpy(xmm[dst], r, 16);
                } else {
                    handled = false;
                }
            } else {
                handled = false;
            }
        } else if (op == 0x0F) {
            uint8_t op2 = code[pos++];
            if (op2 == 0x05) { // SYSCALL
                handleOrbisSyscall();
                nextRip = rip + pos;
            } else if (op2 == 0x1F || (op2 == 0x1E && repPrefix == 0xF3)) { // Multi-byte NOP / ENDBR64
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t r = 0; bool isMem = false;
                decodeModRm(modrm, ea, r, isMem);
                nextRip = rip + pos;
            } else if (op2 >= 0x80 && op2 <= 0x8F) { // Jcc rel32
                int32_t rel = 0;
                std::memcpy(&rel, code + pos, 4);
                pos += 4;
                nextRip = rip + pos;
                if (evalCondition(op2 - 0x80)) nextRip += static_cast<int64_t>(rel);
            } else if (op2 >= 0x40 && op2 <= 0x4F) { // CMOVcc r, r/m
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                if (evalCondition(op2 - 0x40)) writeReg(reg, opSize, hasRex, readRm(isMem, ea, opSize));
                nextRip = rip + pos;
            } else if (op2 >= 0x90 && op2 <= 0x9F) { // SETcc r/m8
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t r = 0; bool isMem = false;
                decodeModRm(modrm, ea, r, isMem);
                writeRm(isMem, ea, 1, evalCondition(op2 - 0x90) ? 1ULL : 0ULL);
                nextRip = rip + pos;
            } else if (op2 == 0xB6 || op2 == 0xB7 || op2 == 0xBE || op2 == 0xBF) { // MOVZX / MOVSX
                int srcSz = (op2 == 0xB6 || op2 == 0xBE) ? 1 : 2;
                bool isSigned = (op2 == 0xBE || op2 == 0xBF);
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint64_t v = readRm(isMem, ea, srcSz);
                if (isSigned) {
                    if (srcSz == 1) v = static_cast<uint64_t>(static_cast<int64_t>(static_cast<int8_t>(v)));
                    else v = static_cast<uint64_t>(static_cast<int64_t>(static_cast<int16_t>(v)));
                }
                writeReg(reg, opSize, hasRex, v);
                nextRip = rip + pos;
            } else if (op2 == 0xAF) { // IMUL r, r/m
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                int64_t a = static_cast<int64_t>(readReg(reg, opSize, hasRex));
                int64_t b = static_cast<int64_t>(readRm(isMem, ea, opSize));
                writeReg(reg, opSize, hasRex, static_cast<uint64_t>(a * b));
                nextRip = rip + pos;
            } else if (op2 == 0x10 || op2 == 0x11 || op2 == 0x28 || op2 == 0x29 || op2 == 0x6F || op2 == 0x7F) {
                // SSE MOVUPS/MOVAPS/MOVDQA/MOVDQU
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                bool isStore = (op2 == 0x11 || op2 == 0x29 || op2 == 0x7F);
                if (isStore) {
                    if (isMem) writeMem(mod, ea, xmm[reg & 15], 16);
                    else std::memcpy(xmm[ea & 15], xmm[reg & 15], 16);
                } else {
                    if (isMem) readMem(mod, ea, xmm[reg & 15], 16);
                    else std::memcpy(xmm[reg & 15], xmm[ea & 15], 16);
                }
                nextRip = rip + pos;
            } else if (op2 == 0xB0 || op2 == 0xB1) { // CMPXCHG r/m, r
                int sz = (op2 == 0xB0) ? 1 : opSize;
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint64_t acc = readReg(0, sz, hasRex);
                uint64_t dstVal = readRm(isMem, ea, sz);
                updateFlagsSub(acc, dstVal, acc - dstVal, sz);
                if (acc == dstVal) {
                    writeRm(isMem, ea, sz, readReg(reg, sz, hasRex));
                } else {
                    writeReg(0, sz, hasRex, dstVal);
                }
                nextRip = rip + pos;
            } else if (op2 == 0xC0 || op2 == 0xC1) { // XADD r/m, r
                int sz = (op2 == 0xC0) ? 1 : opSize;
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint64_t dstVal = readRm(isMem, ea, sz);
                uint64_t srcVal = readReg(reg, sz, hasRex);
                uint64_t sum = dstVal + srcVal;
                updateFlagsAdd(dstVal, srcVal, sum, sz);
                writeReg(reg, sz, hasRex, dstVal);
                writeRm(isMem, ea, sz, sum);
                nextRip = rip + pos;
            } else if (op2 >= 0xC8 && op2 <= 0xCF) { // BSWAP r32/r64
                uint8_t r = (op2 - 0xC8) | (rexB ? 8 : 0);
                if (rexW) {
                    regs[r] = __builtin_bswap64(regs[r]);
                } else {
                    regs[r] = static_cast<uint64_t>(__builtin_bswap32(static_cast<uint32_t>(regs[r])));
                }
                nextRip = rip + pos;
            } else if (op2 == 0xBC || op2 == 0xBD) { // BSF / BSR
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint64_t v = readRm(isMem, ea, opSize);
                if (v == 0) {
                    rflags |= 0x40ULL; // ZF = 1
                } else {
                    rflags &= ~0x40ULL; // ZF = 0
                    uint64_t idx = (op2 == 0xBC) ? static_cast<uint64_t>(__builtin_ctzll(v))
                                                 : static_cast<uint64_t>(63 - __builtin_clzll(v));
                    writeReg(reg, opSize, hasRex, idx);
                }
                nextRip = rip + pos;
            } else if (op2 == 0x57 || op2 == 0xEF) { // XORPS / PXOR
                uint8_t modrm = code[pos++];
                uint64_t ea = 0; uint8_t reg = 0; bool isMem = false;
                decodeModRm(modrm, ea, reg, isMem);
                uint64_t src[2]{};
                if (isMem) readMem(mod, ea, src, 16);
                else std::memcpy(src, xmm[ea & 15], 16);
                xmm[reg & 15][0] ^= src[0];
                xmm[reg & 15][1] ^= src[1];
                nextRip = rip + pos;
            } else {
                handled = false;
            }
        } else {
            handled = false;
        }

        if (!handled) {
            char buf[200];
            std::snprintf(
                buf,
                sizeof(buf),
                "Unimpl op @0x%llX (insns=%llu): %02X %02X %02X %02X %02X %02X",
                static_cast<unsigned long long>(rip),
                static_cast<unsigned long long>(totalInsns),
                code[0], code[1], code[2], code[3], code[4], code[5]
            );
            halted = true;
            haltReason = buf;
            rep.state = "Paused";
            rep.stopReason = haltReason;
            appendRuntimeLog("[CPU:x86_64] " + haltReason);
            uint64_t rBase = reinterpret_cast<uint64_t>(mod.arenaBase);
            std::string trace = "[CPU:TraceVA]";
            for (uint32_t k = 6; k >= 1; --k) {
                uint64_t h = ripHistory[(ripHistIdx - k) & 7U];
                char tb[32];
                uint64_t va = (h >= rBase && h < rBase + mod.arenaSize) ? (h - rBase + mod.baseVaddr) : h;
                std::snprintf(tb, sizeof(tb), " 0x%llX", static_cast<unsigned long long>(va));
                trace += tb;
            }
            appendRuntimeLog(trace);
            uint64_t prevRip = ripHistory[(ripHistIdx - 2) & 7U];
            uint8_t pbytes[12]{};
            if (readMem(mod, prevRip, pbytes, 12)) {
                char pb[128];
                std::snprintf(pb, sizeof(pb), "[CPU:PrevBytes @0x%llX] %02X %02X %02X %02X %02X %02X %02X %02X %02X %02X",
                    static_cast<unsigned long long>(prevRip - rBase + mod.baseVaddr),
                    pbytes[0], pbytes[1], pbytes[2], pbytes[3], pbytes[4],
                    pbytes[5], pbytes[6], pbytes[7], pbytes[8], pbytes[9]);
                appendRuntimeLog(pb);
            }
            break;
        }

        rip = nextRip;
        stepCount++;
        totalInsns++;
    }

    if (rep.state == "Idle") {
        rep.state = "Running";
        rep.stopReason = "Burst complete";
    }
    rep.instructionsExecuted = totalInsns;
    rep.hleTrapsHandled = totalTraps;
    rep.syscallsHandled = totalSyscalls;
    rep.lastRip = rip;
    return rep;
}

} // namespace pgps4
