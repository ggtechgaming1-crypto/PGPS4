"""Run against a checkout after applying core.patch. No PS4 game is needed."""
from pathlib import Path
import os, sys, subprocess, tempfile
src=Path(sys.argv[1]).resolve()/'src'
pm=(src/'video_core/amdgpu/pm4_cmds.h').read_text()
drv=(src/'core/libraries/gnmdriver/gnmdriver.cpp').read_text()
stub=os.getenv("CB6_BASELINE")=="1"
fn=drv[drv.index(('int' if stub else 's32')+' PS4_SYSV_ABI sceGnmInsertSetColorMarker('):drv.index('s32 PS4_SYSV_ABI sceGnmInsertSetMarker(')]
code=r"""
#include <cstdio>
#include <algorithm>
#include <array>
#include <atomic>
#include <cassert>
#include <cstring>
#include <vector>
#include "common/types.h"
#include "common/bit_field.h"
#include "video_core/amdgpu/pm4_opcodes.h"
#include "video_core/amdgpu/pm4_packet.h"
using namespace AmdGpu;
constexpr int ORBIS_OK=0;
#define LOG_ERROR(...) ((void)0)
"""+pm[pm.index('enum class PM4ShaderType'):pm.index('// Write arguments')]+pm[pm.index('struct PM4CmdNop {'):pm.index('enum class SourceSelect')]+fn
if stub:
 code+=r"""
int main(){
    u32 payload[24]{};
    payload[2] = (1080u << 16) | 1920u;
    assert(sceGnmInsertSetColorMarker()==0);
    assert(Pm4PacketDwords(payload[0])==2 && !Pm4PacketFits(std::span(payload).subspan(2)));
    puts("Baseline stub returns success with no packet. Synthetic stale data decodes as 1082 words.");
}
"""
else:
 code+=r"""
int main(){
    u32 guard[4]={1,2,3,4};
    for(u32 n: {0u,1u,2u,16385u,~0u})assert(sceGnmInsertSetColorMarker(guard,n,"x",0)==-1);
    assert(sceGnmInsertSetColorMarker(nullptr,9,"x",0)==-1);
    assert(sceGnmInsertSetColorMarker(guard,3,nullptr,0)==-1);
    assert(guard[0]==1 && guard[1]==2 && guard[2]==3 && guard[3]==4);
    std::vector<u32> words(16386);
    for(u32 n=3;n<=16384;n++){
        std::fill_n(words.begin(),n+2,0xdeadbeefu);
        u32 *p=words.data()+1;
        p[2]=(1080u<<16)|1920u;
        p[n]=0xc0053c00u; // following wait header, must survive
        assert(sceGnmInsertSetColorMarker(p,n,"example",0xf0)==0);
        assert(p[-1]==0xdeadbeefu && p[n]==0xc0053c00u);
        assert(Pm4PacketFits({p,n}) && Pm4PacketDwords(p[0])==n);
        assert(p[0]==(0xc0001000u|((n-2)<<16)) && p[1]==PM4CmdNop::Cb6ColorMarker);
        assert(std::all_of(p+2,p+n,[](u32 x){return x==0;}));
    }
    puts("PASS: 16382 reservation sizes, stale payload cleared, next header preserved, invalid inputs rejected.");
}
"""
with tempfile.TemporaryDirectory() as d:
    binary=Path(d)/"test"
    subprocess.run(["g++","-I",str(src),"-O1","-std=c++20","-Wall","-Wextra","-Werror","-fsanitize=address,undefined","-fno-sanitize-recover=all","-no-pie","-x","c++","-","-o",str(binary)],input=code,text=True,check=True)
    subprocess.run([binary],check=True)
