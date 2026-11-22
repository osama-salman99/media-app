package work.osmosis.mediaapp;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.WebRequest;

/**
 * Serves the one page this app has.
 *
 * <p>It is read from the classpath root rather than {@code static/} so its caching can be set
 * deliberately. The page carries a baked-in build version, so it must never be served from the
 * browser's cache without asking first — but it must still be storable, or the tab cannot be
 * restored from memory when you switch back to it. {@code no-cache} is exactly that pair: always
 * revalidate, but you may keep a copy. See {@link CachePolicyConfig}.
 */
@RestController
@RequiresPrivilege("media:*") // the page itself: anyone holding a media privilege
public class PageController {

    private final String page = read();

    private static String read() {
        try (InputStream in = new ClassPathResource("index.html").getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            throw new IllegalStateException("index.html missing from the jar", e);
        }
    }

    /**
     * When this copy started, to the second: the page changes only with a release, which always starts a new copy. The
     * date lets a reopen be answered "not modified" with no body; Cloudflare strips ETags but passes this date on.
     */
    private final long started = System.currentTimeMillis() / 1000 * 1000;

    @GetMapping(value = "/", produces = MediaType.TEXT_HTML_VALUE)
    public ResponseEntity<String> page(WebRequest request) {
        if (request.checkNotModified(started)) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).cacheControl(CacheControl.noCache()).lastModified(started).build();
        }
        return ResponseEntity.ok().cacheControl(CacheControl.noCache()).lastModified(started).body(page);
    }
}
