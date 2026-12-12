package work.osmosis.mediaapp;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.assertj.core.api.Assertions.assertThat;

import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/** With the login, only the media page itself may upload or delete; another site's page may not. */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media",
        "spring.servlet.multipart.location=build"})
@AutoConfigureMockMvc
class SameOriginWritesTest {

    @Autowired
    MockMvc mvc;

    final Cookie signedIn = new Cookie(SsoCookie.NAME,
            SsoCookie.mint(TestCookies.KEY, "owner", System.currentTimeMillis() / 1000 + 3600));

    MockHttpServletRequestBuilder upload() {
        return put("/api/upload/0123456789abcdef0003").cookie(signedIn);
    }

    MockHttpServletRequestBuilder remove() {
        return delete("/api/media/ac3a-none/x.jpg").cookie(signedIn);
    }

    @ParameterizedTest
    @ValueSource(strings = {"cross-site", "same-site", "none"})
    void anotherSitesPageCannotUploadOrDelete(String site) throws Exception {
        mvc.perform(upload().header("Sec-Fetch-Site", site)).andExpect(status().isForbidden());
        mvc.perform(remove().header("Sec-Fetch-Site", site)).andExpect(status().isForbidden());
    }

    @ParameterizedTest
    @ValueSource(strings = {"same-origin"})
    void theMediaPageItselfStillReachesTheApp(String site) throws Exception {
        MockHttpServletRequestBuilder up = upload().header("Sec-Fetch-Site", site),
                rm = remove().header("Sec-Fetch-Site", site);
        assertThat(mvc.perform(up).andReturn().getResponse().getStatus()).isNotIn(401, 403);
        assertThat(mvc.perform(rm).andReturn().getResponse().getStatus()).isNotIn(401, 403);
    }

    @Test
    void aChangeThatNamesNoPageAtAllIsRefused() throws Exception {
        mvc.perform(upload()).andExpect(status().isForbidden());
        mvc.perform(remove()).andExpect(status().isForbidden());
    }

    @Test
    void readingWithoutEitherHeaderStillWorks() throws Exception {
        mvc.perform(get("/api/media").cookie(signedIn)).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"cross-site", "same-site"})
    void readingIsNotAffected(String site) throws Exception {
        mvc.perform(get("/api/media").cookie(signedIn).header("Sec-Fetch-Site", site)).andExpect(status().isOk());
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://evil.example", "null", "https://localhost.evil.example"})
    void anOlderBrowserWithoutTheHeaderIsJudgedByItsOrigin(String origin) throws Exception {
        mvc.perform(upload().header("Origin", origin)).andExpect(status().isForbidden());
        mvc.perform(remove().header("Origin", origin)).andExpect(status().isForbidden());
    }

    @Test
    void anOlderBrowserOnTheMediaPageItselfStillPasses() throws Exception {
        assertThat(mvc.perform(upload().header("Origin", "http://localhost")).andReturn().getResponse().getStatus())
                .isNotIn(401, 403);
    }
}
