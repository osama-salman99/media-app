package work.osmosis.mediaapp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Set;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Only this site's own page may upload or delete. The login cookie covers every *.example.test site
 * and /api/** carries no CSRF token, so without this a page on any sibling site could change the
 * media from the visitor's browser - and there is no backup to bring a deleted photo back. Browsers
 * mark the page's own fetches Sec-Fetch-Site: same-origin; tools that send no header still pass.
 * Same rule as vps-health's sameOriginOnly and session-controller's do_POST.
 */
@Component
public class SameOriginWrites extends OncePerRequestFilter {

    private static final Set<String> READS = Set.of("GET", "HEAD", "OPTIONS");

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String site = request.getHeader("Sec-Fetch-Site");
        if (!READS.contains(request.getMethod()) && site != null && !site.equals("same-origin")) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "cross-origin request refused");
            return;
        }
        chain.doFilter(request, response);
    }
}
