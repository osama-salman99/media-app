package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** Download all: a batch comes back as one zip holding exactly its files, byte for byte. */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media-zip",
        "spring.servlet.multipart.location=build/test-spool-zip"})
@AutoConfigureMockMvc
class ZipTest {

    static final Path LIB = Path.of("build/test-media-zip");

    @Autowired
    MockMvc mvc;

    @AfterAll
    static void cleanUp() throws Exception {
        org.springframework.util.FileSystemUtils.deleteRecursively(LIB);
        org.springframework.util.FileSystemUtils.deleteRecursively(Path.of("build/test-spool-zip"));
    }

    @Test
    void aBatchComesBackAsOneZipOfItsFiles() throws Exception {
        Files.createDirectories(LIB.resolve("summer-picnic"));
        Files.writeString(LIB.resolve("summer-picnic/.label"), "Summer picnic");
        Files.writeString(LIB.resolve("summer-picnic/a.jpg"), "bytes of a");
        Files.writeString(LIB.resolve("summer-picnic/b.mov"), "bytes of b");

        byte[] body = mvc.perform(get("/api/media/group/summer-picnic/zip").cookie(TestCookies.owner()))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/zip"))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("Summer picnic.zip")))
                .andReturn().getResponse().getContentAsByteArray();

        Map<String, String> entries = new LinkedHashMap<>();
        try (ZipInputStream z = new ZipInputStream(new ByteArrayInputStream(body))) {
            for (ZipEntry e; (e = z.getNextEntry()) != null; ) {
                entries.put(e.getName(), new String(z.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
        // The .label sidecar is bookkeeping, never one of the owner's files.
        assertThat(entries).containsExactly(
                Map.entry("a.jpg", "bytes of a"), Map.entry("b.mov", "bytes of b"));
    }

    @Test
    void anUnknownOrEscapingBatchIsNotFound() throws Exception {
        mvc.perform(get("/api/media/group/nothing-here/zip").cookie(TestCookies.owner()))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/media/group/.trash/zip").cookie(TestCookies.owner()))
                .andExpect(status().isNotFound());
    }

    @Test
    void withoutTheLoginThereIsNoZip() throws Exception {
        mvc.perform(get("/api/media/group/summer-picnic/zip"))
                .andExpect(status().is3xxRedirection());
    }
}
