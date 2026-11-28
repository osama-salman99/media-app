package work.osmosis.mediaapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import javax.imageio.ImageIO;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A PDF in the library shows its first page in the grid, instead of a grey tile that only says "PDF". */
class PdfThumbnailTest {

    @TempDir Path dir;

    @Test
    void aPdfGetsAPictureOfItsFirstPage() throws Exception {
        Path pdf = dir.resolve("letter.pdf");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                // A black band across the top quarter of the page, on the white paper.
                cs.setNonStrokingColor(0f, 0f, 0f);
                cs.addRect(0, PDRectangle.A4.getHeight() * 0.75f, PDRectangle.A4.getWidth(), PDRectangle.A4.getHeight() * 0.25f);
                cs.fill();
            }
            doc.addPage(new PDPage(PDRectangle.A4));
            doc.save(pdf.toFile());
        }

        Thumbnails thumbs = new Thumbnails(dir.resolve(".thumbs"));
        Path t = thumbs.of(pdf, "letters", "letter.pdf");

        assertNotNull(t, "a PDF should get a page picture");
        BufferedImage img = ImageIO.read(t.toFile());
        assertEquals(720, img.getHeight(), "the page's long side is drawn at 720 px");
        assertTrue(img.getWidth() < img.getHeight(), "an A4 page stays upright");
        assertTrue(luma(img, img.getWidth() / 2, img.getHeight() / 10) < 40, "the top band is drawn dark");
        assertTrue(luma(img, img.getWidth() / 2, img.getHeight() * 3 / 4) > 215, "the rest of the page is paper");
    }

    @Test
    void aDamagedPdfHasNoPictureAndIsNotTriedOnEveryView() throws Exception {
        Path pdf = dir.resolve("broken.pdf");
        Files.writeString(pdf, "%PDF-1.7 this is not really a PDF");
        Thumbnails thumbs = new Thumbnails(dir.resolve(".thumbs"));

        assertNull(thumbs.of(pdf, "", "broken.pdf"));
        assertTrue(Files.isRegularFile(dir.resolve(".thumbs/_/broken.pdf.none")), "the failure is remembered");
        assertNull(thumbs.of(pdf, "", "broken.pdf"));
    }

    private static int luma(BufferedImage img, int x, int y) {
        int rgb = img.getRGB(x, y);
        return (((rgb >> 16) & 0xff) * 3 + ((rgb >> 8) & 0xff) * 6 + (rgb & 0xff)) / 10;
    }
}
