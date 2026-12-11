package com.bachatas4.android.runtime.process;

import android.view.Surface;

public final class NativeRuntimeBridge {
    public interface ExitListener {
        void onExit(int code);
    }

    private static volatile ExitListener exitListener;
    private static volatile boolean loaded = false;
    private static volatile String loadError = null;

    static {
        try {
            System.loadLibrary("c++_shared");
        } catch (Throwable ignored) {}
        try {
            System.loadLibrary("bachata_native_runtime");
            loaded = true;
        } catch (Throwable t) {
            loadError = t.getClass().getSimpleName() + ": " + t.getMessage();
        }
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static String getLoadError() {
        return loadError;
    }

    public static void setExitListener(ExitListener listener) {
        exitListener = listener;
    }

    public static void onNativeExit(int code) {
        ExitListener l = exitListener;
        if (l != null) {
            l.onExit(code);
        }
    }

    public static native int run(
        Surface surface,
        boolean catalogueMode,
        String[] argv,
        String[] envp,
        String workDir,
        int logFd
    );

    public static native void stop();
}
