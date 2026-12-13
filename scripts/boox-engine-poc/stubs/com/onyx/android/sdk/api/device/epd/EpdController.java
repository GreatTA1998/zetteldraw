package com.onyx.android.sdk.api.device.epd;

/** PoC stub. widthsFor catches LinkageError; throwing keeps the device-absent path. */
public final class EpdController {
    private EpdController() {}

    public static float getMaxTouchPressure() {
        throw new UnsatisfiedLinkError("no Boox pressure device in this PoC");
    }
}
