from pathlib import Path
import sys
import subprocess as sp
from tempfile import TemporaryDirectory
root=Path(sys.argv[1]).resolve()
def change(s,a,b):
 assert s.count(a)==1,(a,s.count(a))
 return s.replace(a,b)
def patch(name,fn):
 p=root/name
 src=p.read_text()
 p.write_text(fn(src))
def stable(s):
 s=change(s,'#include <numeric>','#include <cstdio>\n#include <cstdlib>\n#include <memory>\n#include <type_traits>\n#include <numeric>')
 s=change(s,'template <class T>\nclass SlotVector','template <class T, bool Stable = false>\nclass SlotVector')
 s=change(s,'        delete[] values;\n    }','        if constexpr (!Stable) {\n            delete[] values;\n        }\n    }')
 i=s.index('        Entry* const new_values')
 j=s.index('        stored_bitset.resize',i)
 s=s[:i]+'''        if constexpr (Stable) {
            if (values_capacity && std::getenv("CB6_IMAGE_TRACE")) {
                std::fprintf(stderr, "CB6_GROW old=%zu new=%zu\\n", values_capacity, new_capacity);
            }
            // Only the block directory moves. A nested insert can hold references
            // to an existing image and its ImageInfo throughout a resize.
            while (values.blocks.size() * InitialCapacity < new_capacity) {
                values.blocks.emplace_back(std::make_unique<Entry[]>(InitialCapacity));
            }
        } else {
'''+''.join('    '+l for l in s[i:j].rstrip().splitlines(True))+'''
            delete[] values;
            values = new_values;
        }

'''+s[j:]
 return change(s,'''        delete[] values;
        values = new_values;
        values_capacity = new_capacity;
    }

    Entry* values = nullptr;''','''        values_capacity = new_capacity;
    }

    struct BlockStorage {
        std::vector<std::unique_ptr<Entry[]>> blocks;
        Entry& operator[](std::size_t i) const noexcept {
            return blocks[i / InitialCapacity][i % InitialCapacity];
        }
    };
    std::conditional_t<Stable, BlockStorage, Entry*> values{};''')
patch('src/common/slot_vector.h',stable)
tc='src/video_core/texture_cache/'
patch(tc+'texture_cache.h',lambda s: change(change(s,'Common::SlotVector<Image> slot_images;', 'Common::SlotVector<Image, true> slot_images;'),'    void DeleteImage(ImageId image_id);','''    void DeleteImage(ImageId image_id);
    void RetireImage(ImageId image_id, u64 uid);'''))
patch(tc+'image.h',lambda s:change(s,'    u64 tick_accessed_last{};','    u64 tick_accessed_last{};\n    u64 last_barrier_tick{};\n    bool has_image_copy{};'))
patch(tc+'image.cpp',lambda s:change(s,'    auto& last_state = backing->state;', '''    // A transfer may reuse an already transitioned image. Record the use
    // before the no-barrier fast path, even for an unchanged layout.
    last_barrier_tick = scheduler->CurrentTick();
    auto& last_state = backing->state;'''))
def retirement(s):
 s=change(s,'#include <xxhash.h>', '#include <xxhash.h>\n#include <cstdio>\n#include <cstdlib>')
 s=change(s,'    lru_cache.Touch(image.lru_id, gc_tick);','''    if (True(image.flags & ImageFlagBits::Registered)) {
        lru_cache.Touch(image.lru_id, gc_tick);
    }''')
 s=change(s,'    scheduler.DeferOperation([this, image_id] {\n        Image& image = slot_images[image_id];','''    RetireImage(image_id, image.image_uid);
}

void TextureCache::RetireImage(ImageId image_id, u64 uid) {
    scheduler.DeferOperation([this, image_id, uid] {
        if (!slot_images.is_allocated(image_id)) {
            return;
        }
        Image& image = slot_images[image_id];
        if (image.image_uid != uid || True(image.flags & ImageFlagBits::Registered)) {
            return;
        }
        // The first callback only certifies the tick at unregistration. Do
        // not release an image used again by a later recorded transfer.
        if (download_images.contains(image_id) ||
            image.last_barrier_tick > scheduler.GetMasterSemaphore()->KnownGpuTick()) {
            if (std::getenv("CB6_IMAGE_TRACE")) {
                static thread_local unsigned count{};
                if (++count <= 32) {
                    std::fprintf(stderr, "CB6_HOLD uid=%llu used=%llu done=%llu pending=%d\\n",
                                 static_cast<unsigned long long>(uid),
                                 static_cast<unsigned long long>(image.last_barrier_tick),
                                 static_cast<unsigned long long>(scheduler.GetMasterSemaphore()->KnownGpuTick()),
                                 int(download_images.contains(image_id)));
                }
            }
            RetireImage(image_id, uid);
            return;
        }''')
 return s
patch(tc+'texture_cache.cpp',retirement)

patch('runtime/scripts/build-vortek-client.sh', lambda s: change(s,
    '# Task 4 reuses the same protocol header from runtime/vortek-protocol/.',
    'python3 /cb6/test_vortek.py "$build_dir/src/vulkan_calls.c"'))
# Exercise the actual container and the actual retirement function with a test timeline.
with TemporaryDirectory() as d:
 t=Path(d)
 (t/'common').mkdir()
 (t/'common/assert.h').write_text('#pragma once\n#include <cassert>\n#define DEBUG_ASSERT(x) assert(x)\n')
 code=(root/tc/'texture_cache.cpp').read_text()
 i=code.index('void TextureCache::RetireImage(')
 (t/'retire.inc').write_text(code[i:code.index('\n}',i)+2])
 sp.run(['g++','-std=c++20','-I'+str(t),'-I'+str(root/'src'),str(Path(__file__).with_suffix('.cpp')),'-o',str(t/'test')],check=True)
 sp.run([str(t/'test')],check=True)

# Captain Blood only. Keep the original path for any unsupported shape.
mips = Path(__file__).with_name('test_mips.h')
(root/tc/'cb6_mips.h').write_bytes(mips.read_bytes())
decl = 'CopyImageWithBuffer(Image& src_image, vk::Buffer buffer, u64 offset)'
patch(tc+'image.h',lambda s:change(s, decl, decl[:-1]+', bool separate_mips = false)'))
def staged(s):
 # CopyMip and Resolve may not set GpuModified. Do not lose their results on growth.
 for signature in ('void Image::CopyMip(', 'void Image::Resolve(', 'void Image::CopyImage(', 'void Image::CopyImageWithBuffer('):
  i=s.index('{',s.index(signature))+1
  s=s[:i]+'\n    has_image_copy = true;'+s[i:]
 s=change(s, decl, decl[:-1]+', bool separate_mips)')
 start=s.index('void Image::CopyImageWithBuffer(')
 stop=s.index('void Image::CopyMip(', start)
 body=change(s[start:stop], '.bufferOffset = offset,',
    '.bufferOffset = offset + (separate_mips ? src_info.mips_layout[mip].offset : 0),')
 return s[:start]+body+s[stop:]
patch(tc+'image.cpp',staged)

def expansion(s):
 inc='#include "video_core/texture_cache/texture_cache.h"'
 s=change(s, inc, inc+'\n#include "video_core/texture_cache/cb6_mips.h"')
 return change(s, '''    RefreshImage(new_image);
    new_image.CopyImage(src_image);''', r'''    RefreshImage(new_image);
    static const bool captain = std::getenv("CB6_CAPTAIN_MIPS") != nullptr;
    if (!captain) {
        new_image.CopyImage(src_image);
    } else {
        const bool preserve = src_image.has_image_copy || True(src_image.flags & ImageFlagBits::GpuModified) ||
            src_image.usage.render_target || src_image.usage.depth_target ||
            src_image.usage.storage || src_image.usage.vo_surface || src_image.binding.is_target;
        const auto& scratch = buffer_cache.GetUtilityBuffer(MemoryUsage::DeviceLocal);
        const bool uploaded = False(new_image.flags & ImageFlagBits::Dirty) &&
            src_image.backing && new_image.backing &&
            src_image.backing->image.image_ci.format == src_image.info.pixel_format &&
            new_image.backing->image.image_ci.format == new_image.info.pixel_format;
        const auto path = Cb6Mip::Select(src_image.info, new_image.info, uploaded,
                                         preserve, scratch.SizeBytes());
        static thread_local unsigned logged{};
        if (++logged <= 384) {
            const char* label = path == Cb6Mip::Path::Upload ? "upload" :
                                path == Cb6Mip::Path::Staged ? "staged" : "direct";
            std::fprintf(stderr, "CB6_MIP path=%s levels=%u->%u gpu=%d format=%u uid=%llu->%llu\n",
                label, src_image.info.resources.levels, new_image.info.resources.levels,
                int(preserve), static_cast<unsigned>(new_image.info.pixel_format),
                static_cast<unsigned long long>(src_image.image_uid),
                static_cast<unsigned long long>(new_image.image_uid));
        }
        if (path == Cb6Mip::Path::Staged) {
            new_image.CopyImageWithBuffer(src_image, scratch.Handle(), 0, true);
        } else if (path == Cb6Mip::Path::Direct) {
            new_image.CopyImage(src_image);
        }
    }''')
patch(tc+'texture_cache.cpp',expansion)
with TemporaryDirectory() as d:
 binary=Path(d)/'mips'
 sp.run(['g++','-std=c++20',str(mips.with_suffix('.cpp')),'-o',str(binary)],check=True)
 sp.run([str(binary)],check=True)
