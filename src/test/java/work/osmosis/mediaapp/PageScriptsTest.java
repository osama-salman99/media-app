package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;

/** The page stands outside static/, so the rule for which scripts may run has to be told of it. Same settings as {@link PageCacheTest}. */
@SpringBootTest(properties = {"management.server.port=0",
        "MEDIA_DIR=build/test-media-cache",
        "spring.servlet.multipart.location=build/test-spool-cache"})
@AutoConfigureMockMvc
class PageScriptsTest extends WithSignInService {

    /** A comment, or a script with what stands in it. */
    private static final Pattern SCRIPT = Pattern.compile("<!--.*?-->|<script\\b([^>]*)>(.*?)</script>", Pattern.DOTALL);

    @Autowired
    MockMvc mvc;

    @Test
    void everyScriptInThePageMayRun() throws Exception {
        MockHttpServletResponse page = mvc.perform(get("/").cookie(TestCookies.owner()).accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk()).andReturn().getResponse();
        String rule = page.getHeader("Content-Security-Policy");
        int scripts = 0;
        for (Matcher m = SCRIPT.matcher(page.getContentAsString(StandardCharsets.UTF_8)); m.find(); ) {
            if (m.group(2) == null || m.group(2).isEmpty() || m.group(1).contains("src=")) continue;
            byte[] print = MessageDigest.getInstance("SHA-256").digest(m.group(2).getBytes(StandardCharsets.UTF_8));
            assertThat(rule).as(m.group(2)).contains("'sha256-" + Base64.getEncoder().encodeToString(print) + "'");
            scripts++;
        }
        assertThat(scripts).isPositive();
    }
}
