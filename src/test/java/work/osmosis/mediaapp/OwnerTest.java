package work.osmosis.mediaapp;

import static org.hamcrest.Matchers.startsWith;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import eu.osmosis.auth.core.SsoCookie;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The owner's cookie (the contract's v1 vector), once the sign-in service says it is the owner's, opens
 * everything, uploads and deletes included. A cookie that only looks like the owner's (signed with another
 * key) is refused by the sign-in service and goes to the login, as does a guest it does not know.
 */
@SpringBootTest(properties = {"management.server.port=0", "MEDIA_DIR=build/test-media",
        "spring.servlet.multipart.location=build"})
@AutoConfigureMockMvc
class OwnerTest extends WithSignInService {

    @Autowired
    MockMvc mvc;

    @ParameterizedTest
    @ValueSource(strings = {"/", "/media.js", "/media.css", "/api/media"})
    void theOwnerGetsIn(String path) throws Exception {
        mvc.perform(get(path).cookie(TestCookies.owner())).andExpect(status().isOk());
    }

    @Test
    void theOwnerUploadsOpensAndDeletes() throws Exception {
        mvc.perform(put("/api/upload/0123456789abcdef0001").header("Sec-Fetch-Site", "same-origin").param("offset", "0").param("size", "5")
                        .header("X-File-Name", "owner.txt").header("X-Batch", "owner-files")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("hello".getBytes(StandardCharsets.UTF_8)).cookie(TestCookies.owner()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/media/owner-files/owner.txt").cookie(TestCookies.owner()))
                .andExpect(status().isOk()).andExpect(content().string("hello"));
        mvc.perform(delete("/api/media/owner-files/owner.txt").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
                .andExpect(status().isOk());
    }

    @Test
    void theOwnerHoldsEverything() throws Exception {
        mvc.perform(get("/osmosis/me").cookie(TestCookies.owner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.owner").value(true))
                .andExpect(jsonPath("$.privileges[0]").value("*"));
    }

    @Test
    void aCookieThatOnlyLooksLikeTheOwnersGoesToTheLogin() throws Exception {
        Cookie forged = new Cookie(SsoCookie.NAME, SsoCookie.mint("not-the-key", "owner", TestCookies.inAnHour()));
        mvc.perform(get("/api/media").cookie(forged))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", startsWith("https://auth.example.test/")));
    }

    @Test
    void aGuestTheSignInServiceDoesNotKnowGoesToTheLogin() throws Exception {
        mvc.perform(get("/api/media").cookie(TestCookies.guest("stranger")))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", startsWith("https://auth.example.test/")));
    }
}
