package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;

/**
 * Signed-in people who are not the owner hold what the sign-in service (faked here) says: media:view browses
 * and opens files but cannot upload, rename or delete; a lights-only guest gets the "no access" page,
 * never the login.
 */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "MEDIA_DIR=build/test-media-guests", "spring.servlet.multipart.location=build"})
@AutoConfigureMockMvc
class GuestAccessTest {

    static final FakeAuthServer AUTH = FakeAuthServer.start()
            .grant("alice", "home-control:lights")
            .grant("viewer", "media:view");

    static final Path FILE = Path.of("build/test-media-guests/trip/photo.txt");

    @DynamicPropertySource
    static void lookup(DynamicPropertyRegistry registry) {
        registry.add("osmosis.auth.lookup-url", AUTH::url);
    }

    @BeforeAll
    static void aFileInTheLibrary() throws Exception {
        Files.createDirectories(FILE.getParent());
        Files.writeString(FILE, "a photo", StandardCharsets.UTF_8);
    }

    @AfterAll
    static void stop() {
        AUTH.close();
    }

    @Autowired
    MockMvc mvc;

    @ParameterizedTest
    @ValueSource(strings = {"/", "/media.js", "/api/media", "/api/media/trip/photo.txt", "/osmosis/me"})
    void aLightsGuestGetsTheNoAccessPage(String path) throws Exception {
        mvc.perform(get(path).cookie(TestCookies.alice()).accept(MediaType.TEXT_HTML))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(content().string(containsString("Ask the owner for access.")))
                .andExpect(content().string(containsString("Media")))
                .andExpect(content().string(containsString("https://auth.example.test/logout?next=")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/api/media", "/api/media/trip/photo.txt", "/api/thumb/trip/photo.txt", "/osmosis/me"})
    void aLightsGuestGetsNoAccessAsJson(String path) throws Exception {
        mvc.perform(get(path).cookie(TestCookies.alice()).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(header().doesNotExist("Location"))
                .andExpect(content().json("{\"error\":\"no access\"}", JsonCompareMode.STRICT));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/", "/media.js", "/media.css", "/api/media", "/api/media/trip/photo.txt",
            "/api/thumb/trip/photo.txt"})
    void aViewerBrowsesAndOpensFiles(String path) throws Exception {
        mvc.perform(get(path).cookie(TestCookies.guest("viewer"))).andExpect(status().isOk());
    }

    @Test
    void aViewerIsToldOnlyMediaPrivileges() throws Exception {
        mvc.perform(get("/osmosis/me").cookie(TestCookies.guest("viewer")))
                .andExpect(status().isOk())
                .andExpect(content().json("{\"user\":\"viewer\",\"owner\":false,\"privileges\":[\"media:view\"]}",
                        JsonCompareMode.STRICT));
    }

    @Test
    void aViewerCannotUploadRenameMoveOrDelete() throws Exception {
        Cookie viewer = TestCookies.guest("viewer");
        RequestBuilder[] changes = {
                put("/api/upload/0123456789abcdef0002").param("offset", "0").param("size", "2")
                        .header("X-File-Name", "guest.txt").header("X-Batch", "trip")
                        .contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .content("hi".getBytes(StandardCharsets.UTF_8)).cookie(viewer)
                        .header("Sec-Fetch-Site", "same-origin").accept(MediaType.APPLICATION_JSON),
                patch("/api/media/trip").contentType(MediaType.APPLICATION_JSON).content("{\"label\":\"renamed\"}")
                        .cookie(viewer).header("Sec-Fetch-Site", "same-origin").accept(MediaType.APPLICATION_JSON),
                delete("/api/media/trip/photo.txt").cookie(viewer)
                        .header("Sec-Fetch-Site", "same-origin").accept(MediaType.APPLICATION_JSON),
                delete("/api/media/group/trip").cookie(viewer)
                        .header("Sec-Fetch-Site", "same-origin").accept(MediaType.APPLICATION_JSON),
                post("/api/media/move").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"files\":[{\"slug\":\"trip\",\"name\":\"photo.txt\"}],\"label\":\"elsewhere\"}")
                        .cookie(viewer).header("Sec-Fetch-Site", "same-origin").accept(MediaType.APPLICATION_JSON),
                post("/api/trash/0123456789abcdef0123456789abcdef/restore").cookie(viewer)
                        .header("Sec-Fetch-Site", "same-origin").accept(MediaType.APPLICATION_JSON)};
        for (RequestBuilder change : changes) {
            mvc.perform(change)
                    .andExpect(status().isForbidden())
                    .andExpect(content().json("{\"error\":\"forbidden\"}", JsonCompareMode.STRICT));
        }
        assertThat(FILE).hasContent("a photo");
        assertThat(FILE.resolveSibling("guest.txt")).doesNotExist();
    }
}
