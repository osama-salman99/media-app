package work.osmosis.mediaapp;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the one page this app has.
 *
 * <p>It is read from the classpath root rather than {@code static/} so it can be returned
 * {@code no-store}: the page carries a baked-in build version, and a browser that caches the
 * document would show a badge for a build that is no longer running. The stylesheet and script are
 * ordinary static resources — they may be cached, and the badge is what catches it when they are
 * stale.
 */
@RestController
public class PageController {

    private final String page = read();

    private static String read() {
        try (InputStream in = new ClassPathResource("index.html").getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("index.html missing from the jar", e);
        }
    }

    @GetMapping(value = "/", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> page() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(page);
    }
}
