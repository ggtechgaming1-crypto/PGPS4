#include <cassert>
#include <cstdio>
#include "runtime/vortek-protocol/bachata_vortek_protocol.h"
#include "platform/bachata/controller_snapshot.h"
int main() {
    static_assert(sizeof(BachataVortekHandshakeRequest)==80);
    static_assert(sizeof(BachataVortekHandshakeResponse)==12);
    auto input=Platform::Bachata::ParseControllerSnapshot("BACHATA/1 INPUT slot=0 seq=1 buttons=16384 lx=128 ly=128 rx=128 ry=128 l2=0 r2=0 touch=0 tx=0 ty=0\n");
    auto release=Platform::Bachata::ParseControllerSnapshot("BACHATA/1 INPUT slot=0 seq=2 buttons=0 lx=128 ly=128 rx=128 ry=128 l2=0 r2=0 touch=0 tx=0 ty=0\n");
    assert(input && release && input->buttons==0x4000 && release->buttons==0 && release->sequence==2);
    puts("PASS: X press and release parsed, 80/12 byte handshake structures verified");
}
