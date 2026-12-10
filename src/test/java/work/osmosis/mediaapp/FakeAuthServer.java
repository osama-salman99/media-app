package work.osmosis.mediaapp;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A stand-in for the sign-in service's loopback {@code GET /api/me} (copied from auth-core's own test support):
 * it reads the user out of the forwarded {@code osmosis_sso} cookie without checking it and answers what
 * the test granted that user. Anyone not granted gets the real service's 401.
 */
final class FakeAuthServer implements AutoCloseable {

    private final HttpServer server;
    private final Map<String, String> replies = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();

    private FakeAuthServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/api/me", this::answer);
        server.start();
    }

    static FakeAuthServer start() {
        try {
            return new FakeAuthServer();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/me";
    }

    /** {@code user} is a guest holding exactly {@code privileges}. */
    FakeAuthServer grant(String user, String... privileges) {
        StringBuilder list = new StringBuilder();
        for (String p : privileges) list.append(list.isEmpty() ? "" : ",").append('"').append(p).append('"');
        replies.put(user, "{\"user\":\"" + user + "\",\"owner\":false,\"role\":\"guest\",\"privileges\":["
                + list + "]}");
        return this;
    }

    int hits(String user) {
        AtomicInteger n = hits.get(user);
        return n == null ? 0 : n.get();
    }

    private void answer(HttpExchange ex) throws IOException {
        String user = userIn(ex.getRequestHeaders().getFirst("Cookie"));
        hits.computeIfAbsent(String.valueOf(user), u -> new AtomicInteger()).incrementAndGet();
        String body = user == null ? null : replies.get(user);
        int status = body == null ? 401 : 200;
        if (body == null) body = "{\"user\":null,\"role\":null,\"privileges\":[]}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        ex.getResponseBody().write(bytes);
        ex.close();
    }

    private static String userIn(String cookieHeader) {
        if (cookieHeader == null) return null;
        for (String part : cookieHeader.split(";")) {
            String p = part.trim();
            if (!p.startsWith("osmosis_sso=")) continue;
            try {
                String raw = new String(Base64.getUrlDecoder().decode(p.substring("osmosis_sso=".length())),
                        StandardCharsets.UTF_8);
                int sig = raw.lastIndexOf(':');
                int exp = raw.lastIndexOf(':', sig - 1);
                return exp > 0 ? raw.substring(0, exp) : null;
            } catch (RuntimeException e) {
                return null;
            }
        }
        return null;
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
