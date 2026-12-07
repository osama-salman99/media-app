package work.osmosis.mediaapp;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Smaller copies of long videos, for a connection too slow for the original.
 *
 * <p>The original is never touched and stays the first choice ("highest"). For a video of two minutes or more, a
 * 720p and a 480p copy (only those smaller than the original) are made once, in the background, as HLS: short
 * pieces a player can switch between while it plays. They live in {@code .streams/<key>/}, derived data like the
 * thumbnails: safe to delete, made again when missing. The key comes from the file's size and first megabyte, so a
 * renamed or moved video keeps its copies.
 *
 * <p>Making them is slow and heavy (a two-hour film takes about an hour): one at a time, at the lowest priority, in a
 * scope of its own outside this service's memory cap (so the service itself is never killed for it), and only while
 * this copy of the app holds {@code .streams/.lock}: during a release two copies run, and only one makes copies.
 */
@Component
class Streams {

    private static final Logger log = LoggerFactory.getLogger(Streams.class);

    /** Shorter videos (a phone clip) load quickly as they are; copies would cost more than they help. */
    static final double MIN_SECONDS = 120;
    /** Kept free on the disk after a copy is made; a job that would go past it is not started. */
    static final long KEEP_FREE = 4L * 1024 * 1024 * 1024;

    /** One rung of the ladder: the long side in pixels, its name, the encoder's quality and its ceiling. */
    record Rung(int longSide, String name, int crf, int maxKbps) {
    }

    static final List<Rung> LADDER = List.of(new Rung(1280, "720p", 23, 1500), new Rung(854, "480p", 24, 800));

    private static final Pattern VIDEO = Pattern.compile("(?i).+\\.(mp4|m4v|mov|mkv|webm)");
    private static final HexFormat HEX = HexFormat.of();

    private final Path library;
    private final Path root;
    private final boolean enabled;
    private final ObjectMapper json = new ObjectMapper();
    /** Reads new videos (ffprobe and the key), so a listing never waits on it. */
    private final ExecutorService reader = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "streams-read");
        t.setDaemon(true);
        return t;
    });
    private final Set<Path> reading = ConcurrentHashMap.newKeySet();
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "streams");
        t.setDaemon(true);
        t.setPriority(Thread.MIN_PRIORITY);
        return t;
    });

    /** What ffprobe said about a file, kept while the file's size and time stay the same. */
    record Probe(String key, double seconds, int width, int height, boolean audio, boolean aac, long stamp) {
    }

    private final Map<Path, Probe> probes = new ConcurrentHashMap<>();
    /** Keys waiting or being made, and how far the one being made is (0-100). */
    private final Map<String, Integer> queued = new ConcurrentHashMap<>();
    /** Keys that failed in this run of the app: not tried again until it restarts. */
    private final Set<String> failed = ConcurrentHashMap.newKeySet();
    private volatile long lastTidy;
    private volatile Process running;

    @org.springframework.beans.factory.annotation.Autowired
    Streams(@Value("${app.media.dir:./media}") String dir, @Value("${app.streams.enabled:true}") boolean enabled) {
        this(Path.of(dir).toAbsolutePath().normalize(), enabled, KEEP_FREE);
    }

    /** How much disk must stay free after a set is made (the tests pass 0: a build's temporary disk is small). */
    private final long keepFree;

    Streams(Path library, boolean enabled, long keepFree) {
        this.library = library;
        this.keepFree = keepFree;
        this.root = library.resolve(".streams");
        boolean ok = enabled && found("ffmpeg") && found("ffprobe");
        if (enabled && !ok) {
            log.info("smaller video copies are off: ffmpeg or ffprobe not found");
        }
        this.enabled = ok;
    }

    private static boolean found(String tool) {
        for (String d : System.getenv().getOrDefault("PATH", "/usr/bin:/bin").split(":")) {
            if (Files.isExecutable(Path.of(d, tool))) {
                return true;
            }
        }
        return false;
    }

    static boolean isVideo(String name) {
        return VIDEO.matcher(name).matches();
    }

    /**
     * For the listing: the copies of this video, if it gets any. {@code state} is "ready" (with {@code levels},
     * largest first, and {@code key}), "making" (with {@code percent}), "waiting", or absent for a video that plays
     * as it is. Asking also queues a video whose copies are missing.
     */
    Map<String, Object> describe(Path video) {
        if (!enabled || !isVideo(video.getFileName().toString())) {
            return null;
        }
        Probe p = known(video);
        if (p == null) {
            // Not read yet: read it in the background; the next listing has it.
            if (reading.add(video)) {
                reader.submit(() -> {
                    try {
                        probe(video);
                    } finally {
                        reading.remove(video);
                    }
                });
            }
            return null;
        }
        if (p == null || p.seconds() < MIN_SECONDS) {
            return null;
        }
        List<Rung> rungs = rungsFor(p);
        if (rungs.isEmpty()) {
            return null;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", p.key());
        out.put("original", nameFor(Math.max(p.width(), p.height())));
        Path ready = root.resolve(p.key());
        if (Files.isRegularFile(ready.resolve("master.m3u8"))) {
            out.put("state", "ready");
            out.put("levels", rungs.stream().map(Rung::name).toList());
            return out;
        }
        if (failed.contains(p.key())) {
            return null;
        }
        Integer at = queued.get(p.key());
        if (at == null) {
            queue(video, p);
            at = -1;
        }
        out.put("state", at < 0 ? "waiting" : "making");
        if (at >= 0) {
            out.put("percent", at);
        }
        tidySoon();
        return out;
    }

    /** The name a player shows for a picture whose long side is this many pixels. */
    static String nameFor(int longSide) {
        if (longSide >= 3600) return "2160p";
        if (longSide >= 2400) return "1440p";
        if (longSide >= 1800) return "1080p";
        if (longSide >= 1200) return "720p";
        if (longSide >= 800) return "480p";
        return "360p";
    }

    static List<Rung> rungsFor(Probe p) {
        int longSide = Math.max(p.width(), p.height());
        return LADDER.stream().filter(r -> longSide > r.longSide() * 1.1).toList();
    }

    /** A file inside a ready set of copies, or null: only names the ladder makes, under a key that exists. */
    Path file(String key, String level, String name) {
        if (key == null || !key.matches("[0-9a-f]{20}")) return null;
        if (level == null) {
            if (!"master.m3u8".equals(name)) return null;
        } else if (LADDER.stream().noneMatch(r -> r.name().equals(level)) || !name.matches("index\\.m3u8|s\\d{5}\\.ts")) {
            return null;
        }
        Path dirOf = root.resolve(key);
        Path f = level == null ? dirOf.resolve(name) : dirOf.resolve(level).resolve(name);
        return Files.isRegularFile(f) ? f : null;
    }

    // ── Reading a video ──

    /** What is known of this video, if it was read and has not changed since; never runs anything. */
    Probe known(Path video) {
        Probe p = probes.get(video);
        try {
            return p != null && p.stamp() == Files.size(video) * 31 + Files.getLastModifiedTime(video).toMillis() ? p : null;
        } catch (IOException e) {
            return null;
        }
    }

    /** Reads every video once at start-up, so the first listing after a release already knows them. */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void readAll() {
        if (!enabled) return;
        reader.submit(() -> {
            try (Stream<Path> all = Files.walk(library)) {
                for (Path f : all.filter(Files::isRegularFile).filter(f -> !f.startsWith(root))
                        .filter(f -> isVideo(f.getFileName().toString())).toList()) {
                    probe(f);
                }
            } catch (IOException | RuntimeException e) {
                log.info("reading the videos failed: {}", e.toString());
            }
        });
    }

    Probe probe(Path video) {
        try {
            long stamp = Files.size(video) * 31 + Files.getLastModifiedTime(video).toMillis();
            Probe known = probes.get(video);
            if (known != null && known.stamp() == stamp) {
                return known;
            }
            JsonNode info = json.readTree(run(List.of("ffprobe", "-v", "error", "-print_format", "json",
                    "-show_entries", "format=duration:stream=codec_type,codec_name,width,height", video.toString()), 30));
            double seconds = info.path("format").path("duration").asDouble(0);
            int w = 0, h = 0;
            boolean audio = false, aac = false;
            for (JsonNode s : info.path("streams")) {
                if ("video".equals(s.path("codec_type").asString()) && w == 0) {
                    w = s.path("width").asInt(0);
                    h = s.path("height").asInt(0);
                }
                if ("audio".equals(s.path("codec_type").asString()) && !audio) {
                    audio = true;
                    aac = "aac".equals(s.path("codec_name").asString());
                }
            }
            if (w == 0) {
                return null;
            }
            Probe p = new Probe(keyOf(video), seconds, w, h, audio, aac, stamp);
            probes.put(video, p);
            return p;
        } catch (IOException | RuntimeException e) {
            log.info("could not read {}: {}", video.getFileName(), e.toString());
            return null;
        }
    }

    /** The file's size and its first megabyte: the same video keeps its key through a rename or a move. */
    static String keyOf(Path video) throws IOException {
        try (InputStream in = Files.newInputStream(video)) {
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update(Long.toString(Files.size(video)).getBytes(StandardCharsets.UTF_8));
            d.update(in.readNBytes(1 << 20));
            return HEX.formatHex(d.digest()).substring(0, 20);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ── Making the copies ──

    private void queue(Path video, Probe p) {
        if (queued.putIfAbsent(p.key(), -1) != null) {
            return;
        }
        worker.submit(() -> {
            try {
                make(video, p);
            } catch (RuntimeException e) {
                log.warn("copies of {} failed", video.getFileName(), e);
                failed.add(p.key());
            } finally {
                queued.remove(p.key());
            }
        });
    }

    private void make(Path video, Probe p) {
        try {
            Files.createDirectories(root);
            try (FileChannel ch = FileChannel.open(root.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock lock = ch.tryLock()) {
                if (lock == null) {
                    // The other copy of the app is making copies; this video is asked about again on the next listing.
                    return;
                }
                if (Files.isRegularFile(root.resolve(p.key()).resolve("master.m3u8")) || !Files.isRegularFile(video)) {
                    return;
                }
                List<Rung> rungs = rungsFor(p);
                // Room: each rung at its ceiling plus the sound, for the whole length, and a margin.
                long need = (long) (p.seconds() * rungs.stream().mapToLong(r -> r.maxKbps() + 160).sum() * 1000 / 8 * 1.1);
                long free = Files.getFileStore(root).getUsableSpace();
                if (free - need < keepFree) {
                    log.info("not making copies of {}: {} MB needed, {} MB free", video.getFileName(), need >> 20, free >> 20);
                    failed.add(p.key());
                    return;
                }
                Path work = root.resolve(".work-" + p.key());
                deleteTree(work);
                Files.createDirectories(work);
                long started = System.nanoTime();
                log.info("making {} copies of {} ({} min)", rungs.size(), video.getFileName(), Math.round(p.seconds() / 60));
                int exit = encode(video, p, rungs, work);
                if (exit != 0 || !Files.isRegularFile(work.resolve("master.m3u8"))) {
                    log.warn("copies of {} failed: ffmpeg exit {}", video.getFileName(), exit);
                    deleteTree(work);
                    failed.add(p.key());
                    return;
                }
                Files.move(work, root.resolve(p.key()), StandardCopyOption.ATOMIC_MOVE);
                log.info("copies of {} ready in {} min", video.getFileName(), TimeUnit.NANOSECONDS.toMinutes(System.nanoTime() - started));
            }
        } catch (IOException e) {
            log.warn("copies of {} failed", video.getFileName(), e);
            failed.add(p.key());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The ffmpeg run: all rungs in one pass over the file, each cut into 6-second pieces that start on a key frame. */
    static List<String> command(Path video, Probe p, List<Rung> rungs, Path work) {
        List<String> cmd = new ArrayList<>(List.of("ffmpeg", "-nostdin", "-hide_banner", "-v", "error", "-progress", "pipe:1",
                "-nostats", "-i", video.toString()));
        StringBuilder graph = new StringBuilder("[0:v:0]");
        if (rungs.size() > 1) {
            graph.append("split=").append(rungs.size());
            for (int i = 0; i < rungs.size(); i++) graph.append("[s").append(i).append(']');
            graph.append(';');
        }
        for (int i = 0; i < rungs.size(); i++) {
            int l = rungs.get(i).longSide();
            if (rungs.size() > 1) graph.append("[s").append(i).append(']');
            graph.append("scale=w='if(gte(iw,ih),").append(l).append(",-2)':h='if(gte(iw,ih),-2,").append(l)
                    .append(")',format=yuv420p[v").append(i).append(']');
            if (i < rungs.size() - 1) graph.append(';');
        }
        cmd.addAll(List.of("-filter_complex", graph.toString()));
        StringBuilder map = new StringBuilder();
        for (int i = 0; i < rungs.size(); i++) {
            cmd.addAll(List.of("-map", "[v" + i + "]"));
            if (p.audio()) cmd.addAll(List.of("-map", "0:a:0"));
            if (map.length() > 0) map.append(' ');
            map.append("v:").append(i).append(p.audio() ? ",a:" + i : "").append(",name:").append(rungs.get(i).name());
        }
        cmd.addAll(List.of("-c:v", "libx264", "-preset", "veryfast", "-profile:v", "high", "-level:v", "4.0",
                "-force_key_frames", "expr:gte(t,n_forced*2)", "-sc_threshold", "0", "-threads", "3"));
        for (int i = 0; i < rungs.size(); i++) {
            Rung r = rungs.get(i);
            cmd.addAll(List.of("-crf:v:" + i, Integer.toString(r.crf()), "-maxrate:v:" + i, r.maxKbps() + "k",
                    "-bufsize:v:" + i, (r.maxKbps() * 2) + "k"));
        }
        if (p.audio()) {
            cmd.addAll(p.aac() ? List.of("-c:a", "copy") : List.of("-c:a", "aac", "-b:a", "128k", "-ac", "2"));
        }
        cmd.addAll(List.of("-f", "hls", "-hls_time", "6", "-hls_playlist_type", "vod", "-hls_flags", "independent_segments",
                "-hls_segment_type", "mpegts", "-master_pl_name", "master.m3u8", "-var_stream_map", map.toString(),
                "-hls_segment_filename", work.resolve("%v").resolve("s%05d.ts").toString(),
                work.resolve("%v").resolve("index.m3u8").toString()));
        return cmd;
    }

    private int encode(Path video, Probe p, List<Rung> rungs, Path work) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        // As root on the VPS: a scope of its own, so its memory never counts against this service's cap, and a
        // share of the processor small enough that the other apps never wait on it.
        if (found("systemd-run") && "root".equals(System.getProperty("user.name"))) {
            cmd.addAll(List.of("systemd-run", "--scope", "--quiet", "--collect", "-p", "MemoryMax=900M", "-p", "CPUQuota=200%",
                    "-p", "CPUWeight=10", "-p", "IOWeight=10", "--", "nice", "-n", "19"));
        }
        cmd.addAll(command(video, p, rungs, work));
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(false)
                .redirectError(work.resolve("ffmpeg.log").toFile()).start();
        running = proc;
        try (BufferedReader out = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            long total = Math.max(1, (long) (p.seconds() * 1_000_000));
            while ((line = out.readLine()) != null) {
                if (line.startsWith("out_time_us=")) {
                    try {
                        long us = Long.parseLong(line.substring(12).trim());
                        queued.put(p.key(), (int) Math.max(0, Math.min(99, us * 100 / total)));
                    } catch (NumberFormatException ignored) {
                        // "N/A" at the very start
                    }
                }
            }
        }
        int exit = proc.waitFor();
        running = null;
        return exit;
    }

    // ── Tidying ──

    private void tidySoon() {
        long now = System.currentTimeMillis();
        if (now - lastTidy < 10 * 60_000L) {
            return;
        }
        lastTidy = now;
        worker.submit(this::tidy);
    }

    /** Copies whose video is gone (deleted, and out of the bin) go too; half-made ones left by a stop as well. */
    void tidy() {
        if (!Files.isDirectory(root)) {
            return;
        }
        try (FileChannel ch = FileChannel.open(root.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock lock = ch.tryLock()) {
            if (lock == null) {
                return;
            }
            Set<String> keep = new HashSet<>();
            try (Stream<Path> all = Files.walk(library)) {
                for (Path f : all.filter(Files::isRegularFile).filter(f -> !f.startsWith(root))
                        .filter(f -> isVideo(f.getFileName().toString())).toList()) {
                    Probe p = probe(f);
                    if (p != null) keep.add(p.key());
                }
            }
            try (Stream<Path> sets = Files.list(root)) {
                for (Path d : sets.filter(Files::isDirectory).toList()) {
                    String n = d.getFileName().toString();
                    if (n.startsWith(".work-") || !keep.contains(n)) {
                        log.info("removing copies {}", n);
                        deleteTree(d);
                    }
                }
            }
        } catch (IOException e) {
            log.info("tidying the copies failed: {}", e.toString());
        }
    }

    static void deleteTree(Path d) throws IOException {
        if (!Files.exists(d)) return;
        try (Stream<Path> s = Files.walk(d)) {
            for (Path p : s.sorted(Comparator.reverseOrder()).toList()) {
                Files.deleteIfExists(p);
            }
        }
    }

    private static String run(List<String> cmd, int seconds) throws IOException {
        Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            byte[] out = p.getInputStream().readAllBytes();
            if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                throw new IOException("timed out: " + cmd.get(0));
            }
            return new String(out, StandardCharsets.UTF_8);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        }
    }

    @PreDestroy
    void close() {
        worker.shutdownNow();
        reader.shutdownNow();
        Process p = running;
        if (p != null) {
            // A release stops this copy: the half-made set is left in .work- and tidied (or made again) by the next.
            p.descendants().forEach(ProcessHandle::destroy);
            p.destroy();
        }
    }
}
