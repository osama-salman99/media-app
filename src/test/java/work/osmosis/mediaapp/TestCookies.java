package work.osmosis.mediaapp;

import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Login cookies from the contract's own recipe and test vectors, not from the library under test.
 * v1 (owner): {@code sig = HMAC(key, "user:exp")}. v2 (everyone else):
 * {@code sig = HMAC(HMAC(key, "osmosis-sso-users-v2"), "user:exp")}. Either way the cookie is
 * {@code base64url_padded("user:exp:sig")} with the signature in lower-case hex.
 */
final class TestCookies {

    /** The contract's test key; the two vectors below are signed with it. */
    static final String KEY = "test-signing-key-0123456789";
    /** Contract vector: the owner {@code owner}, v1, expiring 2100-01-01. */
    static final String OWNER_V1 =
            "b3duZXI6NDEwMjQ0NDgwMDo0N2RlODcxNDA1MmFlN2VmMzgxMWQ1M2YwMWQ1ZmRmMWMyNGE1ZDc0MThjZjBmYmEzYWFjMTMyNjg5NjFjNzNh";
    /** Contract vector: the user {@code alice}, v2, expiring 2100-01-01. */
    static final String ALICE_V2 =
            "YWxpY2U6NDEwMjQ0NDgwMDoyOGY1NWQxMWYwODFlNmIzMGMzM2M1YzUwNDZlMjQ3NmRhNmE2MGQ3MGMyMTY5NjEwNzljYzgwOTU2MTc2NjU1";

    private TestCookies() {}

    static Cookie owner() {
        return new Cookie("osmosis_sso", OWNER_V1);
    }

    static Cookie alice() {
        return new Cookie("osmosis_sso", ALICE_V2);
    }

    static long inAnHour() {
        return Instant.now().getEpochSecond() + 3600;
    }

    /** A v2 cookie for {@code user}, valid for an hour. */
    static Cookie guest(String user) {
        long exp = inAnHour();
        byte[] k2 = hmac(KEY.getBytes(StandardCharsets.UTF_8), "osmosis-sso-users-v2");
        String raw = user + ":" + exp + ":" + HexFormat.of().formatHex(hmac(k2, user + ":" + exp));
        return new Cookie("osmosis_sso", Base64.getUrlEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] hmac(byte[] key, String message) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(message.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
