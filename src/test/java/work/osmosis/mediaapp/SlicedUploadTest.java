package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Files arrive in slices so no request passes Cloudflare's 100 MB cap: each slice must start where
 * the held part ends, the last one moves the file into its batch, and nothing is ever overwritten.
 */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media-sliced",
        "spring.servlet.multipart.location=build/test-spool-sliced"})
@AutoConfigureMockMvc
class SlicedUploadTest {

    static final Path LIB = Path.of("build/test-media-sliced");

    @Autowired
    MockMvc mvc;

    @AfterAll
    static void cleanUp() throws Exception {
        org.springframework.util.FileSystemUtils.deleteRecursively(LIB);
        org.springframework.util.FileSystemUtils.deleteRecursively(Path.of("build/test-spool-sliced"));
    }

    MockHttpServletRequestBuilder slice(String id, long offset, long size, String body, String name, String batch) {
        MockHttpServletRequestBuilder b = put("/api/upload/" + id).header("Sec-Fetch-Site", "same-origin").param("offset", String.valueOf(offset))
                .param("size", String.valueOf(size)).header("X-File-Name", name)
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content(body.getBytes(StandardCharsets.UTF_8)).cookie(TestCookies.owner());
        return batch == null ? b : b.header("X-Batch", batch);
    }

    @Test
    void threeSlicesMakeOneFileInItsBatch() throws Exception {
        String id = "aaaaaaaaaaaaaaaa0001";
        mvc.perform(slice(id, 0, 9, "abc", "IMG_1.jpg", "Caf%C3%A9%20visit"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.received").value(3));
        mvc.perform(slice(id, 3, 9, "def", "IMG_1.jpg", "Caf%C3%A9%20visit"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.received").value(6));
        mvc.perform(slice(id, 6, 9, "ghi", "IMG_1.jpg", "Caf%C3%A9%20visit"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.done").value(true))
                .andExpect(jsonPath("$.name").value("IMG_1.jpg"))
                .andExpect(jsonPath("$.label").value("Café visit"));
        assertThat(LIB.resolve("caf-visit/IMG_1.jpg")).hasContent("abcdefghi");
        assertThat(LIB.resolve("caf-visit/.label")).hasContent("Café visit");
    }

    @Test
    void aSliceThatDoesNotStartWhereThePartEndsIsToldWhereToCarryOn() throws Exception {
        String id = "aaaaaaaaaaaaaaaa0002";
        mvc.perform(slice(id, 0, 6, "abc", "a.txt", "resume")).andExpect(status().isOk());
        // The answer to the first slice was lost, so the page sends it again.
        mvc.perform(slice(id, 0, 6, "abc", "a.txt", "resume"))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.received").value(3));
        mvc.perform(slice(id, 3, 6, "def", "a.txt", "resume")).andExpect(jsonPath("$.done").value(true));
        assertThat(LIB.resolve("resume/a.txt")).hasContent("abcdef");
    }

    @Test
    void aSecondFileWithTheSameNameLandsBesideTheFirst() throws Exception {
        mvc.perform(slice("aaaaaaaaaaaaaaaa0003", 0, 3, "one", "same.txt", "twice")).andExpect(status().isOk());
        mvc.perform(slice("aaaaaaaaaaaaaaaa0004", 0, 3, "two", "same.txt", "twice"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.name").value(org.hamcrest.Matchers.not("same.txt")));
        assertThat(LIB.resolve("twice/same.txt")).hasContent("one");
        try (var files = Files.list(LIB.resolve("twice"))) {
            assertThat(files.filter(p -> !p.getFileName().toString().startsWith(".")).count()).isEqualTo(2);
        }
    }

    @Test
    void anEmptyFileNeedsOneEmptySlice() throws Exception {
        mvc.perform(slice("aaaaaaaaaaaaaaaa0005", 0, 0, "", "empty.txt", null))
                .andExpect(jsonPath("$.done").value(true)).andExpect(jsonPath("$.slug").value("unlabelled"));
        assertThat(LIB.resolve("unlabelled/empty.txt")).exists();
    }

    @Test
    void aBatchWithNoNameIsCalledUnlabelledWithACapital() throws Exception {
        mvc.perform(slice("aaaaaaaaaaaaaaaa0009", 0, 1, "x", "noname.txt", null)).andExpect(jsonPath("$.done").value(true));
        mvc.perform(get("/api/media").cookie(TestCookies.owner()))
                .andExpect(jsonPath("$.groups[?(@.slug=='unlabelled')].label").value(org.hamcrest.Matchers.contains("Unlabelled")));
    }

    @Test
    void aPathInTheNameStaysInsideTheBatch() throws Exception {
        mvc.perform(slice("aaaaaaaaaaaaaaaa0006", 0, 1, "x", "..%2F..%2Fescape.txt", "safe"))
                .andExpect(jsonPath("$.name").value("escape.txt"));
        assertThat(LIB.resolve("safe/escape.txt")).exists();
        assertThat(Path.of("build/escape.txt")).doesNotExist();
    }

    @Test
    void badIdsAndOverlongSlicesAreRefused() throws Exception {
        mvc.perform(slice("..%2F..%2Fetc", 0, 1, "x", "a.txt", "bad")).andExpect(status().is4xxClientError());
        mvc.perform(slice("ZZZZZZZZZZZZZZZZ", 0, 1, "x", "a.txt", "bad")).andExpect(status().isBadRequest());
        mvc.perform(slice("aaaaaaaaaaaaaaaa0007", 0, 2, "toolong", "a.txt", "bad")).andExpect(status().isBadRequest());
        mvc.perform(slice("aaaaaaaaaaaaaaaa0008", 0, MediaController.MAX_FILE + 1, "x", "a.txt", "bad"))
                .andExpect(status().isContentTooLarge());
        mvc.perform(slice("aaaaaaaaaaaaaaaa0009", 0, 1, "x", "a.txt", "bad")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED))
                .andExpect(status().isUnsupportedMediaType());
        assertThat(LIB.resolve("bad")).doesNotExist();
    }
}
