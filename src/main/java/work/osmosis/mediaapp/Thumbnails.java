package work.osmosis.mediaapp;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Iterator;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Small stand-ins for the originals, so the library page can show a hundred photographs without
 * downloading a hundred photographs.
 *
 * <p>A grid cell is at most 158 points wide. Handing it a 12-megapixel original means the phone
 * fetches four megabytes and throws away 99% of the pixels, and it does that once per file — which
 * is what made the page take a minute to fill in. A thumbnail is about forty kilobytes.
 *
 * <p>Thumbnails are cached on disk beside the library and regenerated whenever the original is
 * newer, so the cost is paid once per file rather than once per page view. They are derived data:
 * deleting the cache directory is always safe.
 *
 * <p>The originals themselves are never touched. Clicking a thumbnail still opens the real file.
 */
final class Thumbnails {

    private static final Logger log = LoggerFactory.getLogger(Thumbnails.class);

    /** Longest edge, in pixels. Covers the largest grid cell on a 3× phone screen. */
    private static final int MAX_EDGE = 480;

    private static final float QUALITY = 0.78f;

    /**
     * Decoding is the expensive part — a full-frame photo is tens of megabytes of heap while it is
     * being scaled, and a small server is memory-tight. Two at a time keeps a first page load quick
     * without letting a hundred-file batch decode a hundred photographs at once.
     */
    private static final Semaphore DECODERS = new Semaphore(2);

    /** What the JDK can actually decode. No WebP, no AVIF, and no HEIC — those are served whole. */
    private static boolean convertible(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".jpg")
                || n.endsWith(".jpeg")
                || n.endsWith(".png")
                || n.endsWith(".gif")
                || n.endsWith(".bmp")
                || n.endsWith(".tif")
                || n.endsWith(".tiff");
    }

    /**
     * A PDF's first page, drawn larger than a photo's thumbnail: the same picture fills the viewer as a preview of the
     * page, and type stays readable there. About 60 KB each.
     */
    private static final int PAGE_EDGE = 720;

    static boolean isPdf(String name) {
        return name.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    private final Path cacheRoot;

    Thumbnails(Path cacheRoot) throws IOException {
        this.cacheRoot = cacheRoot;
        Files.createDirectories(cacheRoot);
        // ImageIO's disk cache lands in java.io.tmpdir, which is a RAM-backed filesystem here: it
        // would charge every decode to this service's memory budget twice over. Every stream below
        // is opened on a File instead, which seeks on disk and buffers nothing.
        ImageIO.setUseCache(false);
        // PDFBox lists the system's fonts once and keeps the list in a file; it goes with the other derived data
        // here rather than in the service user's home folder.
        if (System.getProperty("pdfbox.fontcache") == null) {
            System.setProperty("pdfbox.fontcache", cacheRoot.toString());
        }
        log.info("thumbnail cache at {}", cacheRoot);
    }

    /**
     * The thumbnail for a file, generating it if it is missing or older than the original.
     *
     * @return the cached JPEG, or null if this file is not something the JDK can decode — the
     *     caller then serves the original, which is the honest answer for a format the server
     *     cannot read but the browser can.
     */
    Path of(Path source, String slug, String name) throws IOException {
        boolean pdf = isPdf(name);
        if (!convertible(name) && !pdf) return null;
        Path cached =
                cacheRoot.resolve(slug.isBlank() ? "_" : slug).resolve(name + ".jpg").normalize();
        // The caller has already refused anything path-shaped, but the cache is a second filesystem
        // and gets its own check rather than inheriting someone else's.
        if (!cached.startsWith(cacheRoot)) return null;
        // A PDF that could not be drawn (locked with a password, damaged) is remembered, so it is not tried again
        // on every page view; a newer copy of the file gets a fresh try.
        Path none = cached.resolveSibling(name + ".none");
        if (pdf && Files.isRegularFile(none)
                && Files.getLastModifiedTime(none).compareTo(Files.getLastModifiedTime(source)) >= 0) {
            return null;
        }
        if (Files.isRegularFile(cached)
                && Files.getLastModifiedTime(cached).compareTo(Files.getLastModifiedTime(source))
                        >= 0) {
            return cached;
        }
        try {
            DECODERS.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        try {
            // Another request may have generated it while this one waited for a decoder.
            if (Files.isRegularFile(cached)
                    && Files.getLastModifiedTime(cached).compareTo(Files.getLastModifiedTime(source))
                            >= 0) {
                return cached;
            }
            if (!pdf) return generate(source, cached);
            Path made = page(source, cached);
            if (made == null) {
                Files.createDirectories(none.getParent());
                Files.writeString(none, "");
            }
            return made;
        } finally {
            DECODERS.release();
        }
    }

    /** Drops a file's thumbnail, or a whole batch's. Best effort: a miss just costs a regeneration. */
    void forget(String slug, String name) {
        Path p = cacheRoot.resolve(slug.isBlank() ? "_" : slug);
        try {
            if (name != null) {
                Files.deleteIfExists(p.resolve(name + ".jpg"));
                Files.deleteIfExists(p.resolve(name + ".none"));
                return;
            }
            if (!Files.isDirectory(p)) return;
            try (var s = Files.walk(p)) {
                s.sorted(java.util.Comparator.reverseOrder()).forEach(f -> {
                    try {
                        Files.deleteIfExists(f);
                    } catch (IOException ignored) {
                        // derived data; a leftover costs disk, not correctness
                    }
                });
            }
        } catch (IOException ignored) {
            // as above
        }
    }

    /**
     * Draws page one of a PDF. The file is read from disk as it is needed and anything PDFBox has to hold on to
     * goes to temporary files, not the heap (this service runs in 256 MB); pictures inside the page are read at
     * the size they are drawn, not at full resolution.
     */
    private Path page(Path source, Path cached) throws IOException {
        BufferedImage img;
        try (PDDocument doc =
                Loader.loadPDF(source.toFile(), "", null, null, IOUtils.createTempFileOnlyStreamCache())) {
            if (doc.getNumberOfPages() == 0) return null;
            PDRectangle box = doc.getPage(0).getCropBox();
            float longest = Math.max(box.getWidth(), box.getHeight());
            if (!(longest > 0)) return null;
            float scale = Math.min(4f, PAGE_EDGE / longest);
            PDFRenderer renderer = new PDFRenderer(doc);
            renderer.setSubsamplingAllowed(true);
            img = renderer.renderImage(0, scale, ImageType.RGB);
        } catch (IOException | RuntimeException e) {
            log.warn("no page picture for {}: {}", source.getFileName(), e.toString());
            return null;
        }
        return store(img, cached);
    }

    private Path generate(Path source, Path cached) throws IOException {
        BufferedImage small;
        // On the file, not on an InputStream: a stream would be read through a memory cache that
        // holds the whole photograph, and this service runs in 256 MB of heap.
        try (ImageInputStream iis = ImageIO.createImageInputStream(source.toFile())) {
            Iterator<ImageReader> readers = ImageIO.getImageReaders(iis);
            if (!readers.hasNext()) return null;
            ImageReader reader = readers.next();
            try {
                reader.setInput(iis, true, true);
                int w = reader.getWidth(0);
                int h = reader.getHeight(0);
                ImageReadParam param = reader.getDefaultReadParam();
                // Read every nth pixel rather than the whole frame: a 12-megapixel photo becomes a
                // one-megapixel decode, which is the difference between 48 MB of heap and 4 MB.
                int step = Math.max(1, Math.min(w, h) / MAX_EDGE);
                if (step > 1) param.setSourceSubsampling(step, step, 0, 0);
                BufferedImage raw = reader.read(0, param);
                small = fit(raw, MAX_EDGE);
                raw.flush();
            } finally {
                reader.dispose();
            }
        } catch (IOException | RuntimeException e) {
            // A truncated or unusual file is not worth failing a page load over.
            log.warn("no thumbnail for {}: {}", source.getFileName(), e.toString());
            return null;
        }

        return store(turnUpright(small, orientation(source)), cached);
    }

    private static Path store(BufferedImage small, Path cached) throws IOException {
        Files.createDirectories(cached.getParent());
        // Write beside the target and move into place, so a half-written file is never served and
        // two requests racing on the same photo cannot produce a torn one.
        Path tmp = Files.createTempFile(cached.getParent(), ".part-", ".jpg");
        try {
            writeJpeg(small, tmp);
            Files.move(tmp, cached, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
            small.flush();
        }
        return cached;
    }

    private static void writeJpeg(BufferedImage img, Path to) throws IOException {
        ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(to.toFile())) {
            writer.setOutput(ios);
            ImageWriteParam p = writer.getDefaultWriteParam();
            p.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
            p.setCompressionQuality(QUALITY);
            writer.write(null, new IIOImage(img, null, null), p);
        } finally {
            writer.dispose();
        }
    }

    /** Scales the longest edge down to {@code max}, on an opaque canvas so PNG alpha is not black. */
    private static BufferedImage fit(BufferedImage src, int max) {
        int w = src.getWidth();
        int h = src.getHeight();
        double scale = Math.min(1.0, (double) max / Math.max(w, h));
        int tw = Math.max(1, (int) Math.round(w * scale));
        int th = Math.max(1, (int) Math.round(h * scale));
        BufferedImage out = new BufferedImage(tw, th, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setColor(java.awt.Color.WHITE);
        g.fillRect(0, 0, tw, th);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.drawImage(src, 0, 0, tw, th, null);
        g.dispose();
        return out;
    }

    /**
     * Phones do not rotate the pixels when you turn the camera; they write which way is up into the
     * file and leave it to the reader. Browsers honour that tag, and Java ignores it — so without
     * this every photo taken in portrait would hang sideways in the grid and upright in the viewer.
     */
    private static BufferedImage turnUpright(BufferedImage img, int orientation) {
        if (orientation <= 1 || orientation > 8) return img;
        int w = img.getWidth();
        int h = img.getHeight();
        boolean swap = orientation >= 5;
        AffineTransform t = new AffineTransform();
        switch (orientation) {
            case 2 -> { t.scale(-1, 1); t.translate(-w, 0); }
            case 3 -> { t.translate(w, h); t.rotate(Math.PI); }
            case 4 -> { t.scale(1, -1); t.translate(0, -h); }
            case 5 -> { t.rotate(-Math.PI / 2); t.scale(-1, 1); }
            case 6 -> { t.translate(h, 0); t.rotate(Math.PI / 2); }
            case 7 -> { t.scale(-1, 1); t.translate(-h, 0); t.translate(0, w); t.rotate(-Math.PI / 2); }
            case 8 -> { t.translate(0, w); t.rotate(-Math.PI / 2); }
            default -> { return img; }
        }
        BufferedImage out =
                new BufferedImage(swap ? h : w, swap ? w : h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
        g.drawImage(img, t, null);
        g.dispose();
        img.flush();
        return out;
    }

    /**
     * Reads the EXIF orientation tag straight out of the file's first APP1 segment: 1 means upright
     * and is what anything without the tag gets. Written by hand rather than pulled in as a library
     * because it is one tag, and this is the whole of it.
     */
    static int orientation(Path p) {
        byte[] head;
        try (InputStream in = Files.newInputStream(p)) {
            head = in.readNBytes(128 * 1024);
        } catch (IOException e) {
            return 1;
        }
        if (head.length < 12 || u8(head, 0) != 0xFF || u8(head, 1) != 0xD8) return 1; // not a JPEG
        int i = 2;
        while (i + 4 < head.length) {
            if (u8(head, i) != 0xFF) return 1;
            int marker = u8(head, i + 1);
            if (marker == 0xD8 || marker == 0x01 || (marker >= 0xD0 && marker <= 0xD7)) {
                i += 2;
                continue;
            }
            if (marker == 0xDA || marker == 0xD9) return 1; // image data begins; no EXIF found
            int len = (u8(head, i + 2) << 8) | u8(head, i + 3);
            if (len < 2) return 1;
            int seg = i + 4;
            if (marker == 0xE1 && seg + 6 <= head.length && head[seg] == 'E' && head[seg + 1] == 'x'
                    && head[seg + 2] == 'i' && head[seg + 3] == 'f') {
                return exifOrientation(head, seg + 6, Math.min(head.length, i + 2 + len));
            }
            i += 2 + len;
        }
        return 1;
    }

    /** Walks the TIFF header and first directory the EXIF segment carries, looking for tag 0x0112. */
    private static int exifOrientation(byte[] b, int tiff, int end) {
        if (tiff + 8 > end) return 1;
        boolean big = u8(b, tiff) == 'M';
        int ifd = tiff + (int) num(b, tiff + 4, 4, big);
        if (ifd + 2 > end) return 1;
        int count = (int) num(b, ifd, 2, big);
        for (int e = 0; e < count; e++) {
            int entry = ifd + 2 + e * 12;
            if (entry + 12 > end) return 1;
            if (num(b, entry, 2, big) == 0x0112) {
                int v = (int) num(b, entry + 8, 2, big);
                return v >= 1 && v <= 8 ? v : 1;
            }
        }
        return 1;
    }

    private static int u8(byte[] b, int i) {
        return b[i] & 0xFF;
    }

    private static long num(byte[] b, int i, int len, boolean big) {
        long v = 0;
        for (int k = 0; k < len; k++) {
            v |= (long) u8(b, i + (big ? k : len - 1 - k)) << (8 * (len - 1 - k));
        }
        return v;
    }
}
