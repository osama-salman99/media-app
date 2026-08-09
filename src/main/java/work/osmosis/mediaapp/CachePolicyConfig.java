package work.osmosis.mediaapp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.autoconfigure.security.SecurityProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Lets the browser keep this page in memory while the tab is in the background.
 *
 * <p>Spring Security stamps {@code Cache-Control: no-store} on every response, which is right for
 * an API but wrong for a page: a document marked {@code no-store} is barred from the browser's
 * back/forward cache, so switching away from the tab and back re-runs the whole page — the library
 * blanks to "Loading…" and every thumbnail is fetched again. Marking the document {@code no-cache}
 * instead keeps the freshness guarantee (the browser still asks the server before reusing it) while
 * allowing the tab to be restored as it was left.
 *
 * <p>Only the document is relaxed, and deliberately not the stylesheet or the script: eligibility
 * for that cache is decided by the document's own headers, and anything storable with a static file
 * extension picks up Cloudflare's four-hour browser cache on the way out — which is how a phone
 * ends up running yesterday's script against today's page. Everything else — the API, the media
 * files, logout — keeps the {@code no-store} default, because a restored tab must not show a
 * listing or a photograph that has since been deleted.
 *
 * <p>The filter sits <em>outside</em> Spring Security so that its header is already on the response
 * when Security comes to write its own, and it holds the header against later writes: Security's
 * cache headers are set once the rest of the chain has run, which is after any controller has had
 * its say.
 */
@Configuration
class CachePolicyConfig {

    /** The document, and nothing else. */
    private static final Set<String> RESTORABLE = Set.of("/");

    /** Headers that decide storability, and which nothing downstream may change on these paths. */
    private static final Set<String> PINNED = Set.of("cache-control", "pragma", "expires");

    @Bean
    FilterRegistrationBean<CachePolicyFilter> cachePolicyFilter() {
        FilterRegistrationBean<CachePolicyFilter> reg =
                new FilterRegistrationBean<>(new CachePolicyFilter());
        reg.setOrder(SecurityProperties.DEFAULT_FILTER_ORDER - 10);
        reg.addUrlPatterns("/*");
        return reg;
    }

    static class CachePolicyFilter extends OncePerRequestFilter {
        @Override
        protected void doFilterInternal(
                HttpServletRequest request, HttpServletResponse response, FilterChain chain)
                throws ServletException, IOException {
            boolean read = "GET".equals(request.getMethod())
                    || "HEAD".equals(request.getMethod());
            if (!read || !RESTORABLE.contains(request.getRequestURI())) {
                chain.doFilter(request, response);
                return;
            }
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-cache");
            chain.doFilter(request, new PinnedCacheHeaders(response));
        }
    }

    /** A response that has already decided how it may be cached and will not be talked out of it. */
    private static class PinnedCacheHeaders extends HttpServletResponseWrapper {
        PinnedCacheHeaders(HttpServletResponse response) {
            super(response);
        }

        private static boolean pinned(String name) {
            return name != null && PINNED.contains(name.toLowerCase(Locale.ROOT));
        }

        @Override
        public void setHeader(String name, String value) {
            if (!pinned(name)) {
                super.setHeader(name, value);
            }
        }

        @Override
        public void addHeader(String name, String value) {
            if (!pinned(name)) {
                super.addHeader(name, value);
            }
        }

        @Override
        public void setDateHeader(String name, long date) {
            if (!pinned(name)) {
                super.setDateHeader(name, date);
            }
        }

        @Override
        public void addDateHeader(String name, long date) {
            if (!pinned(name)) {
                super.addDateHeader(name, date);
            }
        }
    }
}
