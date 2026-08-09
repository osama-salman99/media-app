package work.osmosis.mediaapp;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Reports the build version this service is actually running, uncached, at {@code /version}. The
 * page badge bakes the same value in at build time, so a mismatch means the browser is showing a
 * stale cached build.
 *
 * <p>This used to arrive from crawler-core. media-app now depends on auth-core alone — which is
 * only the login wall — so it owns the endpoint, the same way home-app does. The endpoint stays
 * public via auth-core's baseline so it can be polled without a cookie.
 */
@RestController
public class VersionController {

    private final String version;

    public VersionController() {
        this.version = readVersion();
    }

    private static String readVersion() {
        try (InputStream in = new ClassPathResource("osmosis-version").getInputStream()) {
            String v = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
            return v.isEmpty() ? "dev" : v;
        } catch (Exception e) {
            return "dev";
        }
    }

    @GetMapping("/version")
    public ResponseEntity<Map<String, String>> version() {
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(Map.of("version", version));
    }
}
