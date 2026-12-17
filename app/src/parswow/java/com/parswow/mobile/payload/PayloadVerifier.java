package com.parswow.mobile.payload;

import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

/** Checks that payload.json was signed with the Pars-WoW payload key (ECDSA P-256, SHA-256, DER, Base64). */
final class PayloadVerifier {
    private PayloadVerifier() {}

    static boolean verify(String publicKeyB64, byte[] manifest, String signatureB64) {
        try {
            if (publicKeyB64 == null || publicKeyB64.trim().isEmpty()) return false;
            PublicKey key = KeyFactory.getInstance("EC").generatePublic(
                    new X509EncodedKeySpec(Base64.getMimeDecoder().decode(publicKeyB64.trim())));
            Signature signature = Signature.getInstance("SHA256withECDSA");
            signature.initVerify(key);
            signature.update(manifest);
            return signature.verify(Base64.getMimeDecoder().decode(signatureB64.trim()));
        }
        catch (Exception e) {
            return false;
        }
    }
}
