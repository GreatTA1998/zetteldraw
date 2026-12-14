package com.zetteldraw.web;

import org.teavm.jso.JSBody;
import org.teavm.jso.typedarrays.Int8Array;

/** The browser's CSPRNG; TeaVM's Random is not one. */
public final class WebCrypto {
    private WebCrypto() {
    }

    @JSBody(params = "n", script = "return crypto.getRandomValues(new Int8Array(n));")
    public static native Int8Array randomBytes(int n);
}
