"""Linux host checks using the supplied PM4 decoder and extracted type definitions."""
from pathlib import Path
import subprocess, tempfile, sys
here=Path(sys.argv[1]).resolve()
s=(here/'src/video_core/amdgpu/liverpool.cpp').read_text()
helpers=s[s.index('struct RecentPm4Writes'):s.index('static std::span<const u32> NextPacket')]
cmd=(here/'src/video_core/amdgpu/pm4_cmds.h').read_text()
types=cmd[cmd.index('enum class PM4ShaderType'):cmd.index('union PM4Header')]+cmd[cmd.index('struct PM4CmdWaitRegMem'):cmd.index('struct PM4CmdWriteData')]
code="""#include <cassert>
#include <string_view>
#include <array>
#include <algorithm>
#include <cstdint>
#include <vector>
#include <span>
#include <cstdio>
#include <bit>
#include "common/bit_field.h"
#include "video_core/amdgpu/pm4_packet.h"
#include "video_core/amdgpu/pm4_opcodes.h"
#define UNREACHABLE() __builtin_trap()
using namespace AmdGpu;
using std::size_t;
"""+types+helpers+"""
int main(){
 auto& writes=recent_pm4_writes;
 assert(std::string_view(writes.Find(0x2889ff410))=="unseen");
 writes.Add(0x2889ff40c,8,"asc-release64");
 assert(std::string_view(writes.Find(0x2889ff410))=="asc-release64");
 assert(std::string_view(writes.Find(0x2889ff414))=="unseen");
 writes.Add(0x2889ff410,4,"gfx-write");
 assert(std::string_view(writes.Find(0x2889ff410))=="gfx-write");
 for (u32 i=0;i<128;i++)writes.Add(i*4,4,"test");
 assert(std::string_view(writes.Find(0x2889ff410))=="unseen");
 puts("PASS: bounded write history, overlap, order and eviction");
 for (u32 i=0;i<16384;i++){
    PM4Type3Header h{PM4ItOpcode::Nop,i};
    assert(h.NumWords()+1==Pm4PacketDwords(h.raw));
 }
 u32 label=0x57fff;
 const auto a=reinterpret_cast<uintptr_t>(&label);
 std::array<u32,7> raw={0xc0053c00,0x13,u32(a),u32(a>>32),2,0xffffffff,0};
 auto wait=std::bit_cast<PM4CmdWaitRegMem>(raw);
 assert(!wait.Test({}));
 label=2;assert(wait.Test({}));
 label=0x57fff; wait.mask=2; assert(wait.Test({}));
 u32 regs[8]={};
 u32 pair[]={Pm4Type1HeaderRaw(1,6),17,29};
 u32 scratch[8]={},prefix=0,used=0;
 assert(GatherAscPacket(std::span(pair).first(1),scratch,prefix,false,used).empty());
 auto both=GatherAscPacket(std::span(pair).subspan(1),scratch,prefix,false,used);
 assert(ConsumePm4Type1(both,regs).consumed && used==2 && regs[1]==17 && regs[6]==29);
 u32 seq[]={Pm4Type0HeaderRaw(4,2),42,13};
 assert(GatherAscPacket(std::span(seq).first(2),scratch,prefix,false,used).empty());
 both=GatherAscPacket(std::span(seq).subspan(2),scratch,prefix,false,used);
 assert(ConsumePm4Type0(both,regs).consumed && used==1 && regs[4]==42 && regs[5]==13);
 puts("PASS: 16384 type-3 counts, masked wait comparisons, real type-0/1 consumers");
 std::vector<u32> buf(16385);
 u32 saved=0,n=0;
 for (u32 t: {0u,1u,2u,3u}) {
  for (u32 size: {1u,2u,3u,7u,1024u,1025u,4097u,16385u}) {
   if ((t==2 && size!=1)||(t==1 && size!=3)||((t==0||t==3)&&size<2)) continue;
   std::vector<u32> data(size+1);
   data[0]=(t<<30) | ((t==2||t==1)?0x3fff0000u:((size-2)<<16));
   for(u32 j=1;j<size;j++)data[j]=j;
   data[size]=0x80000000;
   for (u32 chunk: {1u,2u,4u,777u,1024u,16386u}) {
    for(u32 pos=0;pos<size;){
     auto in=std::span(data).subspan(pos,std::min(chunk,size+1-pos));
     auto p=GatherAscPacket(in,buf,saved,false,n);
     assert(n && n<=in.size()); pos+=n;
     if(pos<size){assert(p.empty() && saved==pos);}
     else {assert(pos==size && !saved && p.size()==size && std::equal(p.begin(),p.end(),data.begin()));}
    }
   }
  }
 }
 u32 part[]={0xc0050000,123};
 assert(GatherAscPacket(part,buf,saved,false,n).empty() && n==2 && saved==2);
 assert(GatherAscPacket(part,buf,saved,true,n).empty() && !n && saved==2);
 u32 pad[]={0x80000000};
 assert(GatherAscPacket(pad,buf,saved,true,n).size()==1 && n==1 && saved==2);
 saved=0;
 assert(GatherAscPacket(part,std::span(buf).first(3),saved,false,n).empty() && !n && !saved);
 assert(!FitsWords(63,2,64) && FitsWords(63,1,64) && !FitsWords(SIZE_MAX,1,64));
 u32 hints[24]={}; hints[22]=0xc0001000; hints[23]=777;
 for(size_t i=0;i<24;i++)assert(ReadExtentHint(std::span(hints).first(i),20)==0);
 assert(ReadExtentHint(hints,20)==777 && !ReadExtentHint(hints,SIZE_MAX));
 hints[22]=0;assert(!ReadExtentHint(hints,20));
 puts("PASS: fragmented packets, ring consumption, nested IB isolation, bounds and extent hints");
}
"""
with tempfile.TemporaryDirectory() as d:
 binary=Path(d)/'test'
 subprocess.run(['g++','-I',str(here/'src'),'-std=c++20','-Wall','-Wextra','-Werror','-fsanitize=address,undefined','-fno-sanitize-recover=all','-no-pie','-x','c++','-','-o',str(binary)],input=code,text=True,check=True)
 subprocess.run([binary],check=True)
