// Java opens this DSO first. The linker places the renderer and helper DSOs
// in one dependency group. The renderer and X11 are then registered with ART
// by their own System.loadLibrary calls. Do not inherit a helper's JNI_OnLoad.
#include <jni.h>

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)vm;
    (void)reserved;
    return JNI_VERSION_1_6;
}
