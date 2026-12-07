#include <FEXCore/Core/Context.h>

extern "C" void* pgps4_fex_link_probe() {
    return reinterpret_cast<void*>(&FEXCore::Context::Context::CreateNewContext);
}
