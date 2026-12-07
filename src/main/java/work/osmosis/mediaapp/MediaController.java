package work.osmosis.mediaapp;

import eu.osmosis.auth.core.RequiresPrivilege;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The library itself: files on disk, grouped into named batches, served back byte-for-byte.
 *
 * <p>Nothing is resized, re-encoded or stripped (long videos get smaller copies beside them, see {@link Streams}). That is the entire point — a photo that has been
 * through a messaging app is a thumbnail wearing a photo's filename, and originals are the only
 * thing worth keeping.
 *
 * <p>Uploads are grouped by a free-text <em>label</em> so a batch can be referred to later ("the
 * garden shed", "Batch A originals"). A label is slugged to a directory name, so uploading twice
 * under the same label merges into one group rather than creating a second one.
 *
 * <p>Every path here is walled by auth-core's default-deny SSO chain; nothing is reachable
 * without the shared cookie.
 */
@RestController
@RequiresPrivilege("media:view") // reading; every change below needs media:edit
public class MediaController {

    private static final Logger log = LoggerFactory.getLogger(MediaController.class);

    /** Label given to anything uploaded without one, and to loose files found at the top level. */
    private static final String UNLABELLED = "unlabelled";
    /** What a batch with no name is called on screen; its folder stays {@link #UNLABELLED}. */
    private static final String UNLABELLED_NAME = "Unlabelled";

    /** Holds the label as typed, so the display name survives slugging. */
    private static final String LABEL_FILE = ".label";

    /** Where thumbnails live: derived data, hidden from the listing, safe to delete at any time. */
    private static final String THUMB_DIR = ".thumbs";

    /** Sits in the service's working directory, so it survives a redeploy (only the jar is swapped). */
    private final Path dir;

    private final Thumbnails thumbs;

    /** Smaller copies of long videos, for slow connections (the original stays the first choice). */
    private final Streams streams;

    /** Where a file being uploaded in slices grows until its last slice arrives. */
    private final Path parts;

    /**
     * Deleted files wait here for a week, so a delete can be undone. Inside the library (a rename,
     * never a copy) and hidden from the listing like every other dot folder. One folder per delete:
     * {@code .trash/<id>/.slug} names the batch it came from, {@code .trash/<id>/items/} holds the files.
     */
    private final Path trash;

    static final java.time.Duration TRASH_KEEP = java.time.Duration.ofDays(7);

    public MediaController(
            @Value("${app.media.dir:./media}") String dir,
            @Value("${spring.servlet.multipart.location:}") String spoolDir,
            Streams streams)
            throws IOException {
        this.streams = streams;
        this.dir = Path.of(dir).toAbsolutePath().normalize();
        Files.createDirectories(this.dir);
        // Tomcat throws "uploadLocationInvalid" rather than creating a missing spool directory, and
        // it only finds out mid-upload. Create it at startup so a failure is a boot failure.
        Path spool = spoolDir.isBlank() ? this.dir.resolve(".spool") : Path.of(spoolDir).toAbsolutePath().normalize();
        Files.createDirectories(spool);
        log.info("upload spool at {}", spool);
        // Same volume as the library (both under the working directory), so the last slice is a rename.
        this.parts = spool.resolve("parts");
        Files.createDirectories(this.parts);
        this.thumbs = new Thumbnails(this.dir.resolve(THUMB_DIR));
        this.trash = this.dir.resolve(".trash");
        Files.createDirectories(this.trash);
        sweepTrash();
        log.info("media library at {}", this.dir);
    }

    /**
     * Sent with a file or thumbnail the page asked for with its version mark ({@code ?v=<time>-<size>}).
     * Nothing at one address ever changes (uploads never overwrite), so the phone may keep it for good;
     * "private" keeps it out of Cloudflare and any other shared cache, since these are someone's photos.
     */
    static final String KEEP = "private, max-age=31536000, immutable";

    /** Each slice must stay under Cloudflare's 100 MB request cap; the page sends 16 MB. */
    static final long MAX_PART = 96L * 1024 * 1024;

    /** Largest single file accepted: a few minutes of 4K video off a phone. */
    static final long MAX_FILE = 4L * 1024 * 1024 * 1024;

    /** An upload id is the page's own random hex, so it can never name a path. */
    private static final java.util.regex.Pattern UPLOAD_ID = java.util.regex.Pattern.compile("[0-9a-f]{16,64}");

    private final java.util.concurrent.ConcurrentHashMap<String, Object> partLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Receives one file in slices. Cloudflare refuses any request over 100 MB, which used to fail
     * every batch of more than about 25 photos and any video longer than a minute. Each slice is
     * appended to a part file in the spool; the last one moves the whole file into its batch.
     *
     * <p>A slice must start exactly where the part file ends. If it does not (a slice that broke off
     * half-way, a retry after the answer was lost), the answer is 409 with the bytes held so far,
     * and the page carries on from there. Name and batch travel URI-encoded in headers rather than
     * the query, so they stay out of access logs.
     */
    @RequiresPrivilege("media:edit")
    // Raw bytes only: a form-typed body would be parsed (and used up) before this method reads it.
    @PutMapping(value = "/api/upload/{id}", consumes = MediaType.APPLICATION_OCTET_STREAM_VALUE)
    public ResponseEntity<?> uploadPart(
            @PathVariable String id,
            @RequestParam long offset,
            @RequestParam long size,
            @RequestHeader("X-File-Name") String encodedName,
            @RequestHeader(value = "X-Batch", required = false) String encodedBatch,
            HttpServletRequest request)
            throws IOException {
        if (!UPLOAD_ID.matcher(id).matches() || offset < 0 || size < 0 || offset > size) {
            return ResponseEntity.badRequest().body(Map.of("error", "bad upload"));
        }
        if (size > MAX_FILE) {
            return ResponseEntity.status(413).body(Map.of("error", "too large"));
        }
        synchronized (partLocks.computeIfAbsent(id, k -> new Object())) {
            try {
                return receivePart(id, offset, size, decode(encodedName), decode(encodedBatch), request);
            } finally {
                partLocks.remove(id);
            }
        }
    }

    private ResponseEntity<?> receivePart(String id, long offset, long size, String name, String batch,
            HttpServletRequest request) throws IOException {
        Files.createDirectories(parts);
        Path part = parts.resolve(id + ".part");
        long held = Files.exists(part) ? Files.size(part) : 0;
        if (offset == 0 && held == 0) sweepStaleParts();
        if (offset != held) {
            return ResponseEntity.status(409).body(Map.of("received", held));
        }
        long room = Math.min(MAX_PART, size - held);
        try (var in = request.getInputStream();
                var out = Files.newOutputStream(part, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            byte[] buf = new byte[64 * 1024];
            long got = 0;
            for (int n; (n = in.read(buf)) != -1; ) {
                got += n;
                if (got > room) {
                    out.close();
                    Files.deleteIfExists(part);
                    return ResponseEntity.badRequest().body(Map.of("error", "slice longer than the file"));
                }
                out.write(buf, 0, n);
            }
        }
        held = Files.size(part);
        if (held < size) return ResponseEntity.ok(Map.of("received", held));

        String display = (batch == null || batch.isBlank()) ? UNLABELLED_NAME : batch.trim();
        String slug = slug(display);
        Path group = dir.resolve(slug);
        Files.createDirectories(group);
        // First upload under a batch name owns its spelling; later ones merge into it silently.
        Path labelFile = group.resolve(LABEL_FILE);
        if (!Files.exists(labelFile)) {
            Files.writeString(labelFile, display, StandardCharsets.UTF_8);
        }
        Path target;
        synchronized (this) {
            target = uniquePath(group, safeName(name));
            Files.move(part, target);
        }
        log.info("stored {}/{} ({} bytes)", slug, target.getFileName(), size);
        return ResponseEntity.ok(Map.of("done", true, "name", target.getFileName().toString(), "size", size,
                "slug", slug, "label", readLabel(group, slug)));
    }

    private static String decode(String s) {
        if (s == null) return null;
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }

    /** A part left behind by an upload nobody finished goes after a day. */
    private void sweepStaleParts() {
        Instant cutoff = Instant.now().minus(Duration.ofDays(1));
        try (var list = Files.list(parts)) {
            list.filter(p -> p.getFileName().toString().endsWith(".part")).forEach(p -> {
                try {
                    if (Files.getLastModifiedTime(p).toInstant().isBefore(cutoff)) Files.deleteIfExists(p);
                } catch (IOException e) {
                    log.warn("could not sweep {}", p.getFileName(), e);
                }
            });
        } catch (IOException e) {
            log.warn("could not sweep upload parts", e);
        }
    }

    /**
     * Relabels a group. Uploading under the wrong label is easy to do and was previously only
     * fixable by hand on the VPS.
     *
     * <p>If the new label slugs to a group that already exists, the two are merged — same rule as
     * uploading twice under one label, so relabelling can never produce two groups that display the
     * same name. If it slugs to the same directory, only the display spelling changes.
     */
    @RequiresPrivilege("media:edit")
    @PatchMapping("/api/media/{slug}")
    public ResponseEntity<?> relabel(@PathVariable String slug, @RequestBody Map<String, String> body)
            throws IOException {
        Path from = groupDir(slug);
        if (from == null || !Files.isDirectory(from)) return ResponseEntity.notFound().build();
        String raw = body.get("label");
        String display = (raw == null || raw.isBlank()) ? UNLABELLED_NAME : raw.trim();
        String target = slug(display);

        Path to = dir.resolve(target);
        boolean merged = false;
        if (!to.equals(from)) {
            if (Files.exists(to)) {
                for (Map<String, Object> f : filesIn(from)) {
                    String name = (String) f.get("name");
                    Files.move(from.resolve(name), uniquePath(to, name));
                }
                Files.deleteIfExists(from.resolve(LABEL_FILE));
                Files.delete(from);
                merged = true;
                log.info("merged group {} into {}", slug, target);
            } else {
                Files.move(from, to);
                log.info("renamed group {} -> {}", slug, target);
            }
        }
        // A rename must overwrite the sidecar — it travels with the directory, so leaving it alone
        // would move the files and keep displaying the old name. Merging is the exception: the
        // destination group already has a spelling and keeps it.
        if (!merged || !Files.exists(to.resolve(LABEL_FILE))) {
            Files.writeString(to.resolve(LABEL_FILE), display, StandardCharsets.UTF_8);
        }
        // The batch's files have moved under a new slug, so their thumbnails are filed under the
        // old one. Drop them rather than move them: regenerating is cheap and cannot go wrong.
        if (!to.equals(from)) thumbs.forget(slug, null);
        return ResponseEntity.ok(Map.of("slug", target, "label", readLabel(to, target)));
    }

    /** Most files one move takes: a whole batch picked at once, with room to spare. */
    static final int MAX_MOVE = 5000;

    /**
     * Moves chosen files into another batch, so some files of a batch (or of the unnamed ones) can get
     * a name of their own without renaming the whole batch. The body names the files as
     * {@code files: [{slug, name}]} (slug "" for loose top-level files) and where they go: a
     * {@code label}, which is slugged and merged like an upload's, or an exact {@code slug} (Undo
     * sends the batch a file came from, "" for the top level, with its label in case the batch has
     * to be made again). A name already taken there gets a new one, as on upload; the answer says
     * each file's name now, so Undo can find it. A batch left with no files goes.
     */
    @RequiresPrivilege("media:edit")
    @PostMapping("/api/media/move")
    public ResponseEntity<?> move(@RequestBody Map<String, Object> body) throws IOException {
        if (!(body.get("files") instanceof List<?> list) || list.isEmpty() || list.size() > MAX_MOVE) {
            return ResponseEntity.badRequest().body(Map.of("error", "no files"));
        }
        Object rawLabel = body.get("label");
        String display = rawLabel instanceof String l && !l.isBlank() ? l.trim() : UNLABELLED_NAME;
        Path to;
        String toSlug;
        if (body.get("slug") instanceof String exact) {
            toSlug = exact;
            to = exact.isEmpty() ? dir : groupDir(exact);
        } else {
            toSlug = slug(display);
            to = groupDir(toSlug);
        }
        if (to == null) return ResponseEntity.badRequest().body(Map.of("error", "bad batch"));

        List<String[]> wanted = new ArrayList<>();
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("name") instanceof String name)) {
                return ResponseEntity.badRequest().body(Map.of("error", "bad file"));
            }
            String from = m.get("slug") instanceof String sl ? sl : "";
            if (resolveInsideDir(from, name) == null) return ResponseEntity.badRequest().body(Map.of("error", "bad file"));
            wanted.add(new String[] {from, name});
        }

        List<Map<String, Object>> moved = new ArrayList<>();
        java.util.Set<String> left = new java.util.LinkedHashSet<>();
        synchronized (this) {
            Files.createDirectories(to);
            // The first spelling a batch gets is its name, as when it is first uploaded to.
            if (!to.equals(dir) && !Files.exists(to.resolve(LABEL_FILE))) {
                Files.writeString(to.resolve(LABEL_FILE), display, StandardCharsets.UTF_8);
            }
            for (String[] w : wanted) {
                Path src = resolveInsideDir(w[0], w[1]);
                // Already there, or gone since the page drew it: nothing to do.
                if (!Files.isRegularFile(src) || src.getParent().equals(to)) continue;
                Path dest = uniquePath(to, w[1]);
                Files.move(src, dest);
                thumbs.forget(w[0], w[1]);
                left.add(w[0]);
                moved.add(Map.of("from", Map.of("slug", w[0], "name", w[1]), "name", dest.getFileName().toString()));
            }
            for (String from : left) {
                Path g = from.isEmpty() ? null : groupDir(from);
                if (g != null && filesIn(g).isEmpty()) org.springframework.util.FileSystemUtils.deleteRecursively(g);
            }
        }
        log.info("moved {} files into {}", moved.size(), to.equals(dir) ? "(top level)" : toSlug);
        return ResponseEntity.ok(Map.of("slug", to.equals(dir) ? "" : toSlug,
                "label", to.equals(dir) ? UNLABELLED_NAME : readLabel(to, toSlug), "moved", moved));
    }

    /**
     * Deletes a whole group. Clearing a mistaken batch one file at a time was the only way before,
     * which for a hundred-file import is not a way.
     */
    @RequiresPrivilege("media:edit")
    @DeleteMapping("/api/media/group/{slug}")
    public ResponseEntity<?> deleteGroup(@PathVariable String slug) throws IOException {
        Path group = groupDir(slug);
        if (group == null || !Files.isDirectory(group)) return ResponseEntity.notFound().build();
        int n = 0;
        try (var s = Files.list(group)) {
            // Count what the caller could see, so the reported number matches the batch size they
            // were shown: the .label sidecar is bookkeeping, not one of their files.
            for (Path p : s.toList()) if (Files.isRegularFile(p) && !p.getFileName().toString().startsWith(".")) n++;
        }
        String undo;
        synchronized (this) {
            Path into = newTrashEntry(slug);
            Files.move(group, into.resolve("items"));
            undo = into.getFileName().toString();
        }
        thumbs.forget(slug, null);
        log.info("deleted group {} ({} files)", slug, n);
        return ResponseEntity.ok(Map.of("deleted", n, "undo", undo));
    }

    /**
     * A whole batch as one zip, to get its originals back out in one go. Written straight to the
     * response as it is read (no copy in memory or on disk), with no compression: photos and videos
     * are compressed already, and the VPS's four cores have better things to do. Synchronous on
     * purpose, so a long download is not cut off by the async request timeout.
     */
    @GetMapping("/api/media/group/{slug}/zip")
    public void zip(@PathVariable String slug, HttpServletResponse res) throws IOException {
        Path group = groupDir(slug);
        List<Path> files = new ArrayList<>();
        if (group != null && Files.isDirectory(group)) {
            try (var s = Files.list(group)) {
                s.filter(Files::isRegularFile)
                        .filter(p -> !p.getFileName().toString().startsWith("."))
                        .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                        .forEach(files::add);
            }
        }
        if (files.isEmpty()) {
            res.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        res.setContentType("application/zip");
        res.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename(readLabel(group, slug) + ".zip", StandardCharsets.UTF_8).build().toString());
        try (ZipOutputStream z = new ZipOutputStream(res.getOutputStream())) {
            z.setLevel(Deflater.NO_COMPRESSION);
            for (Path f : files) {
                ZipEntry e = new ZipEntry(f.getFileName().toString());
                e.setLastModifiedTime(Files.getLastModifiedTime(f));
                z.putNextEntry(e);
                Files.copy(f, z);
                z.closeEntry();
            }
        }
        log.info("zipped group {} ({} files)", slug, files.size());
    }

    /** Resolves a group directory, refusing anything that is not a direct child of the library. */
    private Path groupDir(String slug) {
        if (slug == null || slug.isBlank() || slug.startsWith(".")) return null;
        Path p = dir.resolve(slug).normalize();
        return p.startsWith(dir) && dir.equals(p.getParent()) ? p : null;
    }

    /** Groups, each with its files. Drives both the library view and the label hint. */
    @GetMapping("/api/media")
    public ResponseEntity<?> list() throws IOException {
        List<Map<String, Object>> groups = new ArrayList<>();
        try (var s = Files.list(dir)) {
            for (Path p : s.sorted().toList()) {
                // .thumbs holds derived data, not someone's files.
                if (Files.isDirectory(p) && !p.getFileName().toString().startsWith(".")) {
                    Map<String, Object> g = describe(p, p.getFileName().toString());
                    if (g != null) groups.add(g);
                }
            }
        }
        // Anything sitting loose at the top level predates labelling; surface it rather than hide it.
        List<Map<String, Object>> loose = filesIn(dir);
        if (!loose.isEmpty()) {
            Map<String, Object> g = new LinkedHashMap<>();
            g.put("slug", "");
            g.put("label", UNLABELLED_NAME);
            g.put("count", loose.size());
            g.put("bytes", loose.stream().mapToLong(f -> (long) f.get("size")).sum());
            g.put("modified", newest(loose));
            g.put("files", loose);
            groups.add(g);
        }
        groups.sort(Comparator.comparing((Map<String, Object> g) -> (String) g.get("label")));
        // Long videos say whether their smaller copies are ready (and which), so the player can offer them.
        for (Map<String, Object> g : groups) {
            String slug = (String) g.get("slug");
            Path in = slug.isEmpty() ? dir : dir.resolve(slug);
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> files = (List<Map<String, Object>>) g.get("files");
            for (Map<String, Object> f : files) {
                String name = (String) f.get("name");
                if (!Streams.isVideo(name)) continue;
                Map<String, Object> s = streams.describe(in.resolve(name));
                if (s != null) f.put("stream", s);
            }
        }
        return ResponseEntity.ok(Map.of("groups", groups));
    }

    private Map<String, Object> describe(Path group, String slug) throws IOException {
        List<Map<String, Object>> files = filesIn(group);
        if (files.isEmpty()) return null;
        Map<String, Object> g = new LinkedHashMap<>();
        g.put("slug", slug);
        g.put("label", readLabel(group, slug));
        g.put("count", files.size());
        g.put("bytes", files.stream().mapToLong(f -> (long) f.get("size")).sum());
        // Newest file in the batch, so the page can offer a "recent first" ordering without
        // stat-ing every file again in the browser.
        g.put("modified", newest(files));
        g.put("files", files);
        return g;
    }

    private static String newest(List<Map<String, Object>> files) {
        return files.stream()
                .map(f -> (String) f.get("modified"))
                .max(Comparator.naturalOrder())
                .orElse("");
    }

    private static List<Map<String, Object>> filesIn(Path d) throws IOException {
        try (var s = Files.list(d)) {
            List<Map<String, Object>> out = new ArrayList<>();
            s.filter(Files::isRegularFile)
                    .filter(p -> !p.getFileName().toString().startsWith("."))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(p -> {
                        try {
                            Map<String, Object> m = new LinkedHashMap<>();
                            m.put("name", p.getFileName().toString());
                            m.put("size", Files.size(p));
                            m.put("modified", Files.getLastModifiedTime(p).toInstant().toString());
                            out.add(m);
                        } catch (IOException ignored) {
                            // a file removed mid-listing simply drops out
                        }
                    });
            return out;
        }
    }

    private static String readLabel(Path group, String fallback) {
        try {
            Path f = group.resolve(LABEL_FILE);
            if (Files.isRegularFile(f)) {
                String s = Files.readString(f, StandardCharsets.UTF_8).trim();
                // Batches made before the name had a capital still hold the lowercase spelling.
                if (!s.isBlank()) return s.equals(UNLABELLED) ? UNLABELLED_NAME : s;
            }
        } catch (IOException ignored) {
            // fall through to the slug, which is always readable
        }
        return UNLABELLED.equals(fallback) ? UNLABELLED_NAME : fallback;
    }

    /**
     * Content-Length is deliberately not set here. Spring MVC turns a {@code Resource} return value
     * into a 206 with {@code Accept-Ranges: bytes} when the request carries a Range header, and it
     * writes the length itself — Safari will not play a video at all without that, since it seeks
     * before it plays.
     */
    @GetMapping({"/api/media/{slug}/{name}", "/api/media/{name}"})
    public ResponseEntity<Resource> get(
            @PathVariable(required = false) String slug,
            @PathVariable String name,
            @RequestParam(value = "download", required = false) String download,
            @RequestParam(value = "v", required = false) String v)
            throws IOException {
        Path p = resolveInsideDir(slug, name);
        if (p == null || !Files.isRegularFile(p)) return ResponseEntity.notFound().build();
        ResponseEntity.BodyBuilder res = ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, probe(p));
        if (v != null) res.header(HttpHeaders.CACHE_CONTROL, KEEP);
        if (download != null) {
            // Without this a phone opens the video in a player instead of saving it, and the whole
            // point of keeping originals is being able to get them back out.
            res.header(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=\"" + p.getFileName() + "\"");
        }
        return res.body(new FileSystemResource(p));
    }

    /**
     * The smaller copies of a long video, as HLS: the list of sizes, each size's list of pieces, and the pieces.
     * The key names the video's content, so a piece never changes once made: the phone may keep it.
     */
    @GetMapping({"/api/stream/{key}/{name}", "/api/stream/{key}/{level}/{name}"})
    public ResponseEntity<Resource> stream(
            @PathVariable String key,
            @PathVariable(required = false) String level,
            @PathVariable String name) {
        Path f = streams.file(key, level, name);
        if (f == null) return ResponseEntity.notFound().build();
        boolean list = name.endsWith(".m3u8");
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, list ? "application/vnd.apple.mpegurl" : "video/mp2t")
                .header(HttpHeaders.CACHE_CONTROL, KEEP)
                .body(new FileSystemResource(f));
    }

    /**
     * A small stand-in for a file, for the library grid.
     *
     * <p>The grid used to point straight at the originals, so opening the page downloaded every
     * photograph in the library at full size to paint them at 158 points wide. Clicking still opens
     * the original — that is the only place a full-size file is fetched now.
     *
     * <p>Anything the server cannot decode (HEIC, WebP, AVIF, video) is handed back whole, so a
     * format Java does not read but the browser does still shows a picture rather than a gap.
     */
    @GetMapping({"/api/thumb/{slug}/{name}", "/api/thumb/{name}"})
    public ResponseEntity<Resource> thumb(
            @PathVariable(required = false) String slug, @PathVariable String name,
            @RequestParam(value = "v", required = false) String v)
            throws IOException {
        Path p = resolveInsideDir(slug, name);
        if (p == null || !Files.isRegularFile(p)) return ResponseEntity.notFound().build();
        Path t = thumbs.of(p, slug == null ? "" : slug, name);
        ResponseEntity.BodyBuilder res = ResponseEntity.ok();
        if (v != null) res.header(HttpHeaders.CACHE_CONTROL, KEEP);
        // A PDF with no page picture has nothing an <img> could show; the page then draws its plain document tile.
        if (t == null && Thumbnails.isPdf(name)) return ResponseEntity.notFound().build();
        if (t == null) {
            return res.header(HttpHeaders.CONTENT_TYPE, probe(p)).body(new FileSystemResource(p));
        }
        return res.header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_JPEG_VALUE).body(new FileSystemResource(t));
    }

    @RequiresPrivilege("media:edit")
    @DeleteMapping({"/api/media/{slug}/{name}", "/api/media/{name}"})
    public ResponseEntity<?> delete(
            @PathVariable(required = false) String slug, @PathVariable String name)
            throws IOException {
        Path p = resolveInsideDir(slug, name);
        if (p == null || !Files.isRegularFile(p)) return ResponseEntity.notFound().build();
        String undo;
        synchronized (this) {
            Path into = newTrashEntry(slug == null ? "" : slug);
            Path items = Files.createDirectories(into.resolve("items"));
            Files.move(p, items.resolve(p.getFileName().toString()));
            undo = into.getFileName().toString();
        }
        thumbs.forget(slug == null ? "" : slug, name);
        log.info("deleted {}", dir.relativize(p));
        return ResponseEntity.ok(Map.of("undo", undo));
    }

    /** Puts a delete back: every file returns to its batch, beside anything uploaded there since. */
    @RequiresPrivilege("media:edit")
    @PostMapping("/api/trash/{id}/restore")
    public ResponseEntity<?> restore(@PathVariable String id) throws IOException {
        if (!UPLOAD_ID.matcher(id).matches()) return ResponseEntity.badRequest().build();
        Path entry = trash.resolve(id);
        Path items = entry.resolve("items");
        if (!Files.isDirectory(items)) return ResponseEntity.notFound().build();
        String slug = Files.readString(entry.resolve(".slug")).trim();
        Path target = slug.isEmpty() ? dir : groupDir(slug);
        if (target == null) return ResponseEntity.badRequest().build();
        int n = 0;
        synchronized (this) {
            Files.createDirectories(target);
            try (var s = Files.list(items)) {
                for (Path f : s.toList()) {
                    if (!Files.isRegularFile(f)) continue;
                    String name = f.getFileName().toString();
                    if (name.equals(LABEL_FILE)) {
                        // A batch made again under the same name since keeps the name it has now.
                        if (!Files.exists(target.resolve(LABEL_FILE))) Files.move(f, target.resolve(LABEL_FILE));
                        continue;
                    }
                    if (name.startsWith(".")) continue;
                    Files.move(f, uniquePath(target, name));
                    n++;
                }
            }
            org.springframework.util.FileSystemUtils.deleteRecursively(entry);
        }
        log.info("restored {} files into {}", n, slug.isEmpty() ? "(top level)" : slug);
        return ResponseEntity.ok(Map.of("restored", n, "slug", slug));
    }

    /**
     * What was deleted in the last week and can still be put back, newest first. Before, the only way back was the Undo
     * on the message right after a delete, gone after seven seconds; the files sat a week in the trash out of reach.
     */
    @GetMapping("/api/trash")
    public ResponseEntity<?> trashList() throws IOException {
        sweepTrash();
        List<Map<String, Object>> out = new ArrayList<>();
        try (var s = Files.list(trash)) {
            for (Path e : s.toList()) {
                Path items = e.resolve("items"), slugFile = e.resolve(".slug");
                if (!Files.isDirectory(items) || !Files.isRegularFile(slugFile)) continue;
                List<Map<String, Object>> files = filesIn(items);
                if (files.isEmpty()) continue;
                String slug = Files.readString(slugFile).trim();
                Instant at = Files.getLastModifiedTime(slugFile).toInstant();
                // The batch's name: kept with a deleted batch, else the batch's own while it still exists.
                Path home = slug.isEmpty() ? null : groupDir(slug);
                String batch = slug.isEmpty() ? UNLABELLED_NAME
                        : Files.isRegularFile(items.resolve(LABEL_FILE)) ? readLabel(items, slug)
                        : home != null && Files.isDirectory(home) ? readLabel(home, slug) : readLabel(items, slug);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", e.getFileName().toString());
                m.put("batch", batch);
                m.put("count", files.size());
                m.put("bytes", files.stream().mapToLong(f -> (long) f.get("size")).sum());
                m.put("first", files.get(0).get("name"));
                m.put("deleted", at.toString());
                m.put("until", at.plus(TRASH_KEEP).toString());
                out.add(m);
            }
        }
        out.sort(Comparator.comparing((Map<String, Object> m) -> (String) m.get("deleted")).reversed());
        return ResponseEntity.ok(Map.of("entries", out));
    }

    private Path newTrashEntry(String slug) throws IOException {
        sweepTrash();
        Path into = trash.resolve(java.util.HexFormat.of().formatHex(randomBytes()));
        Files.createDirectories(into);
        Files.writeString(into.resolve(".slug"), slug);
        return into;
    }

    private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

    private static byte[] randomBytes() {
        byte[] b = new byte[16];
        RANDOM.nextBytes(b);
        return b;
    }

    /**
     * Deletes for good whatever has sat in the trash longer than a week. Runs every hour as well as on each delete: before,
     * it ran only when someone deleted or opened the trash, so a quiet week left files on disk past the date the page gave.
     */
    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${app.media.trash-sweep:PT1H}", initialDelayString = "${app.media.trash-sweep:PT1H}")
    synchronized void sweepTrash() {
        java.time.Instant cutoff = Instant.now().minus(TRASH_KEEP);
        try (var s = Files.list(trash)) {
            for (Path e : s.toList()) {
                try {
                    if (Files.getLastModifiedTime(e.resolve(".slug")).toInstant().isBefore(cutoff)) {
                        org.springframework.util.FileSystemUtils.deleteRecursively(e);
                        log.info("emptied trash entry {}", e.getFileName());
                    }
                } catch (IOException ex) {
                    // no .slug: not one of ours, or half-written; leave it
                }
            }
        } catch (IOException e) {
            log.warn("trash sweep failed: {}", e.toString());
        }
    }

    private static String probe(Path p) {
        String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
        if (n.endsWith(".png")) return "image/png";
        if (n.endsWith(".webp")) return "image/webp";
        if (n.endsWith(".gif")) return "image/gif";
        if (n.endsWith(".avif")) return "image/avif";
        if (n.endsWith(".heic") || n.endsWith(".heif")) return "image/heic";
        if (n.endsWith(".jpg") || n.endsWith(".jpeg")) return "image/jpeg";
        // A phone hands over .mov (iOS) or .mp4 (Android); the rest are here so a stray file still
        // plays rather than downloading as an octet-stream.
        if (n.endsWith(".mp4") || n.endsWith(".m4v")) return "video/mp4";
        if (n.endsWith(".mov")) return "video/quicktime";
        if (n.endsWith(".webm")) return "video/webm";
        if (n.endsWith(".mkv")) return "video/x-matroska";
        if (n.endsWith(".3gp")) return "video/3gpp";
        if (n.endsWith(".avi")) return "video/x-msvideo";
        if (n.endsWith(".pdf")) return "application/pdf";
        return MediaType.APPLICATION_OCTET_STREAM_VALUE;
    }

    /**
     * Guards against a name that walks out of the library (../, absolute paths, a nested path). Both
     * segments are re-sanitised on the way in rather than trusted from the URL. Returns null rather
     * than throwing so callers answer 404 to anything that tries.
     */
    private Path resolveInsideDir(String slug, String name) {
        // Dotfiles are bookkeeping (.label holds the display spelling): hidden from the listing, so
        // they must not be fetchable or deletable through it either.
        if (name == null || name.startsWith(".")) return null;
        Path base = dir;
        if (slug != null && !slug.isBlank()) {
            // Dot folders (.trash, .thumbs, .spool) are the library's own bookkeeping, not batches.
            if (slug.startsWith(".")) return null;
            base = dir.resolve(slug).normalize();
            if (!base.startsWith(dir) || !base.getParent().equals(dir)) return null;
        }
        Path p = base.resolve(name).normalize();
        return p.startsWith(base) && p.getParent().equals(base) ? p : null;
    }

    /** Keeps the original stem so the file is still recognisable, minus anything path-shaped. */
    private static String safeName(String original) {
        String base = (original == null || original.isBlank()) ? "file" : original;
        base = base.replace('\\', '/');
        base = base.substring(base.lastIndexOf('/') + 1);
        base = base.replaceAll("[^A-Za-z0-9._-]", "_");
        while (base.startsWith(".")) base = base.substring(1);
        return base.isBlank() ? "file" : base;
    }

    /** "Garden shed" and "garden Shed" must land in the same group, so: slug both. */
    static String slug(String label) {
        String s = label.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-");
        s = s.replaceAll("^-+|-+$", "");
        if (s.length() > 60) s = s.substring(0, 60).replaceAll("-+$", "");
        return s.isBlank() ? UNLABELLED : s;
    }

    /** Never overwrite an earlier upload — a second IMG_1234.jpg lands beside the first. */
    private Path uniquePath(Path group, String name) {
        Path p = group.resolve(name);
        if (!Files.exists(p)) return p;
        int dot = name.lastIndexOf('.');
        String stem = dot > 0 ? name.substring(0, dot) : name;
        String ext = dot > 0 ? name.substring(dot) : "";
        String stamp = String.valueOf(Instant.now().getEpochSecond());
        for (int i = 0; ; i++) {
            Path c = group.resolve(stem + "-" + stamp + (i == 0 ? "" : "-" + i) + ext);
            if (!Files.exists(c)) return c;
        }
    }
}
