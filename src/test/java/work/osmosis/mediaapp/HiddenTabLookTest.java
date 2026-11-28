package work.osmosis.mediaapp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * While the tab is hidden the page's light field takes the class "rest", which only pauses its drift. Any other
 * rule styled on ".rest" reaches the field too: the "+N" tile once did, and the field turned into a square tile in
 * the page's flow, with its light gone, whenever the app went to the background.
 */
class HiddenTabLookTest {

    @Test
    void onlyTheFieldIsStyledByItsHiddenTabClass() throws Exception {
        String js = Files.readString(Path.of("src/main/resources/static/media.js"));
        assertTrue(js.contains("els.field.classList.toggle('rest', document.hidden)"),
                "the light field should still pause through its 'rest' class");
        String css = Files.readString(Path.of("src/main/resources/static/media.css"))
                .replaceAll("(?s)/\\*.*?\\*/", "");
        List<String> others = new ArrayList<>();
        // Every selector list in front of a "{": each selector in it that names .rest must be the field's own.
        Matcher rule = Pattern.compile("([^{}]+)\\{").matcher(css);
        while (rule.find()) {
            for (String sel : rule.group(1).split(",")) {
                String s = sel.trim();
                if (Pattern.compile("\\.rest(?![\\w-])").matcher(s).find() && !s.equals(".field.rest")) others.add(s);
            }
        }
        assertEquals(List.of(), others, "rules other than the field's own that the hidden tab would put on the field");
    }
}
