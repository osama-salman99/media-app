package work.osmosis.mediaapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Nothing flashes as it moves. For as long as a transform or a fade runs, the browser gives the part a drawing of its own, and
 * whatever lies over it another; on a tablet a drawing made anew is missing for a frame or two. So a part either has its own
 * drawing for good (will-change), or moves by one of the numbers registered in the style sheet, which only paint.
 */
class PageLayersTest {

    /** What may move by transform or opacity: it has a drawing of its own from the moment it is there. */
    private static final List<String> OWN = List.of(".scrim", ".viewer", ".viewer-stage", ".viewer-glow");

    /** The sheets: the shared sheet script keeps a drawing for them. */
    private static final Set<String> SHEETS = Set.of(".panel.add.sheet", ".panel.add.sheet.open", ".panel.mover", ".panel.mover.open");

    /** Endless ones, which would have the page paint for hours, and those of the parts above. */
    private static final Set<String> ALLOWED = Set.of("drift", "ghost", "dim-in", "dim-out");

    private static final String MOVING = "(?:all|transform|opacity|filter|scale|translate|rotate)";
    private static final Pattern RULE = Pattern.compile("([^{};]+)\\{([^{}]*)\\}");
    private static final Pattern EASED = Pattern.compile("(?:^|[\\s;])transition\\s*:(?:[^;]*,)?\\s*" + MOVING + "\\b");
    private static final Pattern FRAMES = Pattern.compile("@keyframes\\s+([-\\w]+)\\s*\\{((?:[^{}]*\\{[^{}]*\\})*)");

    private String css;

    @BeforeEach
    void read() throws IOException {
        css = Files.readString(Path.of("src/main/resources/static/media.css")).replaceAll("(?s)/\\*.*?\\*/", "");
    }

    @Test
    void onlyWhatHasItsOwnDrawingMovesByTransformOrOpacity() {
        Set<String> wrong = new TreeSet<>();
        Set<String> kept = new TreeSet<>();
        for (Matcher m = RULE.matcher(css); m.find(); ) {
            for (String selector : m.group(1).trim().split(",\\s*(?![^(]*\\))")) {
                String s = selector.trim();
                if (m.group(2).contains("will-change:")) kept.add(s);
                if (EASED.matcher(m.group(2)).find() && !OWN.contains(s) && !SHEETS.contains(s)) wrong.add(s);
            }
        }
        assertEquals(Set.of(), wrong, "move these by --show, --shrink, --slide-x or --slide-y");
        assertTrue(kept.containsAll(OWN), "each of these needs a will-change: " + OWN);
    }

    @Test
    void anAnimationMovesByANumberUnlessItIsEndless() {
        Set<String> wrong = new TreeSet<>();
        for (Matcher m = FRAMES.matcher(css); m.find(); ) {
            if (!ALLOWED.contains(m.group(1)) && Pattern.compile("[\\s{;]" + MOVING + "\\s*:").matcher(m.group(2)).find()) wrong.add(m.group(1));
        }
        assertEquals(Set.of(), wrong);
    }

    @Test
    void theNumbersAreRegisteredElseTheyWouldJump() {
        for (String number : List.of("--show", "--shrink", "--bright", "--turn", "--slide-x", "--slide-y")) {
            assertTrue(Pattern.compile("@property " + number + " \\{ syntax: '[^']+'; inherits: false; initial-value: [^;]+; \\}").matcher(css).find(), number);
        }
    }
}
