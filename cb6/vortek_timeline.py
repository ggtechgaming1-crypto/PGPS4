"""Correct the timeline reply in the known ARM64 Vortek renderer only.

vt_handle_vkGetSemaphoreCounterValue stores the Vulkan output at sp and
the semaphore handle at sp+8. The return payload must point at the former.
Source equivalent in request_handler.c:
    vt_send(context->clientRing, result, &value, sizeof(value));
"""
from hashlib import sha256
from pathlib import Path
from struct import unpack_from, pack_into
import sys

ORIGINAL = "a31bc243e9307b4803c1c3d7d5fec13e79daee6615dd8b3e900474aa8f82190e"
FIXED = "61f885d6b16447e62251cc48c4689058fdf050c220ed52b4576d9f2c4ebb35be"
REPLY = 0x29b84  # .text VA 0x2ab84 in this exact library
COUNTER_OUTPUT = 0x29b4c

def source_offset(data, pos, reg):
    insn, = unpack_from("<I", data, pos)
    # ADD Xreg, SP, #imm12 with no shift.
    if insn & ~(4095 << 10) != (0x910003e0 | reg):
        raise ValueError("Unexpected argument instruction")
    return (insn >> 10) & 4095

def check_reply(data, expected):
    output = source_offset(data, COUNTER_OUTPUT, 2)
    payload = source_offset(data, REPLY, 1)
    if output != 0 or payload != expected:
        raise ValueError("Unexpected timeline stack layout")
    for tick in (0, 1, 132, 2**32 + 11, 2**63 - 1):
        handle = 0xb400006000123000
        frame = bytearray(16)
        pack_into("<Q", frame, 8, handle)
        pack_into("<Q", frame, output, tick)
        returned, = unpack_from("<Q", frame, payload)
        if returned != (handle if expected == 8 else tick):
            raise ValueError("Timeline reply failed model check")

def verify(data):
    if sha256(data).hexdigest() != FIXED:
        raise ValueError("Expected the verified CB6Q timeline renderer")
    check_reply(data, 0)

def corrected(data):
    digest = sha256(data).hexdigest()
    if digest == FIXED:
        verify(data)
        return data
    if digest != ORIGINAL:
        raise ValueError(f"Unknown Vortek renderer SHA256 {digest}. Stopping without changes.")
    check_reply(data, 8)
    buf = bytearray(data)
    # Change only the data pointer passed to RingBuffer_write. Leave the
    # driver call, its VkResult, the 8-byte length, and all waits intact.
    pack_into("<I", buf, REPLY, 0x910003e1)
    verify(buf)
    return bytes(buf)

if __name__ == '__main__':
    path = Path(sys.argv[1])
    if path.name != "libvortekrenderer.so" or path.is_symlink():
        raise ValueError("Expected staged Vortek renderer")
    original = path.read_bytes()
    result = corrected(original)
    if original != result:
        path.write_bytes(result)
    verify(path.read_bytes())
    print("CB6Q timeline payload verified", FIXED)
