package org.libsdl.app;

public class SDLControllerManager {
    public static native void nativeAddHaptic(int a0, java.lang.String a1);
    public static native void nativeAddJoystick(int a0, java.lang.String a1, java.lang.String a2, int a3, int a4, int a5, int a6, int a7, int a8, boolean a9, boolean a10, boolean a11, boolean a12);
    public static native void nativeRemoveHaptic(int a0);
    public static native void nativeRemoveJoystick(int a0);
    public static native void nativeSetupJNI();
    public static native void onNativeHat(int a0, int a1, int a2, int a3);
    public static native void onNativeJoy(int a0, int a1, float a2);
    public static native void onNativeJoySensor(int a0, int a1, long a2, float a3, float a4, float a5);
    public static native boolean onNativePadDown(int a0, int a1, int a2);
    public static native boolean onNativePadUp(int a0, int a1, int a2);
}
