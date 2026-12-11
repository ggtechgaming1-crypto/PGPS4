package org.libsdl.app;

public class SDLAudioManager {
    public static native void nativeAddAudioDevice(boolean a0, java.lang.String a1, int a2);
    public static native void nativeRemoveAudioDevice(boolean a0, int a1);
    public static native void nativeSetupJNI();
}
