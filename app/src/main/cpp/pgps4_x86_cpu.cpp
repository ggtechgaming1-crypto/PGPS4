#include "pgps4_x86_cpu.h"

#include <sys/mman.h>
#include <cstdio>
#include <cstring>

namespace pgps4 {

X86GuestCpu::~X86GuestCpu() {
    reset();
}

void X86GuestCpu::reset() {
    if (stackBase != nullptr) {
        munmap(stackBase, kGuestStackSize);
        stackBase = nullptr;
    }
    std::memset(regs, 0, sizeof(regs));
    rip = 0;
    rflags = 0x202ULL;
    fsBase = 0;
    stackVaddrLow = 0;
    stackVaddrHigh = 0;
    totalInsns = 0;
    totalTraps = 0;
    totalSyscalls = 0;
    initialized = false;
}

bool X86GuestCpu::init(const LoadedGuestModule& mod) {
    reset();
    if (!mod.loaded || mod.arenaBase == nullptr || mod.arenaSize == 0) {
        return false;
    }

    void* st = mmap(nullptr, kGuestStackSize, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (st == MAP_FAILED) {
        return false;
    }

    stackBase = st;
    stackVaddrLow = reinterpret_cast<uint64_t>(st);
    stackVaddrHigh = stackVaddrLow + kGuestStackSize;

    // Set up PS4 Orbis entry registers (System V AMD64 ABI)
    uint64_t runtimeBase = reinterpret_cast<uint64_t>(mod.arenaBase);
    rip = runtimeBase + (mod.entryVaddr - mod.baseVaddr);
    regs[4] = (stackVaddrHigh - 0x100ULL) & ~0xFULL; // RSP (16-byte aligned)
    regs[5] = regs[4];                                // RBP
    // RDI = pointer to Orbis entry args (argc=1, argv[0]="eboot.bin")
    regs[7] = stackVaddrHigh - 0x80ULL;
    fsBase = (mod.tlsVaddr >= mod.baseVaddr) ? (runtimeBase + (mod.tlsVaddr - mod.baseVaddr)) : stackVaddrLow;

    // Push exit sentinel return address onto guest stack
    push64(mod, kExitSentinelRip);

    initialized = true;
    char buf[220];
    std::snprintf(
        buf,
        sizeof(buf),
        "[CPU:x86_64] Init OK | RIP=0x%llX (VA 0x%llX) | RSP=0x%llX | Stack=2MB",
        static_cast<unsigned long long>(rip),
        static_cast<unsigned long long>(mod.entryVaddr),
        static_cast<unsigned long long>(regs[4])
    );
    appendRuntimeLog(buf);
    return true;
}

uint8_t* X86GuestCpu::translatePtr(const LoadedGuestModule& mod, uint64_t addr, size_t len) const {
    if (len == 0) return nullptr;
    // 1. Runtime arena address
    uint64_t arenaLo = reinterpret_cast<uint64_t>(mod.arenaBase);
    uint64_t arenaHi = arenaLo + mod.arenaSize;
    if (addr >= arenaLo && addr + len <= arenaHi && addr + len >= addr) {
        return reinterpret_cast<uint8_t*>(addr);
    }
    // 2. Guest stack address
    if (addr >= stackVaddrLow && addr + len <= stackVaddrHigh && addr + len >= addr) {
        return reinterpret_cast<uint8_t*>(addr);
    }
    // 3. Raw guest VA fallback (baseVaddr .. baseVaddr + arenaSize)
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

void X86GuestCpu::updateFlagsSub64(uint64_t a, uint64_t b, uint64_t res) {
    rflags &= ~(0x1ULL | 0x40ULL | 0x80ULL | 0x800ULL);
    if (res == 0) rflags |= 0x40ULL;             // ZF
    if ((res >> 63) & 1ULL) rflags |= 0x80ULL;   // SF
    if (a < b) rflags |= 0x1ULL;                 // CF
    if ((((a ^ b) & (a ^ res)) >> 63) & 1ULL) rflags |= 0x800ULL; // OF
}

void X86GuestCpu::updateFlagsLogic64(uint64_t res) {
    rflags &= ~(0x1ULL | 0x40ULL | 0x80ULL | 0x800ULL);
    if (res == 0) rflags |= 0x40ULL;
    if ((res >> 63) & 1ULL) rflags |= 0x80ULL;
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
        const auto& slot = mod.importSlots[slotIdx - 1];
        fnName = slot.resolvedName;
    }

    // Default Orbis HLE return value: 0 (SCE_OK)
    uint64_t retVal = 0;
    if (fnName == "sceVideoOutOpen" || fnName == "scePadOpen" || fnName == "sceAudioOutOpen") {
        retVal = 1; // Valid handle
    } else if (fnName == "sceKernelGetProcessTime") {
        retVal = totalInsns * 10ULL;
    }

    if (totalTraps <= 24) {
        char buf[220];
        std::snprintf(
            buf,
            sizeof(buf),
            "[HLE:Trap #%llu] %s(rdi=0x%llX, rsi=0x%llX) -> %lld",
            static_cast<unsigned long long>(totalTraps),
            fnName.c_str(),
            static_cast<unsigned long long>(regs[7]),
            static_cast<unsigned long long>(regs[6]),
            static_cast<long long>(retVal)
        );
        appendRuntimeLog(buf);
    }

    regs[0] = retVal; // RAX
    uint64_t retAddr = 0;
    if (!pop64(mod, retAddr)) {
        return false;
    }
    rip = retAddr;
    return true;
}

bool X86GuestCpu::handleOrbisSyscall() {
    totalSyscalls++;
    uint64_t sysNo = regs[0];
    if (totalSyscalls <= 12) {
        char buf[160];
        std::snprintf(
            buf,
            sizeof(buf),
            "[Orbis:Syscall #%llu] num=%llu (rdi=0x%llX) -> 0",
            static_cast<unsigned long long>(totalSyscalls),
            static_cast<unsigned long long>(sysNo),
            static_cast<unsigned long long>(regs[7])
        );
        appendRuntimeLog(buf);
    }
    regs[0] = 0; // SCE_OK
    return true;
}

X86CpuReport X86GuestCpu::runBurst(const LoadedGuestModule& mod, uint64_t maxInstructions) {
    X86CpuReport rep{};
    if (!initialized) {
        rep.state = "Uninit";
        rep.stopReason = "CPU not initialized";
        return rep;
    }

    uint64_t stepCount = 0;
    while (stepCount < maxInstructions) {
        if (rip == kExitSentinelRip) {
            rep.state = "Exited";
            rep.stopReason = "Entry returned cleanly (RAX=" + std::to_string(regs[0]) + ")";
            break;
        }
        if (rip >= kHleTrampolineBase && rip < kHleTrampolineEnd) {
            if (!handleHleTrampoline(mod)) {
                rep.state = "TrapErr";
                rep.stopReason = "Stack pop failed at HLE trampoline";
                break;
            }
            stepCount++;
            totalInsns++;
            continue;
        }

        uint8_t code[16]{};
        if (!readMem(mod, rip, code, 15)) {
            if (!readMem(mod, rip, code, 1)) {
                char buf[128];
                std::snprintf(buf, sizeof(buf), "Fetch fault @0x%llX", static_cast<unsigned long long>(rip));
                rep.state = "Fault";
                rep.stopReason = buf;
                appendRuntimeLog("[CPU:x86_64] " + rep.stopReason);
                break;
            }
        }

        size_t pos = 0;
        bool rexW = false, rexR = false, rexX = false, rexB = false;
        bool has66 = false;
        uint8_t repPrefix = 0;

        // Parse legacy & REX prefixes
        while (pos < 8) {
            uint8_t b = code[pos];
            if (b == 0x66) { has66 = true; pos++; }
            else if (b == 0xF2 || b == 0xF3) { repPrefix = b; pos++; }
            else if (b == 0x64 || b == 0x65 || b == 0x2E || b == 0x3E || b == 0xF0) { pos++; }
            else if ((b & 0xF0) == 0x40) {
                rexW = (b & 0x08) != 0;
                rexR = (b & 0x04) != 0;
                rexX = (b & 0x02) != 0;
                rexB = (b & 0x01) != 0;
                pos++;
            } else {
                break;
            }
        }

        uint8_t op = code[pos++];
        bool handled = true;
        uint64_t nextRip = rip + pos;

        auto decodeModRmAddr = [&](uint8_t modrm, uint64_t& outAddr, uint8_t& outReg, bool& isMem) -> bool {
            uint8_t m = (modrm >> 6) & 3;
            outReg = ((modrm >> 3) & 7) | (rexR ? 8 : 0);
            uint8_t rm = (modrm & 7) | (rexB ? 8 : 0);
            if (m == 3) {
                isMem = false;
                outAddr = rm;
                return true;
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
            outAddr = ea;
            return true;
        };

        if (op == 0x90) { // NOP
            nextRip = rip + pos;
        } else if (op >= 0x50 && op <= 0x57) { // PUSH r64
            uint8_t r = (op - 0x50) | (rexB ? 8 : 0);
            push64(mod, regs[r]);
            nextRip = rip + pos;
        } else if (op >= 0x58 && op <= 0x5F) { // POP r64
            uint8_t r = (op - 0x58) | (rexB ? 8 : 0);
            pop64(mod, regs[r]);
            nextRip = rip + pos;
        } else if (op >= 0xB8 && op <= 0xBF) { // MOV r, imm32/64
            uint8_t r = (op - 0xB8) | (rexB ? 8 : 0);
            if (rexW) {
                uint64_t imm64 = 0;
                std::memcpy(&imm64, code + pos, 8);
                pos += 8;
                regs[r] = imm64;
            } else {
                uint32_t imm32 = 0;
                std::memcpy(&imm32, code + pos, 4);
                pos += 4;
                regs[r] = imm32;
            }
            nextRip = rip + pos;
        } else if (op == 0x89 || op == 0x8B || op == 0x8D || op == 0x31 || op == 0x33 || op == 0x85 || op == 0x39 || op == 0x01 || op == 0x29) {
            uint8_t modrm = code[pos++];
            uint64_t ea = 0;
            uint8_t reg = 0;
            bool isMem = false;
            decodeModRmAddr(modrm, ea, reg, isMem);
            nextRip = rip + pos;

            auto readRm = [&]() -> uint64_t {
                if (!isMem) return rexW ? regs[ea] : (regs[ea] & 0xFFFFFFFFULL);
                uint64_t v = 0;
                readMem(mod, ea, &v, rexW ? 8 : 4);
                return v;
            };
            auto writeRm = [&](uint64_t v) {
                if (!isMem) regs[ea] = rexW ? v : (v & 0xFFFFFFFFULL);
                else writeMem(mod, ea, &v, rexW ? 8 : 4);
            };

            if (op == 0x89) { // MOV r/m, r
                writeRm(regs[reg]);
            } else if (op == 0x8B) { // MOV r, r/m
                uint64_t v = readRm();
                regs[reg] = rexW ? v : (v & 0xFFFFFFFFULL);
            } else if (op == 0x8D) { // LEA r, m
                regs[reg] = rexW ? ea : (ea & 0xFFFFFFFFULL);
            } else if (op == 0x31) { // XOR r/m, r
                uint64_t r = readRm() ^ (rexW ? regs[reg] : (regs[reg] & 0xFFFFFFFFULL));
                writeRm(r);
                updateFlagsLogic64(r);
            } else if (op == 0x33) { // XOR r, r/m
                uint64_t r = (rexW ? regs[reg] : (regs[reg] & 0xFFFFFFFFULL)) ^ readRm();
                regs[reg] = rexW ? r : (r & 0xFFFFFFFFULL);
                updateFlagsLogic64(r);
            } else if (op == 0x85) { // TEST r/m, r
                updateFlagsLogic64(readRm() & (rexW ? regs[reg] : (regs[reg] & 0xFFFFFFFFULL)));
            } else if (op == 0x39) { // CMP r/m, r
                uint64_t a = readRm();
                uint64_t b = rexW ? regs[reg] : (regs[reg] & 0xFFFFFFFFULL);
                updateFlagsSub64(a, b, a - b);
            } else if (op == 0x01) { // ADD r/m, r
                uint64_t r = readRm() + (rexW ? regs[reg] : (regs[reg] & 0xFFFFFFFFULL));
                writeRm(r);
                updateFlagsLogic64(r);
            } else if (op == 0x29) { // SUB r/m, r
                uint64_t a = readRm();
                uint64_t b = rexW ? regs[reg] : (regs[reg] & 0xFFFFFFFFULL);
                uint64_t r = a - b;
                writeRm(r);
                updateFlagsSub64(a, b, r);
            }
        } else if (op == 0x83 || op == 0x81 || op == 0xC7) {
            uint8_t modrm = code[pos++];
            uint64_t ea = 0;
            uint8_t subop = 0;
            bool isMem = false;
            decodeModRmAddr(modrm, ea, subop, isMem);
            int64_t imm = 0;
            if (op == 0x83) {
                imm = static_cast<int8_t>(code[pos++]);
            } else {
                int32_t i32 = 0;
                std::memcpy(&i32, code + pos, 4);
                pos += 4;
                imm = i32;
            }
            nextRip = rip + pos;
            uint64_t cur = 0;
            if (!isMem) cur = rexW ? regs[ea] : (regs[ea] & 0xFFFFFFFFULL);
            else readMem(mod, ea, &cur, rexW ? 8 : 4);

            uint64_t res = cur;
            bool doWrite = true;
            if (op == 0xC7) {
                res = static_cast<uint64_t>(imm);
            } else {
                switch (subop & 7) {
                    case 0: res = cur + static_cast<uint64_t>(imm); updateFlagsLogic64(res); break; // ADD
                    case 4: res = cur & static_cast<uint64_t>(imm); updateFlagsLogic64(res); break; // AND
                    case 5: res = cur - static_cast<uint64_t>(imm); updateFlagsSub64(cur, static_cast<uint64_t>(imm), res); break; // SUB
                    case 7: res = cur - static_cast<uint64_t>(imm); updateFlagsSub64(cur, static_cast<uint64_t>(imm), res); doWrite = false; break; // CMP
                    default: handled = false; break;
                }
            }
            if (handled && doWrite) {
                if (!isMem) regs[ea] = rexW ? res : (res & 0xFFFFFFFFULL);
                else writeMem(mod, ea, &res, rexW ? 8 : 4);
            }
        } else if (op == 0xE8) { // CALL rel32
            int32_t rel = 0;
            std::memcpy(&rel, code + pos, 4);
            pos += 4;
            nextRip = rip + pos;
            push64(mod, nextRip);
            nextRip = nextRip + static_cast<int64_t>(rel);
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
                rep.state = "StackErr";
                rep.stopReason = "RET pop failed";
                break;
            }
            nextRip = retAddr;
        } else if (op == 0xFF) { // CALL/JMP r/m64 (PLT/GOT)
            uint8_t modrm = code[pos++];
            uint64_t ea = 0;
            uint8_t subop = 0;
            bool isMem = false;
            decodeModRmAddr(modrm, ea, subop, isMem);
            nextRip = rip + pos;
            uint64_t target = 0;
            if (!isMem) target = regs[ea];
            else readMem(mod, ea, &target, 8);
            if ((subop & 7) == 2) { // CALL
                push64(mod, nextRip);
                nextRip = target;
            } else if ((subop & 7) == 4) { // JMP
                nextRip = target;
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
                uint64_t ea = 0;
                uint8_t r = 0;
                bool isMem = false;
                decodeModRmAddr(modrm, ea, r, isMem);
                nextRip = rip + pos;
            } else if (op2 >= 0x80 && op2 <= 0x8F) { // Jcc rel32
                int32_t rel = 0;
                std::memcpy(&rel, code + pos, 4);
                pos += 4;
                nextRip = rip + pos;
                if (evalCondition(op2 - 0x80)) nextRip += static_cast<int64_t>(rel);
            } else {
                handled = false;
            }
        } else {
            (void)has66;
            handled = false;
        }

        if (!handled) {
            char buf[196];
            std::snprintf(
                buf,
                sizeof(buf),
                "Unimpl op @0x%llX: %02X %02X %02X %02X",
                static_cast<unsigned long long>(rip),
                code[0], code[1], code[2], code[3]
            );
            rep.state = "Paused";
            rep.stopReason = buf;
            appendRuntimeLog("[CPU:x86_64] " + rep.stopReason);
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
