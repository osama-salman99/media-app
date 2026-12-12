package work.osmosis.mediaapp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Only this site's own page may upload or delete. The login cookie covers every site under the parent domain
 * and /api/** carries no CSRF token, so without this a page on any sibling site could change the
 * media from the visitor's browser - and there is no backup to bring a deleted photo back. Browsers
 * mark the page's own fetches Sec-Fetch-Site: same-origin. An older browser that leaves that header
 * out still names the page it came from in Origin, so a foreign Origin is refused too. Every browser
 * sends Origin on an upload or delete, so a change that carries neither header did not come from
 * this page and is refused as well; reading is never affected.
 */
@Component
public class SameOriginWrites extends OncePerRequestFilter {

    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String site = request.getHeader("Sec-Fetch-Site");
        boolean foreign = site != null ? !site.equals("same-origin")
                : request.getHeader("Origin") == null || foreignOrigin(request);
        if (!READS.contains(request.getMethod()) && foreign) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "cross-origin request refused");
            return;
        }
        chain.doFilter(request, response);
    }

    /** True when the request names a page on another host as its origin ("null" counts as foreign). */
    static boolean foreignOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        if (origin == null) return false;
        String host = request.getHeader("Host") != null ? request.getHeader("Host") : request.getServerName();
        try {
            String from = URI.create(origin.trim()).getHost();
            return from == null || host == null || !from.equalsIgnoreCase(host.replaceFirst(":\\d+$", ""));
        } catch (IllegalArgumentException e) {
            return true;
        }
    }
}
