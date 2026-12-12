package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/** A link inside the library never leads the app to a file outside it: not to show, zip, list or write. */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media-links",
        "spring.servlet.multipart.location=build/test-spool-links"})
@AutoConfigureMockMvc
class LinkTest {

    static final Path LIB = Path.of("build/test-media-links");
    static final Path OUTSIDE = Path.of("build/test-outside-links").toAbsolutePath();

    @Autowired
    MockMvc mvc;

    @BeforeAll
    static void plantLinks() throws Exception {
        Files.createDirectories(OUTSIDE);
        Files.writeString(OUTSIDE.resolve("secret.txt"), "not for the library");
        Files.createDirectories(LIB.resolve("trip"));
        Files.writeString(LIB.resolve("trip/a.jpg"), "bytes of a");
        Files.createSymbolicLink(LIB.resolve("trip/leak.txt"), OUTSIDE.resolve("secret.txt"));
        Files.createSymbolicLink(LIB.resolve("elsewhere"), OUTSIDE);
    }

    @AfterAll
    static void cleanUp() throws Exception {
        org.springframework.util.FileSystemUtils.deleteRecursively(LIB);
        org.springframework.util.FileSystemUtils.deleteRecursively(OUTSIDE);
        org.springframework.util.FileSystemUtils.deleteRecursively(Path.of("build/test-spool-links"));
    }

    @Test
    void aLinkedFileOrFolderIsNotShown() throws Exception {
        mvc.perform(get("/api/media/trip/leak.txt").cookie(TestCookies.owner())).andExpect(status().isNotFound());
        mvc.perform(get("/api/media/elsewhere/secret.txt").cookie(TestCookies.owner()))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/thumb/trip/leak.txt").cookie(TestCookies.owner())).andExpect(status().isNotFound());
        mvc.perform(get("/api/media/trip/a.jpg").cookie(TestCookies.owner())).andExpect(status().isOk());
    }

    @Test
    void aZipHoldsOnlyRealFiles() throws Exception {
        byte[] body = mvc.perform(get("/api/media/group/trip/zip").cookie(TestCookies.owner()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        List<String> names = new ArrayList<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(body))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) names.add(e.getName());
        }
        assertThat(names).containsExactly("a.jpg");
        mvc.perform(get("/api/media/group/elsewhere/zip").cookie(TestCookies.owner()))
                .andExpect(status().isNotFound());
    }

    @Test
    void theLibraryListsNoLinks() throws Exception {
        String list = mvc.perform(get("/api/media").cookie(TestCookies.owner()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(list).contains("a.jpg").doesNotContain("leak.txt").doesNotContain("secret.txt")
                .doesNotContain("elsewhere");
    }

    @Test
    void anUploadIsNotWrittenThroughALinkedFolder() throws Exception {
        mvc.perform(put("/api/upload/0123456789abcdef0042").header("Sec-Fetch-Site", "same-origin")
                .param("offset", "0").param("size", "2")
                .header("X-File-Name", "planted.txt").header("X-Batch", "elsewhere")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .content("hi".getBytes(StandardCharsets.UTF_8)).cookie(TestCookies.owner()))
                .andExpect(status().isBadRequest());
        assertThat(OUTSIDE.resolve("planted.txt")).doesNotExist();
    }
}
