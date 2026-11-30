package cn.eternalcourt.gate;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.spec.MGF1ParameterSpec;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

public final class CryptoUtil {
    private static final String TRANSFORMATION = "RSA/ECB/OAEPPadding";
    private static final OAEPParameterSpec OAEP_SPEC = new OAEPParameterSpec(
            "SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT
    );
    private final SecureRandom random = new SecureRandom();
    private final AtomicReference<KeyPair> currentKeyPair = new AtomicReference<>();

    public CryptoUtil() {
        rotateKeyPair();
    }

    public void rotateKeyPair() {
        try {
            KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
            gen.initialize(2048, random);
            currentKeyPair.set(gen.generateKeyPair());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to initialize RSA-2048 keypair", e);
        }
    }

    public String getPublicKeyBase64() {
        return Base64.getEncoder().encodeToString(currentKeyPair.get().getPublic().getEncoded());
    }

    public String generateNonce() {
        byte[] buf = new byte[16];
        random.nextBytes(buf);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(buf);
    }

    public String decryptPayload(String base64CipherText) throws Exception {
        byte[] cipherBytes = Base64.getDecoder().decode(base64CipherText);
        Cipher cipher = Cipher.getInstance(TRANSFORMATION);
        cipher.init(Cipher.DECRYPT_MODE, currentKeyPair.get().getPrivate(), OAEP_SPEC);
        byte[] plain = cipher.doFinal(cipherBytes);
        return new String(plain, StandardCharsets.UTF_8);
    }
}
