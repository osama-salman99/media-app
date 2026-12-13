package work.osmosis.mediaapp;

import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The sign-in service cannot be reached (the lookup URL points at a port nothing answers on) and has never
 * vouched for these cookies: nobody is signed in, the owner's cookie included, because only the sign-in
 * service can tell a real cookie from a forged one. The home-screen files stay open. (A cookie it vouched
 * for before it went away keeps working for a while: auth-core's own tests cover that.)
 */
@SpringBootTest(properties = {"management.server.port=0", "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me",
        "MEDIA_DIR=build/test-media", "spring.servlet.multipart.location=build"})
@AutoConfigureMockMvc
class SignInServiceDownTest {

    @Autowired
    MockMvc mvc;

    @ParameterizedTest
    @ValueSource(strings = {"owner", "guest"})
    void aCookieNobodyVouchedForGoesToTheLogin(String who) throws Exception {
        Cookie cookie = who.equals("owner") ? TestCookies.owner() : TestCookies.guest("viewer-while-down");
        mvc.perform(get("/").cookie(cookie).accept(MediaType.TEXT_HTML))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", startsWith("https://auth.example.test/")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/manifest.json", "/favicon.svg", "/version"})
    void theHomeScreenFilesStayOpen(String path) throws Exception {
        mvc.perform(get(path).cookie(TestCookies.owner())).andExpect(status().isOk());
    }
}
