package com.razvan.humankey;

import android.content.SharedPreferences;
import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import android.util.Base64;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * The watch's signing key: ECDSA P-256 (SHA256withECDSA, DER signatures).
 *
 * Preferred: a key generated inside the Android Keystore. On the Pixel Watch it lives in secure
 * hardware (StrongBox if the watch has it, otherwise the TEE) and can't be copied out of the watch.
 * Fallback: a software key in the app's private storage, for watches whose Keystore is broken (the D41).
 * The key is self-tested once after generation; if that fails, the software key is used.
 */
final class KeyManager {

    private static final String ALIAS = "humankey";
    private static final String PRIV = "privKey";
    private static final String PUB = "pubKey";
    private static final String MODE = "keyMode";   // "keystore" or "software"

    private final SharedPreferences prefs;
    private PrivateKey privateKey;
    private String publicKeyB64;
    private String storage = "unknown";
    private String keystoreError;
    private boolean replaced;

    KeyManager(SharedPreferences prefs) throws GeneralSecurityException {
        this.prefs = prefs;
        load();
    }

    private void load() throws GeneralSecurityException {
        String mode = prefs.getString(MODE, null);
        if (mode == null && prefs.contains(PRIV)) mode = "software";   // installed by version 0.1

        if ("keystore".equals(mode)) {
            try {
                if (loadKeystore()) return;
            } catch (Exception e) {
                keystoreError = e.toString();
            }
            replaced = true;   // the stored key is gone: a new one is made and the watch must register again
            mode = null;
        }

        if (mode == null) {
            try {
                generateKeystore();
                if (loadKeystore() && selfTest()) {
                    prefs.edit().putString(MODE, "keystore").commit();
                    return;
                }
                keystoreError = "Keystore key failed its self-test";
            } catch (Exception e) {
                keystoreError = e.toString();
            }
            deleteKeystoreKey();
            prefs.edit().putString(MODE, "software").commit();
        }
        loadSoftware();
    }

    private void generateKeystore() throws GeneralSecurityException {
        if (Build.VERSION.SDK_INT >= 28) {
            try {
                generate(true);
                return;
            } catch (Exception noStrongBox) {
                // StrongBoxUnavailableException or similar: use the TEE instead
            }
        }
        generate(false);
    }

    private void generate(boolean strongBox) throws GeneralSecurityException {
        KeyGenParameterSpec.Builder b = new KeyGenParameterSpec.Builder(ALIAS,
                KeyProperties.PURPOSE_SIGN | KeyProperties.PURPOSE_VERIFY)
                .setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256);
        if (strongBox && Build.VERSION.SDK_INT >= 28) b.setIsStrongBoxBacked(true);
        KeyPairGenerator g = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore");
        g.initialize(b.build());
        g.generateKeyPair();
    }

    private boolean loadKeystore() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        Key k = ks.getKey(ALIAS, null);
        Certificate c = ks.getCertificate(ALIAS);
        if (!(k instanceof PrivateKey) || c == null) return false;
        privateKey = (PrivateKey) k;
        publicKeyB64 = b64(c.getPublicKey().getEncoded());   // X.509 SubjectPublicKeyInfo
        storage = describe(privateKey);
        return true;
    }

    @SuppressWarnings("deprecation")
    private static String describe(PrivateKey k) {
        try {
            KeyInfo i = KeyFactory.getInstance(k.getAlgorithm(), "AndroidKeyStore").getKeySpec(k, KeyInfo.class);
            if (Build.VERSION.SDK_INT >= 31) {
                switch (i.getSecurityLevel()) {
                    case KeyProperties.SECURITY_LEVEL_STRONGBOX: return "StrongBox secure chip";
                    case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT: return "secure hardware (TEE)";
                    case KeyProperties.SECURITY_LEVEL_SOFTWARE: return "Keystore (software)";
                    default: return "Keystore";
                }
            }
            return i.isInsideSecureHardware() ? "secure hardware" : "Keystore (software)";
        } catch (Exception e) {
            return "Keystore";
        }
    }

    private boolean selfTest() throws GeneralSecurityException {
        byte[] msg = "humankey self-test".getBytes(StandardCharsets.UTF_8);
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(privateKey);
        s.update(msg);
        byte[] sig = s.sign();
        PublicKey pub = KeyFactory.getInstance("EC")
                .generatePublic(new X509EncodedKeySpec(Base64.decode(publicKeyB64, Base64.NO_WRAP)));
        Signature v = Signature.getInstance("SHA256withECDSA");
        v.initVerify(pub);
        v.update(msg);
        return v.verify(sig);
    }

    private static void deleteKeystoreKey() {
        try {
            KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            ks.deleteEntry(ALIAS);
        } catch (Exception ignored) {
        }
    }

    private void loadSoftware() throws GeneralSecurityException {
        String priv = prefs.getString(PRIV, null);
        String pub = prefs.getString(PUB, null);
        if (priv == null || pub == null) {
            KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
            g.initialize(new ECGenParameterSpec("secp256r1"));
            KeyPair kp = g.generateKeyPair();
            priv = b64(kp.getPrivate().getEncoded());
            pub = b64(kp.getPublic().getEncoded());
            prefs.edit().putString(PRIV, priv).putString(PUB, pub).commit();
        }
        privateKey = KeyFactory.getInstance("EC")
                .generatePrivate(new PKCS8EncodedKeySpec(Base64.decode(priv, Base64.NO_WRAP)));
        publicKeyB64 = pub;
        storage = "app storage (software)";
    }

    /** Base64 of the DER-encoded public key, sent to the backend at registration. */
    String publicKey() {
        return publicKeyB64;
    }

    /** Where the private key lives, e.g. "secure hardware (TEE)". */
    String storage() {
        return storage;
    }

    /** Why the Keystore wasn't used, or null. */
    String keystoreError() {
        return keystoreError;
    }

    /** True if the registered key was lost and replaced, so the watch has to register again. */
    boolean replaced() {
        return replaced;
    }

    /** SHA256withECDSA over the exact UTF-8 bytes of the payload; returns a Base64 DER signature. */
    String sign(String payload) throws GeneralSecurityException {
        Signature s = Signature.getInstance("SHA256withECDSA");
        s.initSign(privateKey);
        s.update(payload.getBytes(StandardCharsets.UTF_8));
        return b64(s.sign());
    }

    /** Throws the key away and makes a new one (the watch then has to register again). */
    void reset() throws GeneralSecurityException {
        deleteKeystoreKey();
        prefs.edit().remove(PRIV).remove(PUB).remove(MODE).commit();
        keystoreError = null;
        replaced = false;
        load();
    }

    private static String b64(byte[] b) {
        return Base64.encodeToString(b, Base64.NO_WRAP);
    }
}
