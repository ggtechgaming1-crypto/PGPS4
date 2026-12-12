package org.libsdl.app;

import android.content.Context;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Process;
import android.util.Log;

public class SDLAudioManager {
    private static final String TAG = "SDLAudio";
    protected static Context mContext;
    private static AudioDeviceCallback mAudioDeviceCallback;

    public static void setContext(Context context) {
        mContext = context;
    }

    public static void release(Context context) {
        unregisterAudioDeviceCallback();
        mContext = null;
    }

    public static void initialize() {
        if (Build.VERSION.SDK_INT >= 24 && mAudioDeviceCallback == null) {
            mAudioDeviceCallback = new AudioDeviceCallback() {
                @Override
                public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                    if (addedDevices == null) return;
                    for (AudioDeviceInfo d : addedDevices) {
                        try {
                            String name = d.getProductName() != null ? d.getProductName().toString() : "Android Audio";
                            nativeAddAudioDevice(d.isSource(), name, d.getId());
                        } catch (Throwable ignored) {}
                    }
                }

                @Override
                public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                    if (removedDevices == null) return;
                    for (AudioDeviceInfo d : removedDevices) {
                        try {
                            nativeRemoveAudioDevice(d.isSource(), d.getId());
                        } catch (Throwable ignored) {}
                    }
                }
            };
        }
    }

    private static AudioDeviceInfo getAudioDeviceInfo(int deviceId, int flags) {
        if (mContext == null) return null;
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return null;
            AudioDeviceInfo[] devices = am.getDevices(flags);
            for (AudioDeviceInfo d : devices) {
                if (d.getId() == deviceId) return d;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static AudioDeviceInfo getPlaybackAudioDeviceInfo(int deviceId) {
        return getAudioDeviceInfo(deviceId, AudioManager.GET_DEVICES_OUTPUTS);
    }

    public static AudioDeviceInfo getInputAudioDeviceInfo(int deviceId) {
        return getAudioDeviceInfo(deviceId, AudioManager.GET_DEVICES_INPUTS);
    }

    public static void registerAudioDeviceCallback() {
        if (mContext == null) return;
        initialize();
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            AudioDeviceInfo[] outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            for (AudioDeviceInfo d : outputs) {
                try {
                    String name = d.getProductName() != null ? d.getProductName().toString() : "Android Output";
                    nativeAddAudioDevice(false, name, d.getId());
                } catch (Throwable ignored) {}
            }
            AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            for (AudioDeviceInfo d : inputs) {
                try {
                    String name = d.getProductName() != null ? d.getProductName().toString() : "Android Input";
                    nativeAddAudioDevice(true, name, d.getId());
                } catch (Throwable ignored) {}
            }
            if (mAudioDeviceCallback != null) {
                am.registerAudioDeviceCallback(mAudioDeviceCallback, null);
            }
        } catch (Throwable t) {
            Log.w(TAG, "registerAudioDeviceCallback failed: " + t.getMessage());
        }
    }

    public static void unregisterAudioDeviceCallback() {
        if (mContext == null || mAudioDeviceCallback == null) return;
        try {
            AudioManager am = (AudioManager) mContext.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.unregisterAudioDeviceCallback(mAudioDeviceCallback);
            }
        } catch (Throwable ignored) {}
    }

    public static void audioSetThreadPriority(boolean recording, int deviceId) {
        try {
            Thread.currentThread().setName((recording ? "SDLAudioC" : "SDLAudioP") + deviceId);
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {}
    }

    public static native void nativeAddAudioDevice(boolean isRecording, String name, int deviceId);
    public static native void nativeRemoveAudioDevice(boolean isRecording, int deviceId);
    public static native void nativeSetupJNI();
}
