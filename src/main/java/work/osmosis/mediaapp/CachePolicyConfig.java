package work.osmosis.mediaapp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;
import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import org.springframework.boot.servlet.filter.OrderedFilter;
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
 * blanks to "Loading…" and every thumbnail is fetched again. Marking the document {@code private, no-cache}
 * instead keeps the freshness guarantee (the browser still asks the server before reusing it) while
 * allowing the tab to be restored as it was left.
 *
 * <p>The stylesheets and the script are asked for by the page with the release in their address
 * ({@code /media.js?v=v109}), and only those addresses may be kept, for a year: a new release changes the address,
 * so a phone can never run yesterday's script against today's page, and opening the app no longer fetches
 * ~96 KB it already has. Without the release in the address (an older page) they keep {@code no-store}:
 * anything storable with a static file extension picks up Cloudflare's four-hour browser cache on the way out.
 * They are kept {@code private}, by the phone only, never by Cloudflare: they sit behind the sign-in.
 * Everything else — the API, logout — keeps the {@code no-store} default, because a restored tab must not show a
 * listing or a photograph that has since been deleted (pictures asked for with their own version mark are
 * kept by the controller that serves them).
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

    /**
     * The page's own stylesheets and script, which it asks for with the release in the address, and its tab icon,
     * asked for the same way, so opening the app no longer fetches the icon again every time.
     */
    private static final Set<String> VERSIONED = Set.of("/media.js", "/media.css", "/brand.css", "/favicon.svg", "/hls.light.min.js");

    /** Kept by the phone for a year, as the address changes with every release. */
    static final String KEEP = "private, max-age=31536000, immutable";

    /** The page: checked with the server before every reuse, and only ever by the phone, never a shared cache. */
    static final String PAGE = "private, no-cache";

    /** Headers that decide storability, and which nothing downstream may change on these paths. */
    private static final Set<String> PINNED = Set.of("cache-control", "pragma", "expires");

    @Bean
    FilterRegistrationBean<CachePolicyFilter> cachePolicyFilter() {
        FilterRegistrationBean<CachePolicyFilter> reg =
                new FilterRegistrationBean<>(new CachePolicyFilter());
        reg.setOrder(OrderedFilter.REQUEST_WRAPPER_FILTER_MAX_ORDER - 110);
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
            String path = request.getRequestURI();
            String release = request.getParameter("v");
            boolean versioned = read && VERSIONED.contains(path) && release != null && !release.isBlank();
            if (!read || !(RESTORABLE.contains(path) || versioned)) {
                chain.doFilter(request, response);
                return;
            }
            response.setHeader(HttpHeaders.CACHE_CONTROL, versioned ? KEEP : PAGE);
            chain.doFilter(request, new PinnedCacheHeaders(response));
        }
    }

    /**
     * A response that has already decided how it may be cached and will not be talked out of it — except that
     * it only keeps that rule when the page or file is actually sent: the sign-in's redirect, a refusal or an error
     * goes back to {@code no-store}. Kept for a year, such an answer for {@code /media.js?v=v109} would stand in for
     * the script until the next release; and nothing said to a signed-out visitor is stored at all.
     */
    private static class PinnedCacheHeaders extends HttpServletResponseWrapper {
        PinnedCacheHeaders(HttpServletResponse response) {
            super(response);
        }

        private void unlessSent(int status) {
            if (status != SC_OK && status != SC_NOT_MODIFIED) {
                ((HttpServletResponse) getResponse()).setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            }
        }

        @Override
        public void setStatus(int sc) {
            unlessSent(sc);
            super.setStatus(sc);
        }

        @Override
        public void sendError(int sc) throws IOException {
            unlessSent(sc);
            super.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            unlessSent(sc);
            super.sendError(sc, msg);
        }

        @Override
        public void sendRedirect(String location) throws IOException {
            unlessSent(SC_FOUND);
            super.sendRedirect(location);
        }

        @Override
        public void sendRedirect(String location, int sc, boolean clearBuffer) throws IOException {
            unlessSent(sc);
            super.sendRedirect(location, sc, clearBuffer);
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
