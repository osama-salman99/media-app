package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;

/** A delete waits a week in a hidden trash, so the page's Undo can put it back where it was. */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media-trash",
        "spring.servlet.multipart.location=build/test-spool-trash"})
@AutoConfigureMockMvc
class TrashTest {

    static final Path LIB = Path.of("build/test-media-trash");

    @Autowired
    MockMvc mvc;

    @Autowired
    MediaController controller;

    @AfterAll
    static void cleanUp() throws Exception {
        org.springframework.util.FileSystemUtils.deleteRecursively(LIB);
        org.springframework.util.FileSystemUtils.deleteRecursively(Path.of("build/test-spool-trash"));
    }

    static void batch(String slug, String label, String... names) throws Exception {
        Files.createDirectories(LIB.resolve(slug));
        Files.writeString(LIB.resolve(slug).resolve(".label"), label);
        for (String n : names) Files.writeString(LIB.resolve(slug).resolve(n), "bytes of " + n);
    }

    String undoOf(org.springframework.test.web.servlet.ResultActions r) throws Exception {
        return JsonPath.read(r.andReturn().getResponse().getContentAsString(), "$.undo");
    }

    @Test
    void aDeletedFileComesBackOnUndo() throws Exception {
        batch("one", "One", "a.jpg", "b.jpg");
        String undo = undoOf(mvc.perform(delete("/api/media/one/a.jpg").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
                .andExpect(status().isOk()));
        assertThat(LIB.resolve("one/a.jpg")).doesNotExist();
        mvc.perform(get("/api/media").cookie(TestCookies.owner()))
                .andExpect(jsonPath("$.groups[?(@.slug=='one')].files[*]", hasSize(1)))
                // the trash is not a batch
                .andExpect(jsonPath("$.groups[?(@.slug=='.trash')]", hasSize(0)));
        mvc.perform(post("/api/trash/" + undo + "/restore").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.restored").value(1));
        assertThat(LIB.resolve("one/a.jpg")).hasContent("bytes of a.jpg");
        // Undo twice does nothing more.
        mvc.perform(post("/api/trash/" + undo + "/restore").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
                .andExpect(status().isNotFound());
    }

    @Test
    void theLibrarysOwnFoldersAreNotBatches() throws Exception {
        Files.createDirectories(LIB.resolve(".trash"));
        Files.writeString(LIB.resolve(".trash/note.txt"), "bookkeeping");
        mvc.perform(get("/api/media/.trash/note.txt").cookie(TestCookies.owner())).andExpect(status().isNotFound());
        mvc.perform(delete("/api/media/.trash/note.txt").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner())).andExpect(status().isNotFound());
        assertThat(LIB.resolve(".trash/note.txt")).hasContent("bookkeeping");
    }

    @Test
    void aDeletedBatchComesBackWithItsName() throws Exception {
        batch("trip", "Café visit", "1.jpg", "2.jpg", "3.mp4");
        String undo = undoOf(mvc.perform(delete("/api/media/group/trip").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deleted").value(3)));
        assertThat(LIB.resolve("trip")).doesNotExist();
        mvc.perform(post("/api/trash/" + undo + "/restore").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.restored").value(3));
        assertThat(LIB.resolve("trip/.label")).hasContent("Café visit");
        assertThat(LIB.resolve("trip/3.mp4")).hasContent("bytes of 3.mp4");
    }

    @Test
    void undoNeverOverwritesAFileUploadedSince() throws Exception {
        batch("again", "Again", "x.jpg");
        String undo = undoOf(mvc.perform(delete("/api/media/again/x.jpg").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner())));
        Files.writeString(LIB.resolve("again/x.jpg"), "a newer x");
        mvc.perform(post("/api/trash/" + undo + "/restore").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner())).andExpect(status().isOk());
        assertThat(LIB.resolve("again/x.jpg")).hasContent("a newer x");
        try (var s = Files.list(LIB.resolve("again"))) {
            assertThat(s.filter(p -> !p.getFileName().toString().startsWith(".")).count()).isEqualTo(2);
        }
    }

    @Test
    void recentlyDeletedListsWhatCanComeBackNewestFirst() throws Exception {
        batch("keep", "Keep", "k1.jpg", "k2.jpg");
        batch("gone", "Gone for now", "g1.jpg", "g2.jpg", "g3.jpg");
        String one = undoOf(mvc.perform(delete("/api/media/keep/k1.jpg").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner())));
        Thread.sleep(20);
        String all = undoOf(mvc.perform(delete("/api/media/group/gone").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner())));
        Files.setLastModifiedTime(LIB.resolve(".trash").resolve(one).resolve(".slug"),
                FileTime.from(Instant.now().minus(Duration.ofDays(1))));
        mvc.perform(get("/api/trash").cookie(TestCookies.owner()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.entries[?(@.id=='" + all + "')].batch").value("Gone for now"))
                .andExpect(jsonPath("$.entries[?(@.id=='" + all + "')].count").value(3))
                .andExpect(jsonPath("$.entries[?(@.id=='" + one + "')].batch").value("Keep"))
                .andExpect(jsonPath("$.entries[?(@.id=='" + one + "')].first").value("k1.jpg"));
        String body = mvc.perform(get("/api/trash").cookie(TestCookies.owner())).andReturn().getResponse().getContentAsString();
        assertThat(body.indexOf(all)).isLessThan(body.indexOf(one));
        mvc.perform(post("/api/trash/" + all + "/restore").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner())).andExpect(status().isOk());
        mvc.perform(get("/api/trash").cookie(TestCookies.owner()))
                .andExpect(jsonPath("$.entries[?(@.id=='" + all + "')]", hasSize(0)));
    }

    @Test
    void anUndoIdNeverNamesAPath() throws Exception {
        mvc.perform(post("/api/trash/..%2F..%2Fetc/restore").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void theTrashEmptiesItselfAfterAWeek() throws Exception {
        batch("old", "Old", "o.jpg");
        String undo = undoOf(mvc.perform(delete("/api/media/old/o.jpg").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner())));
        Path entry = LIB.resolve(".trash").resolve(undo);
        Files.setLastModifiedTime(entry.resolve(".slug"),
                FileTime.from(Instant.now().minus(MediaController.TRASH_KEEP).minus(Duration.ofHours(1))));
        controller.sweepTrash();
        assertThat(entry).doesNotExist();
        mvc.perform(post("/api/trash/" + undo + "/restore").header("Sec-Fetch-Site", "same-origin").cookie(TestCookies.owner()))
                .andExpect(status().isNotFound());
    }
}
