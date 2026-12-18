#pragma once
#include <cstdint>

namespace Cb6Mip {
enum class Path { Direct, Upload, Staged };

// Only a strict extension of the same guest mip chain is eligible.
// The fresh allocation has already received RefreshImage's full upload.
template<class Info>
Path Select(const Info& a, const Info& b, bool uploaded, bool preserve,
            std::uint64_t capacity) {
    if (!uploaded || !a.guest_address || a.guest_address != b.guest_address ||
        !a.guest_size || a.guest_size >= b.guest_size ||
        !a.resources.levels || a.resources.levels >= b.resources.levels ||
        b.resources.levels > b.mips_layout.size() || !a.resources.layers ||
        a.resources.layers != b.resources.layers || a.num_samples != 1 || b.num_samples != 1 ||
        a.props.is_depth || b.props.is_depth || a.props.has_stencil || b.props.has_stencil ||
        a.props.is_volume || b.props.is_volume || a.size.depth != 1 ||
        !a.size.width || !a.size.height || a.size != b.size ||
        a.type != b.type || a.pixel_format != b.pixel_format || a.num_bits != b.num_bits ||
        a.pitch != b.pitch || a.array_mode != b.array_mode || a.tile_mode != b.tile_mode ||
        a.alt_tile != b.alt_tile || a.bank_swizzle != b.bank_swizzle ||
        a.props.is_block != b.props.is_block || a.props.is_pow2 != b.props.is_pow2 ||
        a.props.is_tiled != b.props.is_tiled) {
        return Path::Direct;
    }
    std::uint64_t end = 0;
    for (unsigned i = 0; i < b.resources.levels; ++i) {
        const auto& m = b.mips_layout[i];
        if (!m.size || m.offset != end || !m.pitch || !m.height) return Path::Direct;
        end += m.size;
        if (end > b.guest_size) return Path::Direct;
        if (i >= a.resources.levels) continue;
        const auto& src = a.mips_layout[i];
        if (src.offset != m.offset || src.size != m.size || src.pitch != m.pitch ||
            src.height != m.height || end > a.guest_size) return Path::Direct;
        if (i + 1 == a.resources.levels && end != a.guest_size) return Path::Direct;
        if (!preserve) continue;
        // Allow only ordinary color texels. A compressed format may be emulated
        // with a different host layout. Leave that transfer on the existing path.
        if (a.props.is_block || end > capacity || m.offset % 4 ||
            (a.num_bits != 8 && a.num_bits != 16 && a.num_bits != 32 &&
             a.num_bits != 64 && a.num_bits != 128) || m.offset % (a.num_bits / 8))
            return Path::Direct;
        const std::uint64_t w = (a.size.width >> i) ? (a.size.width >> i) : 1;
        const std::uint64_t h = (a.size.height >> i) ? (a.size.height >> i) : 1;
        if (w * h > m.size / (a.num_bits / 8) / a.resources.layers)
            return Path::Direct;
    }
    if (end != b.guest_size) return Path::Direct;
    return preserve ? Path::Staged : Path::Upload;
}
}
