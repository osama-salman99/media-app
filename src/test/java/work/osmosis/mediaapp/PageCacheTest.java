package work.osmosis.mediaapp;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The page may be kept in the browser's back/forward cache (no-cache: still checked with the server).
 * Its stylesheets and script are kept by the phone only when asked for with the release in the address;
 * without it, and the API, keep no-store. Same settings as {@link PictureCacheTest}, so the app starts once.
 */
@SpringBootTest(properties = {"SSO_SIGNING_KEY=" + TestCookies.KEY, "management.server.port=0",
        "osmosis.auth.lookup-url=http://127.0.0.1:9/api/me", "MEDIA_DIR=build/test-media-cache",
        "spring.servlet.multipart.location=build/test-spool-cache"})
@AutoConfigureMockMvc
class PageCacheTest {

    @Autowired
    MockMvc mvc;

    @Test
    void thePageMayBeRestoredItsReleasedFilesKeptAndTheApiNeverStored() throws Exception {
        // With the release in the address, they are kept by the phone (never by Cloudflare).
        for (String file : new String[] {"/media.css?v=v9", "/brand.css?v=v9", "/media.js?v=v9", "/favicon.svg?v=v9"}) {
            mvc.perform(get(file).cookie(TestCookies.owner()).accept(MediaType.ALL))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", "private, max-age=31536000, immutable"));
        }
        mvc.perform(get("/").cookie(TestCookies.owner()).accept(MediaType.TEXT_HTML, MediaType.ALL))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "private, no-cache"))
                // The page asks for its files with the release in the address.
                .andExpect(content().string(Matchers.containsString("/media.js?v=")))
                .andExpect(content().string(Matchers.containsString("/media.css?v=")))
                .andExpect(content().string(Matchers.containsString("/brand.css?v=")))
                .andExpect(content().string(Matchers.containsString("/favicon.svg?v=")));
        for (String file : new String[] {"/media.css", "/brand.css", "/media.js", "/media.js?v=", "/favicon.svg", "/api/media", "/api/media?v=v9"}) {
            mvc.perform(get(file).cookie(TestCookies.owner()).accept(MediaType.ALL))
                    .andExpect(status().isOk())
                    .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")));
        }
    }

    @Test
    void aReopenOfTheUnchangedPageIsAnsweredNotModified() throws Exception {
        // Cloudflare strips ETags, so the page's date is what lets a reopen skip downloading it again.
        String date = mvc.perform(get("/").cookie(TestCookies.owner()).accept(MediaType.TEXT_HTML))
                .andExpect(status().isOk())
                .andExpect(header().exists("Last-Modified"))
                .andReturn().getResponse().getHeader("Last-Modified");
        mvc.perform(get("/").cookie(TestCookies.owner()).accept(MediaType.TEXT_HTML).header("If-Modified-Since", date))
                .andExpect(status().isNotModified())
                .andExpect(content().string(""));
        mvc.perform(get("/").cookie(TestCookies.owner()).accept(MediaType.TEXT_HTML)
                        .header("If-Modified-Since", "Mon, 01 Jan 2024 00:00:00 GMT"))
                .andExpect(status().isOk())
                .andExpect(content().string(Matchers.containsString("/media.js?v=")));
    }

    @Test
    void theSignInsAnswerForAReleasedFileIsNeverKept() throws Exception {
        // Kept for a year, a redirect to the sign-in would stand in for the script until the next release.
        for (String file : new String[] {"/media.js?v=v9", "/media.css?v=v9", "/"}) {
            mvc.perform(get(file).accept(MediaType.ALL))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(header().string("Cache-Control", Matchers.containsString("no-store")))
                    .andExpect(header().string("Cache-Control", Matchers.not(Matchers.containsString("max-age=31536000"))));
        }
    }
}
