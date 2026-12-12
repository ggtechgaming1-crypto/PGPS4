package org.libsdl.app;

public class SDLActivity {
    protected static android.content.Context mContext;
    public static void setContext(android.content.Context context) { mContext = context; }
    public static android.content.Context getContext() { return mContext; }
    public static native void nativeAddTouch(int a0, java.lang.String a1);
    public static native boolean nativeAllowRecreateActivity();
    public static native int nativeCheckSDLThreadCounter();
    public static native void nativeCleanupMainThread();
    public static native void nativeFocusChanged(boolean a0);
    public static native java.lang.String nativeGetHint(java.lang.String a0);
    public static native boolean nativeGetHintBoolean(java.lang.String a0, boolean a1);
    public static native java.lang.String nativeGetVersion();
    public static native void nativeInitMainThread();
    public static native void nativeLowMemory();
    public static native void nativePause();
    public static native void nativePermissionResult(int a0, boolean a1);
    public static native void nativeQuit();
    public static native void nativeResume();
    public static native int nativeRunMain(java.lang.String a0, java.lang.String a1, java.lang.Object a2);
    public static native void nativeSendQuit();
    public static native void nativeSetNaturalOrientation(int a0);
    public static native void nativeSetScreenResolution(int a0, int a1, int a2, int a3, float a4, float a5);
    public static native void nativeSetenv(java.lang.String a0, java.lang.String a1);
    public static native void nativeSetupJNI();
    public static native void onNativeAccel(float a0, float a1, float a2);
    public static native void onNativeClipboardChanged();
    public static native void onNativeDarkModeChanged(boolean a0);
    public static native void onNativeDropFile(java.lang.String a0);
    public static native void onNativeFileDialog(int a0, java.lang.String[] a1, int a2);
    public static native void onNativeInsetsChanged(int a0, int a1, int a2, int a3);
    public static native void onNativeKeyDown(int a0);
    public static native void onNativeKeyUp(int a0);
    public static native void onNativeKeyboardFocusLost();
    public static native void onNativeLocaleChanged();
    public static native void onNativeMouse(int a0, int a1, float a2, float a3, boolean a4);
    public static native void onNativePen(int a0, int a1, int a2, int a3, float a4, float a5, float a6);
    public static native void onNativePinchEnd();
    public static native void onNativePinchStart();
    public static native void onNativePinchUpdate(float a0);
    public static native void onNativeResize();
    public static native void onNativeRotationChanged(int a0);
    public static native void onNativeScreenKeyboardHidden();
    public static native void onNativeScreenKeyboardShown();
    public static native boolean onNativeSoftReturnKey();
    public static native void onNativeSurfaceChanged();
    public static native void onNativeSurfaceCreated();
    public static native void onNativeSurfaceDestroyed();
    public static native void onNativeTouch(int a0, int a1, int a2, float a3, float a4, float a5);
}
