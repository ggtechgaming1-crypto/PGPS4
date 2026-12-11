package com.bachatas4.android.runtime.device;

public final class AdrenoPerformanceBridge {
    private static volatile boolean loaded = false;

    static {
        try {
            System.loadLibrary("bachata_custom_vulkan");
            loaded = true;
        } catch (Throwable ignored) {}
    }

    public static native boolean nativeIsSupported();
    public static native void nativeSetTurbo(boolean enabled);

    public static String enableTurboSafe() {
        if (!loaded) return "libbachata_custom_vulkan not loaded";
        try {
            if (nativeIsSupported()) {
                nativeSetTurbo(true);
                return "Adreno Turbo ENABLED";
            }
            return "Adreno Turbo unsupported on this GPU";
        } catch (Throwable t) {
            return "Adreno Turbo error: " + t.getMessage();
        }
    }
}
