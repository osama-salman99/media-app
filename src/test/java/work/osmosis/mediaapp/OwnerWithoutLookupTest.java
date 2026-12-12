package work.osmosis.mediaapp;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
 * The owner's cookie (the contract's v1 vector) opens everything, uploads and deletes included, with
 * the sign-in service unreachable: the lookup URL points at a port nothing answers on. A guest, who does need
 * the lookup, then holds nothing.
 */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media",
        "spring.servlet.multipart.location=build"})
@AutoConfigureMockMvc
class OwnerWithoutLookupTest {

    @Autowired
    MockMvc mvc;

    @ParameterizedTest
    @ValueSource(strings = {"/", "/media.js", "/media.css", "/api/media"})
    void theOwnerGetsInWithTheLookupDown(String path) throws Exception {
        mvc.perform(get(path).cookie(TestCookies.owner())).andExpect(status().isOk());
    }

    @Test
    void theOwnerUploadsOpensAndDeletesWithTheLookupDown() throws Exception {
        mvc.perform(put("/api/upload/0123456789abcdef0001").header("Sec-Fetch-Site", "same-origin").param("offset", "0").param("size", "5")
                        .header("X-File-Name", "owner.txt").header("X-Batch", "owner-lookup-down")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("hello".getBytes(StandardCharsets.UTF_8)).cookie(TestCookies.owner()))
                .andExpect(status().isOk());
        mvc.perform(get("/api/media/owner-lookup-down/owner.txt").cookie(TestCookies.owner()))
                .andExpect(status().isOk()).andExpect(content().string("hello"));
        mvc.perform(delete("/api/media/owner-lookup-down/owner.txt").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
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
    void aGuestHoldsNothingWhileTheLookupIsDown() throws Exception {
        mvc.perform(get("/api/media").cookie(TestCookies.guest("viewer-while-down")).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(content().string(containsString("no access")));
    }
}
