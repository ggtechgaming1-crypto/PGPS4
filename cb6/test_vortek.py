"""Patch the pinned staged Vortek client. No driver, loader, or protocol change."""
from pathlib import Path
import sys

path = Path(sys.argv[1])
src = path.read_text()

def edit(name, old, new):
    global src
    start = src.index(' vt_call_vk' + name + '(')
    stop = src.index('\n}', start)
    body = src[start:stop]
    if body.count(old) != 1:
        raise ValueError('Unexpected Vortek client function ' + name)
    src = src[:start] + body.replace(old, new) + src[stop:]

edit('CreateImage', '    VT_CALL_LOCK();', '''    *pImage = VK_NULL_HANDLE;
    VT_CALL_LOCK();''')
edit('CreateImage', '''    VT_RECV_CHECKED(VT_RETURN);

    uint64_t imageId;''', r'''    char* inputBuffer = NULL;
    int replySize = 0;
    int result = vt_recv(clientRing, &inputBuffer, &replySize, &globalMemoryPool);
    if (result != VK_SUCCESS || !inputBuffer || replySize < VK_HANDLE_BYTE_COUNT) {
        fprintf(stderr, "CB6_FAIL create result=%d size=%d\n", result, replySize);
        VT_CALL_UNLOCK();
        return result != VK_SUCCESS ? (VkResult)result : VK_ERROR_DEVICE_LOST;
    }
    uint64_t imageId = 0;''')
edit('CreateImage', '    VkObject* imageObject = VkObject_create', r'''    if (imageId == VKOBJECT_NULL_ID) {
        fprintf(stderr, "CB6_FAIL create null image\n");
        VT_CALL_UNLOCK();
        return VK_ERROR_DEVICE_LOST;
    }
    VkObject* imageObject = VkObject_create''')
edit('DestroyImage', '    VT_CALL_LOCK();', '''    if (!image) return;
    VT_CALL_LOCK();''')
edit('DestroyImage', '    VkObject_free(imageObject);', r'''    if (getenv("CB6_IMAGE_TRACE")) {
        static unsigned drops;
        if (++drops <= 384)
            fprintf(stderr, "CB6_DROP n=%u image=%06x\n", drops, (unsigned)(imageObject->id & 0xffffffu));
    }
    VkObject_free(imageObject);''')
edit('EndCommandBuffer', '    vt_send(serverRing, REQUEST_CODE_VK_END_COMMAND_BUFFER, batch->buffer, batch->size);',
     r'''    const int expected = batch->size;
    const int sent = vt_send(serverRing, REQUEST_CODE_VK_END_COMMAND_BUFFER, batch->buffer, expected);
    if (sent != expected) {
        fprintf(stderr, "CB6_FAIL batch sent=%d expected=%d\n", sent, expected);
        batch->size = 0;
        VT_CALL_UNLOCK();
        return VK_ERROR_DEVICE_LOST;
    }''')
edit('CmdCopyImage', '    CommandBatch* batch = commandBufferObject->tag;', r'''    if (getenv("CB6_IMAGE_TRACE")) {
        static unsigned copies;
        const unsigned n = __atomic_add_fetch(&copies, 1u, __ATOMIC_RELAXED);
        if (n <= 384)
            fprintf(stderr, "CB6_COPY n=%u src=%06x dst=%06x regions=%u\n", n,
                    (unsigned)(srcImageObject->id & 0xffffffu),
                    (unsigned)(dstImageObject->id & 0xffffffu), regionCount);
    }
    CommandBatch* batch = commandBufferObject->tag;''')
path.write_text('#include <stdio.h>\n#include <stdlib.h>\n' + src)
print('CB6P staged Vortek image and batch checks')
