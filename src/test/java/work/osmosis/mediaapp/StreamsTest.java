package work.osmosis.mediaapp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A long video gets a 720p and a 480p copy as HLS, made in the background; short ones and small ones get none; only
 * the names the ladder makes are ever served; copies of a deleted video are tidied away.
 */
class StreamsTest {

    @TempDir
    Path library;

    private static boolean ffmpeg() {
        try {
            return new ProcessBuilder("ffmpeg", "-version").start().waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    /** A made-up film: a test picture with a tone, this long and this wide. */
    private static Path film(Path dir, String name, int seconds, int width, int height) throws Exception {
        Files.createDirectories(dir);
        Path f = dir.resolve(name);
        Process p = new ProcessBuilder("ffmpeg", "-v", "error", "-y", "-f", "lavfi", "-i",
                "testsrc2=size=" + width + "x" + height + ":rate=6", "-f", "lavfi", "-i", "sine=frequency=440",
                "-t", Integer.toString(seconds), "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p",
                "-c:a", "aac", "-b:a", "64k", f.toString()).inheritIO().start();
        assertThat(p.waitFor(120, TimeUnit.SECONDS)).isTrue();
        assertThat(p.exitValue()).isZero();
        return f;
    }

    /** A listing never waits for a new video to be read: asks until the reader has been at it. */
    private static Map<String, Object> settled(Streams streams, Path video) throws InterruptedException {
        for (int i = 0; i < 100 && streams.known(video) == null; i++) {
            streams.describe(video);
            Thread.sleep(100);
        }
        return streams.describe(video);
    }

    @Test
    void aLongWideVideoGetsTwoSmallerCopiesAndTheyAreServed() throws Exception {
        assumeTrue(ffmpeg(), "ffmpeg is not installed here");
        Path video = film(library.resolve("films"), "Long film.mp4", 130, 1920, 800);
        Streams streams = new Streams(library, true, 0);
        try {
            Map<String, Object> first = settled(streams, video);
            assertThat(first).isNotNull();
            assertThat(first.get("state")).isIn("waiting", "making");
            assertThat(first.get("original")).isEqualTo("1080p");
            String key = (String) first.get("key");

            Map<String, Object> now = first;
            for (int i = 0; i < 240 && !"ready".equals(now.get("state")); i++) {
                Thread.sleep(500);
                now = streams.describe(video);
                assertThat(now).as("copies of the film were given up (see the log)").isNotNull();
            }
            assertThat(now.get("state")).isEqualTo("ready");
            assertThat(now.get("levels")).isEqualTo(List.of("720p", "480p"));

            String master = Files.readString(streams.file(key, null, "master.m3u8"));
            assertThat(master).contains("720p/index.m3u8", "480p/index.m3u8", "RESOLUTION=1280x534", "RESOLUTION=854x356");
            String index = Files.readString(streams.file(key, "720p", "index.m3u8"));
            assertThat(index).contains("#EXT-X-ENDLIST", "s00000.ts");
            assertThat(streams.file(key, "720p", "s00000.ts")).isNotNull();

            // Only what the ladder makes, never a path of the caller's choosing.
            assertThat(streams.file(key, null, "../../films/Long film.mp4")).isNull();
            assertThat(streams.file(key, "..", "master.m3u8")).isNull();
            assertThat(streams.file(key, "720p", "ffmpeg.log")).isNull();
            assertThat(streams.file("not-a-key", null, "master.m3u8")).isNull();

            // A renamed video keeps its copies (the key is its content).
            Path renamed = Files.move(video, video.resolveSibling("Renamed.mp4"));
            assertThat(settled(streams, renamed).get("state")).isEqualTo("ready");

            // Deleted for good: the copies go at the next tidy.
            Files.delete(renamed);
            streams.tidy();
            assertThat(Files.exists(library.resolve(".streams").resolve(key))).isFalse();
        } finally {
            streams.close();
        }
    }

    @Test
    void shortOrSmallVideosPlayAsTheyAre() throws Exception {
        assumeTrue(ffmpeg(), "ffmpeg is not installed here");
        Streams streams = new Streams(library, true, 0);
        try {
            Path clip = film(library.resolve("a"), "Clip.mp4", 20, 1920, 1080);
            Path small = film(library.resolve("b"), "Small.mp4", 130, 640, 360);
            assertThat(settled(streams, clip)).isNull();
            assertThat(streams.known(clip)).isNotNull(); // it was read, and still gets nothing
            assertThat(settled(streams, small)).isNull();
            assertThat(streams.known(small)).isNotNull();
            assertThat(streams.describe(library.resolve("b").resolve("Photo.jpg"))).isNull();
        } finally {
            streams.close();
        }
    }
}
