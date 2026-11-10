package work.osmosis.mediaapp;

import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** Without the login: the photographs and the page go to the login, the home-screen files stay public. */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media",
        "spring.servlet.multipart.location=build"})
@AutoConfigureMockMvc
class LoginWallTest {

    @Autowired
    MockMvc mvc;

    @ParameterizedTest
    @ValueSource(strings = {"/", "/media.js", "/media.css", "/api/media", "/api/media/a/b.jpg", "/api/media/b.jpg",
            "/api/thumb/a/b.jpg", "/osmosis/me"})
    void everythingElseNeedsTheLogin(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", startsWith("https://auth.example.test/")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/manifest.json", "/icon-192.png", "/icon-512.png", "/icon-maskable-512.png",
            "/startup-light.png", "/startup-dark.png", "/favicon.svg", "/favicon.png", "/apple-touch-icon.png",
            "/brand.css", "/version"})
    void theHomeScreenFilesAndVersionStayPublic(String path) throws Exception {
        mvc.perform(get(path)).andExpect(status().isOk());
    }
}
