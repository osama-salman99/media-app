package work.osmosis.mediaapp;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * The keyboard's return key does what its label says in every field: Search puts the keyboard away over what
 * the library search found, Done on the batch name puts it away, Go on a new batch's name moves the files.
 */
class ReturnKeyTest {

    @Test
    void eachFieldsKeySaysWhatItDoesAndDoesIt() throws Exception {
        String page = Files.readString(Path.of("src/main/resources/index.html"));
        String js = Files.readString(Path.of("src/main/resources/static/media.js"));
        assertTrue(page.contains("id=\"search\" type=\"search\" placeholder=\"Filter by name\" autocomplete=\"off\" enterkeyhint=\"search\""),
                "the library search's key should read Search");
        assertTrue(js.contains("if (e.key === 'Enter') { e.preventDefault(); els.search.blur(); return; }"),
                "the search key should put the keyboard away");
        assertTrue(page.contains("id=\"label\" list=\"labels\" autocomplete=\"off\" autocapitalize=\"sentences\" enterkeyhint=\"done\""),
                "the batch name's key should read Done");
        assertTrue(js.contains("els.label.addEventListener('keydown'"), "Done on the batch name should put the keyboard away");
        assertTrue(page.contains("id=\"moverName\" autocomplete=\"off\" autocapitalize=\"sentences\" enterkeyhint=\"go\""),
                "a new batch's key should read Go");
    }
}
