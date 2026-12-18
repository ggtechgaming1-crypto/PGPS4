#include <array>
#include <algorithm>
#include <cassert>
#include <cstdio>
#include "test_mips.h"

struct Info {
    unsigned guest_address = 0x4000, guest_size = 0;
    struct { unsigned levels = 1, layers = 1; } resources;
    struct { bool is_depth{}, has_stencil{}, is_volume{}, is_block{}, is_pow2{}, is_tiled{}; } props;
    struct Shape {
        unsigned width=256, height=256, depth=1;
        bool operator==(const Shape&) const = default;
    } size;
    unsigned type=2, pixel_format=37, num_bits=32, pitch=256, array_mode=1,
             tile_mode=1, bank_swizzle=0, num_samples=1, alt_tile=0;
    struct Mip { unsigned size, pitch, height, offset; };
    std::array<Mip,16> mips_layout{};
};
Info chain(unsigned count) {
    Info info;
    info.resources.levels=count;
    for (unsigned n=0;n<count;++n) {
        unsigned side=std::max(1u,256u>>n);
        unsigned bytes=side*side*4;
        info.mips_layout[n]={bytes,side,side,info.guest_size};
        info.guest_size+=bytes;
    }
    return info;
}

int main(){
    using namespace Cb6Mip;
    for (unsigned n=1;n<=8;++n) {
        const Info a=chain(n);
        Info b=chain(n+1);
        const auto cap=a.guest_size;
        assert(Select(a,b,true,false,0)==Path::Upload);
        assert(Select(a,b,true,true,cap)==Path::Staged);
        assert(Select(a,b,true,true,cap-1)==Path::Direct);
        assert(Select(a,b,false,false,cap)==Path::Direct);
        assert(Select(a,a,true,false,cap)==Path::Direct);
        auto reject=[&](Info x) {
            for(bool gpu : {true,false}) assert(Select(a,x,true,gpu,cap)==Path::Direct);
        };
        auto c=b; c.guest_address++; reject(c);
        c=b; c.resources.layers++; reject(c);
        c=b; c.pixel_format++; reject(c);
        c=b; c.props.is_depth=true; reject(c);
        c=b; c.mips_layout[n-1].offset++; reject(c);
        c=b; c.mips_layout[n].size=0; reject(c);
        c=b; c.num_samples=4; reject(c);
        c=b; c.resources.levels=17; reject(c);
        c=b; c.tile_mode++; reject(c);
        c=b; c.guest_size--; reject(c);
        c=a; c.props.is_block=b.props.is_block=true;
        assert(Select(c,b,true,true,cap)==Path::Direct);
        assert(Select(c,b,true,false,cap)==Path::Upload);
    }
    puts("PASS 1..8 mip growth, guest upload, GPU preservation, layout and capacity checks");
}
