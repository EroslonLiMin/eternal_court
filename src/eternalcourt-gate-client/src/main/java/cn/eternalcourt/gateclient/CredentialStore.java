package cn.eternalcourt.gateclient;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.fabricmc.loader.api.FabricLoader;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;

/**
 * Locally encrypts and persists remembered credentials in config/eternalcourt_gate.dat
 * using AES-256-GCM keyed by machine/user fingerprint + application salt.
 */
public final class CredentialStore {
    private static final Gson GSON = new Gson();
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final Path STORE_PATH = FabricLoader.getInstance().getConfigDir().resolve("eternalcourt_gate.dat");

    public record SavedCredential(String password, String lastZoneId) {}

    public static Optional<SavedCredential> load(String serverKey, String username) {
        try {
            JsonObject root = readRoot();
            String entryKey = makeEntryKey(serverKey, username);
            if (!root.has(entryKey)) return Optional.empty();
            String blob = root.get(entryKey).getAsString();
            String json = decrypt(blob);
            JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
            String pwd = obj.has("password") ? obj.get("password").getAsString() : "";
            String zone = obj.has("lastZoneId") ? obj.get("lastZoneId").getAsString() : "";
            if (pwd.isEmpty()) return Optional.empty();
            return Optional.of(new SavedCredential(pwd, zone));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    public static void save(String serverKey, String username, String password, String zoneId) {
        try {
            JsonObject root = readRoot();
            JsonObject obj = new JsonObject();
            obj.addProperty("password", password);
            obj.addProperty("lastZoneId", zoneId == null ? "" : zoneId);
            root.addProperty(makeEntryKey(serverKey, username), encrypt(obj.toString()));
            writeRoot(root);
        } catch (Exception ignored) {
        }
    }

    public static void clear(String serverKey, String username) {
        try {
            JsonObject root = readRoot();
            String entryKey = makeEntryKey(serverKey, username);
            if (root.has(entryKey)) {
                root.remove(entryKey);
                writeRoot(root);
            }
        } catch (Exception ignored) {
        }
    }

    private static String makeEntryKey(String serverKey, String username) {
        return (serverKey == null ? "local" : serverKey.toLowerCase(Locale.ROOT)) + "|" + username.toLowerCase(Locale.ROOT);
    }

    private static JsonObject readRoot() {
        try {
            if (!Files.exists(STORE_PATH)) return new JsonObject();
            String content = Files.readString(STORE_PATH, StandardCharsets.UTF_8);
            return JsonParser.parseString(content).getAsJsonObject();
        } catch (Exception e) {
            return new JsonObject();
        }
    }

    private static void writeRoot(JsonObject root) throws Exception {
        Files.createDirectories(STORE_PATH.getParent());
        Files.writeString(STORE_PATH, GSON.toJson(root), StandardCharsets.UTF_8);
    }

    private static SecretKeySpec deriveKey() throws Exception {
        String fingerprint = System.getProperty("user.name", "u") + "|"
                + System.getProperty("os.name", "o") + "|"
                + System.getProperty("user.home", "h") + "|EternalCourtGate_v1_Salt_2026";
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(fingerprint.getBytes(StandardCharsets.UTF_8));
        return new SecretKeySpec(hash, "AES");
    }

    private static String encrypt(String plain) throws Exception {
        byte[] iv = new byte[12];
        RANDOM.nextBytes(iv);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, deriveKey(), new GCMParameterSpec(128, iv));
        byte[] enc = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
        byte[] combined = new byte[iv.length + enc.length];
        System.arraycopy(iv, 0, combined, 0, iv.length);
        System.arraycopy(enc, 0, combined, iv.length, enc.length);
        return Base64.getEncoder().encodeToString(combined);
    }

    private static String decrypt(String b64) throws Exception {
        byte[] combined = Base64.getDecoder().decode(b64);
        byte[] iv = new byte[12];
        byte[] enc = new byte[combined.length - 12];
        System.arraycopy(combined, 0, iv, 0, 12);
        System.arraycopy(combined, 12, enc, 0, enc.length);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, deriveKey(), new GCMParameterSpec(128, iv));
        return new String(cipher.doFinal(enc), StandardCharsets.UTF_8);
    }
}
