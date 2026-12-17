package com.parswow.mobile.payload;

/**
 * Where the big files (Windows environment, Wine layer, graphics drivers ...) are downloaded from after the
 * slim APK is installed. They are GitHub Release assets of this repository, tag {@link #TAG}; the player never
 * sees the address.
 */
public final class PayloadConfig {
    private PayloadConfig() {}

    public static final String OWNER = "Arshiya051";
    public static final String REPO = "wehavephones";
    public static final String TAG = "payload";

    /**
     * Public key (X.509, Base64) that must have signed payload.json. Create the pair with
     * {@code python3 scripts/payload-keygen.py}: the public half goes here, the private half into the GitHub
     * secret PAYLOAD_SIGNING_KEY. A different key than the license key on purpose.
     */
    public static final String PUBLIC_KEY_B64 = "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEC9B96uXrvO+UAF1i0PL68k3rpsUayhx9s3Uhw3muHZERVbJe2H7roWkAPk2ZUiE9t/8xSLaARNsUujLA5fk7NA==";

    static String url(String fileName) {
        return "https://github.com/" + OWNER + "/" + REPO + "/releases/download/" + TAG + "/" + fileName;
    }
}
