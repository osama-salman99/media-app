package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/** A week-old delete goes for good on its own, even when nobody deletes or opens the trash. */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media-trash-timer",
        "spring.servlet.multipart.location=build/test-spool-trash-timer", "app.media.trash-sweep=PT0.2S"})
class TrashTimerTest {

    static final Path LIB = Path.of("build/test-media-trash-timer");

    @AfterAll
    static void cleanUp() throws Exception {
        org.springframework.util.FileSystemUtils.deleteRecursively(LIB);
        org.springframework.util.FileSystemUtils.deleteRecursively(Path.of("build/test-spool-trash-timer"));
    }

    @Test
    void aWeekOldDeleteIsEmptiedWithoutAnyoneTouchingTheTrash() throws Exception {
        Path entry = LIB.resolve(".trash").resolve("0123456789abcdef0123456789abcdef");
        Files.createDirectories(entry.resolve("items"));
        Files.writeString(entry.resolve("items").resolve("old.jpg"), "bytes");
        Files.writeString(entry.resolve(".slug"), "old");
        Files.setLastModifiedTime(entry.resolve(".slug"),
                FileTime.from(Instant.now().minus(MediaController.TRASH_KEEP).minus(Duration.ofHours(1))));
        Path fresh = LIB.resolve(".trash").resolve("fedcba9876543210fedcba9876543210");
        Files.createDirectories(fresh.resolve("items"));
        Files.writeString(fresh.resolve(".slug"), "new");

        Instant until = Instant.now().plusSeconds(10);
        while (Files.exists(entry) && Instant.now().isBefore(until)) Thread.sleep(100);
        assertThat(entry).doesNotExist();
        assertThat(fresh).exists();
    }
}
