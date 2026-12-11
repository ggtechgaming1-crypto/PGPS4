package org.libsdl.app;

public class HIDDeviceManager {
    public native void HIDDeviceRegisterCallback();
    public native void HIDDeviceReleaseCallback();
    public native void HIDDeviceConnected(int a0, java.lang.String a1, int a2, int a3, java.lang.String a4, int a5, java.lang.String a6, java.lang.String a7, int a8, int a9, int a10, int a11, boolean a12);
    public native void HIDDeviceDisconnected(int a0);
    public native void HIDDeviceInputReport(int a0, byte[] a1);
    public native void HIDDeviceOpenPending(int a0);
    public native void HIDDeviceOpenResult(int a0, boolean a1);
    public native void HIDDeviceReportResponse(int a0, byte[] a1);
}
