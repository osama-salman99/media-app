package work.osmosis.mediaapp;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Pictures the page asks for with their version mark may stay on the phone for good, but only in the
 * phone's own cache; without the mark the old never-keep answer stands.
 */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media-cache",
        "spring.servlet.multipart.location=build/test-spool-cache"})
@AutoConfigureMockMvc
class PictureCacheTest {

    static final Path LIB = Path.of("build/test-media-cache");

    @Autowired
    MockMvc mvc;

    @AfterAll
    static void cleanUp() throws Exception {
        org.springframework.util.FileSystemUtils.deleteRecursively(LIB);
        org.springframework.util.FileSystemUtils.deleteRecursively(Path.of("build/test-spool-cache"));
    }

    static void file() throws Exception {
        Files.createDirectories(LIB.resolve("kept"));
        // A real one-page PDF, so its thumbnail is a drawn page like any library PDF's.
        try (var doc = new org.apache.pdfbox.pdmodel.PDDocument()) {
            doc.addPage(new org.apache.pdfbox.pdmodel.PDPage());
            doc.save(LIB.resolve("kept/a.pdf").toFile());
        }
    }

    @Test
    void aMarkedFileAndThumbnailAreKeptPrivately() throws Exception {
        file();
        for (String path : new String[] {"/api/media/kept/a.pdf?v=1", "/api/thumb/kept/a.pdf?v=1"}) {
            mvc.perform(get(path).cookie(TestCookies.owner()))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "private, max-age=31536000, immutable"));
        }
    }

    @Test
    void anUnmarkedFileIsNeverKept() throws Exception {
        file();
        mvc.perform(get("/api/media/kept/a.pdf").cookie(TestCookies.owner()))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")));
    }
}
