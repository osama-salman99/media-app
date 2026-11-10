package work.osmosis.mediaapp;

import eu.osmosis.auth.core.RequiresPrivilege;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

/**
 * The library itself: files on disk, grouped into named batches, served back byte-for-byte.
 *
 * <p>Nothing is resized, re-encoded or stripped. That is the entire point — a photo that has been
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

    /** Holds the label as typed, so the display name survives slugging. */
    private static final String LABEL_FILE = ".label";

    /** Where thumbnails live: derived data, hidden from the listing, safe to delete at any time. */
    private static final String THUMB_DIR = ".thumbs";

    /** Sits in the service's working directory, so it survives a redeploy (only the jar is swapped). */
    private final Path dir;

    private final Thumbnails thumbs;

    public MediaController(
            @Value("${app.media.dir:./media}") String dir,
            @Value("${spring.servlet.multipart.location:}") String spoolDir)
            throws IOException {
        this.dir = Path.of(dir).toAbsolutePath().normalize();
        Files.createDirectories(this.dir);
        // Tomcat throws "uploadLocationInvalid" rather than creating a missing spool directory, and
        // it only finds out mid-upload. Create it at startup so a failure is a boot failure.
        if (!spoolDir.isBlank()) {
            Path spool = Path.of(spoolDir).toAbsolutePath().normalize();
            Files.createDirectories(spool);
            log.info("multipart spool at {}", spool);
        }
        this.thumbs = new Thumbnails(this.dir.resolve(THUMB_DIR));
        log.info("media library at {}", this.dir);
    }

    @RequiresPrivilege("media:edit")
    @PostMapping(value = "/api/media", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> upload(
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam(value = "label", required = false) String label)
            throws IOException {
        String display = (label == null || label.isBlank()) ? UNLABELLED : label.trim();
        String slug = slug(display);
        Path group = dir.resolve(slug);
        Files.createDirectories(group);
        // First upload under a label owns the display spelling; later ones merge into it silently,
        // which is the whole point of the label.
        Path labelFile = group.resolve(LABEL_FILE);
        if (!Files.exists(labelFile)) {
            Files.writeString(labelFile, display, StandardCharsets.UTF_8);
        }

        List<Map<String, Object>> saved = new ArrayList<>();
        for (MultipartFile f : files) {
            if (f.isEmpty()) continue;
            Path target = uniquePath(group, safeName(f.getOriginalFilename()));
            try (var in = f.getInputStream()) {
                Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            }
            log.info("stored {}/{} ({} bytes)", slug, target.getFileName(), f.getSize());
            saved.add(Map.of("name", target.getFileName().toString(), "size", f.getSize()));
        }
        return ResponseEntity.ok(Map.of("label", readLabel(group, slug), "slug", slug, "saved", saved));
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
        String display = (raw == null || raw.isBlank()) ? UNLABELLED : raw.trim();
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
            for (Path p : s.toList()) {
                if (!Files.isRegularFile(p)) continue;
                Files.delete(p);
                // Count what the caller could see, so the reported number matches the batch size
                // they were shown — the .label sidecar is bookkeeping, not one of their files.
                if (!p.getFileName().toString().startsWith(".")) n++;
            }
        }
        // A subdirectory would have survived the loop, so deleting the group itself is allowed to
        // fail rather than being forced.
        try {
            Files.delete(group);
        } catch (IOException e) {
            log.warn("group {} not empty after delete: {}", slug, e.toString());
        }
        thumbs.forget(slug, null);
        log.info("deleted group {} ({} files)", slug, n);
        return ResponseEntity.ok(Map.of("deleted", n));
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
            g.put("label", UNLABELLED);
            g.put("count", loose.size());
            g.put("bytes", loose.stream().mapToLong(f -> (long) f.get("size")).sum());
            g.put("modified", newest(loose));
            g.put("files", loose);
            groups.add(g);
        }
        groups.sort(Comparator.comparing((Map<String, Object> g) -> (String) g.get("label")));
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
                if (!s.isBlank()) return s;
            }
        } catch (IOException ignored) {
            // fall through to the slug, which is always readable
        }
        return fallback;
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
            @RequestParam(value = "download", required = false) String download)
            throws IOException {
        Path p = resolveInsideDir(slug, name);
        if (p == null || !Files.isRegularFile(p)) return ResponseEntity.notFound().build();
        ResponseEntity.BodyBuilder res = ResponseEntity.ok().header(HttpHeaders.CONTENT_TYPE, probe(p));
        if (download != null) {
            // Without this a phone opens the video in a player instead of saving it, and the whole
            // point of keeping originals is being able to get them back out.
            res.header(HttpHeaders.CONTENT_DISPOSITION,
                    "attachment; filename=\"" + p.getFileName() + "\"");
        }
        return res.body(new FileSystemResource(p));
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
            @PathVariable(required = false) String slug, @PathVariable String name)
            throws IOException {
        Path p = resolveInsideDir(slug, name);
        if (p == null || !Files.isRegularFile(p)) return ResponseEntity.notFound().build();
        Path t = thumbs.of(p, slug == null ? "" : slug, name);
        if (t == null) {
            return ResponseEntity.ok()
                    .header(HttpHeaders.CONTENT_TYPE, probe(p))
                    .body(new FileSystemResource(p));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, MediaType.IMAGE_JPEG_VALUE)
                .body(new FileSystemResource(t));
    }

    @RequiresPrivilege("media:edit")
    @DeleteMapping({"/api/media/{slug}/{name}", "/api/media/{name}"})
    public ResponseEntity<Void> delete(
            @PathVariable(required = false) String slug, @PathVariable String name)
            throws IOException {
        Path p = resolveInsideDir(slug, name);
        if (p == null || !Files.isRegularFile(p)) return ResponseEntity.notFound().build();
        Files.delete(p);
        thumbs.forget(slug == null ? "" : slug, name);
        log.info("deleted {}", dir.relativize(p));
        return ResponseEntity.noContent().build();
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
