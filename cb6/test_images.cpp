#include <cassert>
#include <cstdio>
#include <cstdlib>
#include <functional>
#include <limits>
#include <queue>
#include <unordered_set>
#include "common/slot_vector.h"

struct Tracked {
    static inline int alive{};
    int data;
    explicit Tracked(int n) : data(n) { ++alive; }
    Tracked(Tracked&& t) noexcept : Tracked(t.data) {}
    ~Tracked() { --alive; }
};

template<bool stable>
void check_storage() {
    Common::SlotVector<Tracked, stable> v;
    const auto first = v.insert(123);
    for (int i = 1; i <= 4096; ++i) {
        const auto old = reinterpret_cast<uintptr_t>(&v[first]);
        v.insert(i);
        if (i == 2048 || i == 4096) {
            assert((old == reinterpret_cast<uintptr_t>(&v[first])) == stable);
            assert(v[first].data == 123 && Tracked::alive == i + 1);
        }
    }
    v.erase(first);
    assert(!v.is_allocated(first));
    auto next = v.insert(88);
    assert(first == next && v[next].data == 88 && v.size() == 4097);
}

using ImageId = unsigned;
using ImageViewId = unsigned;
enum ImageFlagBits { Registered = 1 };
bool True(int flag) { return flag != 0; }
struct Backing { std::vector<unsigned> image_view_ids{9}; };
struct Image {
    u64 image_uid = 41;
    unsigned flags{};
    u64 last_barrier_tick = 11;
    std::vector<Backing> backing_images{Backing{}};
};
struct Scheduler {
    std::queue<std::function<void()>> ops;
    u64 done = 10;
    void DeferOperation(std::function<void()> f) { ops.push(std::move(f)); }
    Scheduler* GetMasterSemaphore() { return this; }
    u64 KnownGpuTick() { return done; }
    void advance() {
        assert(ops.size() == 1);
        ops.front()();
        ops.pop();
    }
};
struct TextureCache {
    Scheduler scheduler;
    Common::SlotVector<Image, true> slot_images;
    std::unordered_set<unsigned> slot_image_views{9}, download_images;
    void RetireImage(ImageId, u64);
};
#include "retire.inc"

int main() {
    check_storage<false>();
    assert(Tracked::alive == 0);
    check_storage<true>();
    assert(Tracked::alive == 0);
    TextureCache c;
    const auto id = c.slot_images.insert().index;
    auto& q = c.scheduler;
    c.RetireImage(id, 41);
    q.advance();
    assert(c.slot_images.is_allocated(id) && c.slot_image_views.contains(9));
    q.done = 11;
    c.download_images.insert(id);
    q.advance();
    assert(c.slot_images.is_allocated(id));
    c.download_images.clear();
    q.advance();
    assert(q.ops.empty() && !c.slot_images.is_allocated(id) && c.slot_image_views.empty());
    c.RetireImage(id, 41);
    q.advance();
    assert(c.slot_images.insert().index == id);
    c.slot_images[id].image_uid = 42;
    c.RetireImage(id, 41);
    q.advance();
    assert(c.slot_images.is_allocated(id));
    c.slot_images[id].flags = Registered;
    c.RetireImage(id, 42);
    q.advance();
    assert(c.slot_images.is_allocated(id) && q.ops.empty());
    puts("PASS growth at 2049/4097, destruction, reuse, late tick, readback and registration");
}
