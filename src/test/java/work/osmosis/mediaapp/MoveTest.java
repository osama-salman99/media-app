package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

/** Some files of a batch can be moved into another one, new or existing, and moved back. */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media-move",
        "spring.servlet.multipart.location=build/test-spool-move"})
@AutoConfigureMockMvc
class MoveTest {

    static final Path LIB = Path.of("build/test-media-move");

    @Autowired
    MockMvc mvc;

    @AfterAll
    static void cleanUp() throws Exception {
        org.springframework.util.FileSystemUtils.deleteRecursively(LIB);
        org.springframework.util.FileSystemUtils.deleteRecursively(Path.of("build/test-spool-move"));
    }

    static void batch(String slug, String label, String... names) throws Exception {
        Files.createDirectories(LIB.resolve(slug));
        if (label != null) Files.writeString(LIB.resolve(slug).resolve(".label"), label);
        for (String n : names) Files.writeString(LIB.resolve(slug).resolve(n), "bytes of " + n);
    }

    ResultActions move(String json) throws Exception {
        return mvc.perform(post("/api/media/move").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner())
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    @Test
    void someUnnamedFilesGetANameOfTheirOwn() throws Exception {
        batch("unlabelled", "Unlabelled", "a.jpg", "b.jpg", "c.jpg");
        move("{\"files\":[{\"slug\":\"unlabelled\",\"name\":\"a.jpg\"},{\"slug\":\"unlabelled\",\"name\":\"b.jpg\"}],"
                + "\"label\":\"Garden shed\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.slug").value("garden-shed"))
                .andExpect(jsonPath("$.label").value("Garden shed"))
                .andExpect(jsonPath("$.moved.length()").value(2))
                .andExpect(jsonPath("$.moved[0].from.slug").value("unlabelled"));
        assertThat(LIB.resolve("garden-shed/a.jpg")).hasContent("bytes of a.jpg");
        assertThat(LIB.resolve("garden-shed/.label")).hasContent("Garden shed");
        assertThat(LIB.resolve("unlabelled/a.jpg")).doesNotExist();
        assertThat(LIB.resolve("unlabelled/c.jpg")).exists();
    }

    @Test
    void intoABatchThatExistsKeepsItsNameAndBothFiles() throws Exception {
        batch("trip", "Trip", "1.jpg", "2.jpg");
        batch("work", "Work", "1.jpg");
        move("{\"files\":[{\"slug\":\"trip\",\"name\":\"1.jpg\"}],\"label\":\"WORK\"}")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.label").value("Work"))
                // the name is taken there, so the file comes in beside it, not over it
                .andExpect(jsonPath("$.moved[0].name").value(org.hamcrest.Matchers.startsWith("1-")));
        assertThat(LIB.resolve("work/1.jpg")).hasContent("bytes of 1.jpg");
        try (var s = Files.list(LIB.resolve("work"))) {
            assertThat(s.filter(p -> !p.getFileName().toString().startsWith(".")).count()).isEqualTo(2);
        }
    }

    @Test
    void aBatchMovedEmptyGoesAndUndoBringsItBackWithItsName() throws Exception {
        batch("solo", "Solo trip", "x.mp4");
        move("{\"files\":[{\"slug\":\"solo\",\"name\":\"x.mp4\"}],\"label\":\"\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.slug").value("unlabelled"));
        assertThat(LIB.resolve("solo")).doesNotExist();
        // Undo: back into the exact batch it came from, made again under its old name.
        move("{\"files\":[{\"slug\":\"unlabelled\",\"name\":\"x.mp4\"}],\"slug\":\"solo\",\"label\":\"Solo trip\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.label").value("Solo trip"));
        assertThat(LIB.resolve("solo/x.mp4")).exists();
        assertThat(LIB.resolve("solo/.label")).hasContent("Solo trip");
    }

    @Test
    void looseTopLevelFilesMoveAndCanGoBack() throws Exception {
        Files.createDirectories(LIB);
        Files.writeString(LIB.resolve("old.pdf"), "old");
        move("{\"files\":[{\"slug\":\"\",\"name\":\"old.pdf\"}],\"label\":\"Papers\"}").andExpect(status().isOk());
        assertThat(LIB.resolve("papers/old.pdf")).exists();
        move("{\"files\":[{\"slug\":\"papers\",\"name\":\"old.pdf\"}],\"slug\":\"\"}")
                .andExpect(status().isOk()).andExpect(jsonPath("$.slug").value(""));
        assertThat(LIB.resolve("old.pdf")).exists();
    }

    @Test
    void nothingOutsideTheLibraryOrHiddenMoves() throws Exception {
        batch("safe", "Safe", "s.jpg");
        move("{\"files\":[{\"slug\":\"safe\",\"name\":\"../../etc/passwd\"}],\"label\":\"X\"}").andExpect(status().isBadRequest());
        move("{\"files\":[{\"slug\":\"safe\",\"name\":\".label\"}],\"label\":\"X\"}").andExpect(status().isBadRequest());
        move("{\"files\":[{\"slug\":\".trash\",\"name\":\"s.jpg\"}],\"label\":\"X\"}").andExpect(status().isBadRequest());
        move("{\"files\":[{\"slug\":\"safe\",\"name\":\"s.jpg\"}],\"slug\":\"../up\"}").andExpect(status().isBadRequest());
        move("{\"files\":[{\"slug\":\"safe\",\"name\":\"s.jpg\"}],\"slug\":\".thumbs\"}").andExpect(status().isBadRequest());
        move("{\"files\":[],\"label\":\"X\"}").andExpect(status().isBadRequest());
        assertThat(LIB.resolve("safe/s.jpg")).exists();
    }
}
