package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;

import eu.osmosis.auth.core.PublicEndpoint;
import eu.osmosis.auth.core.RequiresPrivilege;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

/**
 * Walks every handler the app registers: each says who may use it, and says what this table expects, so
 * a route cannot quietly become public or change privilege. A new endpoint must be added here.
 */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media",
        "spring.servlet.multipart.location=build"})
class EveryEndpointDeclaresAPrivilegeTest {

    static final Map<String, String> EXPECTED = Map.ofEntries(
            Map.entry("GET /", "media:*"),
            Map.entry("GET /api/media", "media:view"),
            Map.entry("GET /api/media/{slug}/{name}", "media:view"),
            Map.entry("GET /api/media/{name}", "media:view"),
            Map.entry("GET /api/media/group/{slug}/zip", "media:view"),
            Map.entry("GET /api/thumb/{slug}/{name}", "media:view"),
            Map.entry("GET /api/thumb/{name}", "media:view"),
            Map.entry("GET /api/stream/{key}/{name}", "media:view"),
            Map.entry("GET /api/stream/{key}/{level}/{name}", "media:view"),
            Map.entry("PUT /api/upload/{id}", "media:edit"),
            Map.entry("PATCH /api/media/{slug}", "media:edit"),
            Map.entry("POST /api/media/move", "media:edit"),
            Map.entry("GET /api/trash", "media:view"),
            Map.entry("POST /api/trash/{id}/restore", "media:edit"),
            Map.entry("DELETE /api/media/group/{slug}", "media:edit"),
            Map.entry("DELETE /api/media/{slug}/{name}", "media:edit"),
            Map.entry("DELETE /api/media/{name}", "media:edit"));

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    RequestMappingHandlerMapping mappings;

    @Test
    void everyHandlerCarriesAPrivilegeOrIsPublic() {
        Map<String, String> found = new TreeMap<>();
        List<String> undeclared = new ArrayList<>();
        mappings.getHandlerMethods().forEach((info, hm) -> {
            String type = hm.getBeanType().getName();
            // Spring's error page, version-core's /version (public) and auth-core's /osmosis/me
            // (any media privilege) are decided by the library itself.
            if (type.startsWith("org.springframework.") || type.equals("eu.osmosis.version.core.VersionController")
                    || type.equals("eu.osmosis.auth.core.OsmosisMeController")) return;
            String rule = declared(hm);
            for (String route : routes(info)) {
                if (rule == null) undeclared.add(route + " " + type + "#" + hm.getMethod().getName());
                else found.put(route, rule);
            }
        });
        assertThat(undeclared).as("handlers with neither @RequiresPrivilege nor @PublicEndpoint").isEmpty();
        assertThat(found).isEqualTo(new TreeMap<>(EXPECTED));
    }

    /** The method's own annotation, else its class's; {@code null} when there is none. */
    static String declared(HandlerMethod hm) {
        RequiresPrivilege m = hm.getMethodAnnotation(RequiresPrivilege.class);
        if (m != null) return String.join("|", m.value());
        if (hm.hasMethodAnnotation(PublicEndpoint.class)) return "public";
        RequiresPrivilege c = AnnotatedElementUtils.findMergedAnnotation(hm.getBeanType(), RequiresPrivilege.class);
        if (c != null) return String.join("|", c.value());
        if (AnnotatedElementUtils.hasAnnotation(hm.getBeanType(), PublicEndpoint.class)) return "public";
        return null;
    }

    static List<String> routes(RequestMappingInfo info) {
        List<String> out = new ArrayList<>();
        var methods = info.getMethodsCondition().getMethods();
        for (String path : info.getPatternValues()) {
            if (methods.isEmpty()) out.add("ANY " + path);
            for (var m : methods) out.add(m.name() + " " + path);
        }
        return out;
    }
}
