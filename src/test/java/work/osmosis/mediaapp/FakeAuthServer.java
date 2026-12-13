package work.osmosis.mediaapp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * A stand-in for the sign-in service's loopback {@code GET /api/me} (after auth-core's own test support):
 * it reads the user out of the forwarded {@code osmosis_sso} cookie and answers what the test set up for
 * that user. Anyone not set up gets the real service's 401. Started with a key ({@link #start(String)}) it
 * checks the signature the way the sign-in service does (v1 only on the owner's name "owner", v2 on anyone
 * else), refuses a forged or expired cookie with 401, and answers a real owner's cookie as the owner.
 */
final class FakeAuthServer implements AutoCloseable {

    private record Reply(int status, String body) {}

    static final String OWNER = "owner";

    /** One server for every test that only needs the owner signed in: see {@link WithSignInService}. */
    static final FakeAuthServer SHARED = start(TestCookies.KEY);

    private static final Reply NOBODY = new Reply(401, "{\"user\":null,\"role\":null,\"privileges\":[]}");

    private final HttpServer server;
    private final String key;
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();

    private FakeAuthServer(String key) throws IOException {
        this.key = key;
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.createContext("/api/me", this::answer);
        server.start();
    }

    /** Answers by the name in the cookie alone, signature unchecked. */
    static FakeAuthServer start() {
        return start(null);
    }

    /** Checks each cookie's signature with {@code key} first, as the sign-in service does. */
    static FakeAuthServer start(String key) {
        try {
            return new FakeAuthServer(key);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/me";
    }

    /** {@code user} is the owner. */
    FakeAuthServer owner(String user) {
        replies.put(user, new Reply(200, ownerBody(user)));
        return this;
    }

    /** {@code user} is a guest holding exactly {@code privileges}. */
    FakeAuthServer grant(String user, String... privileges) {
        StringBuilder list = new StringBuilder();
        for (String p : privileges) list.append(list.isEmpty() ? "" : ",").append('"').append(p).append('"');
        replies.put(user, new Reply(200, "{\"user\":\"" + user + "\",\"owner\":false,\"role\":\"guest\","
                + "\"privileges\":[" + list + "]}"));
        return this;
    }

    /** The sign-in service no longer accepts {@code user}'s cookie (signed out everywhere, or removed). */
    FakeAuthServer unauthorized(String user) {
        replies.put(user, NOBODY);
        return this;
    }

    int hits(String user) {
        AtomicInteger n = hits.get(user);
        return n == null ? 0 : n.get();
    }

    private static String ownerBody(String user) {
        return "{\"user\":\"" + user + "\",\"owner\":true,\"role\":\"osmosis\",\"privileges\":[\"*\"]}";
    }

    private void answer(HttpExchange ex) throws IOException {
        String value = valueIn(ex.getRequestHeaders().getFirst("Cookie"));
        String[] parts = partsOf(value);
        String user = parts == null ? null : parts[0];
        hits.computeIfAbsent(String.valueOf(user), u -> new AtomicInteger()).incrementAndGet();
        Reply r = user == null ? null : replies.get(user);
        if (key != null && !signedRight(value, parts)) r = null;
        else if (r == null && key != null && OWNER.equals(user)) r = new Reply(200, ownerBody(user));
        if (r == null) r = NOBODY;
        byte[] body = r.body().getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        try {
            ex.sendResponseHeaders(r.status(), body.length);
            ex.getResponseBody().write(body);
        } finally {
            ex.close();
        }
    }

    // The real check: re-mint the cookie from its name and expiry and compare (v1 for the owner, v2 for others).
    private boolean signedRight(String value, String[] parts) {
        if (parts == null) return false;
        try {
            long exp = Long.parseLong(parts[1]);
            if (exp <= Instant.now().getEpochSecond()) return false;
            String payload = parts[0] + ":" + exp;
            byte[] k = key.getBytes(StandardCharsets.UTF_8);
            byte[] signer = OWNER.equals(parts[0]) ? k : hmac(k, "osmosis-sso-users-v2");
            String raw = payload + ":" + HexFormat.of().formatHex(hmac(signer, payload));
            return Base64.getUrlEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8)).equals(value);
        } catch (RuntimeException e) {
            return false;
        }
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

    private static String valueIn(String cookieHeader) {
        if (cookieHeader == null) return null;
        for (String part : cookieHeader.split(";")) {
            String p = part.trim();
            if (p.startsWith("osmosis_sso=")) return p.substring("osmosis_sso=".length());
        }
        return null;
    }

    /** {user, exp, sig} out of a cookie value, or null when it does not parse. */
    private static String[] partsOf(String value) {
        if (value == null) return null;
        try {
            String raw = new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
            int sig = raw.lastIndexOf(':');
            int exp = raw.lastIndexOf(':', sig - 1);
            if (exp <= 0) return null;
            return new String[] {raw.substring(0, exp), raw.substring(exp + 1, sig), raw.substring(sig + 1)};
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
