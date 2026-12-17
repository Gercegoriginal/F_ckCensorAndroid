package app.fckcensor.module;

import org.junit.Test;
import static org.junit.Assert.*;

public class GeniusTest {
    private static String hit(String url) {
        return "{\"type\":\"song\",\"result\":{\"primary_artist\":{\"name\":\"Свет\"},"
                + "\"title\":\"Полёт\",\"url\":\"" + url + "\"}}";
    }
    private static String search(String... urls) {
        StringBuilder hits = new StringBuilder();
        for (String url : urls) {
            if (hits.length() > 0) hits.append(',');
            hits.append(hit(url));
        }
        return "{\"response\":{\"sections\":[{\"hits\":[" + hits + "]}]}}";
    }
    private static final String URL = "https://genius.com/Svet-polet-lyrics";

    @Test public void exactMatch() throws Exception {
        assertEquals(URL, Genius.match(search(URL, URL), "СВЕТ", "полет"));
    }
    @Test public void wrongArtistOrVersion() throws Exception {
        assertNull(Genius.match(search(URL), "Север", "Полёт"));
        assertNull(Genius.match(search(URL), "Свет", "Полёт (ремикс)"));
    }
    @Test public void ambiguousOrMissing() throws Exception {
        assertNull(Genius.match(search(URL,"https://genius.com/other-lyrics"), "Свет", "Полёт"));
        assertNull(Genius.match(search(), "Свет", "Полёт"));
    }
    @Test public void untrustedAddress() throws Exception {
        assertNull(Genius.match(search("https://genius.com.example.org/song-lyrics"), "Свет", "Полёт"));
    }
    @Test public void noLyrics() {
        assertNull(Genius.parse("<div>Some page</div>"));
        assertNull(Genius.parse("<div data-lyrics-container=true>" + "x".repeat(33000) + "</div>"));
    }
    @Test public void onlyPlainText() {
        assertEquals("Первая\nВторая & третья\nФинал", Genius.parse("<h1>Title</h1>"
                + "<div data-lyrics-container=true>Первая<br><a>Вторая &amp; третья</a><script>x()</script></div>"
                + "<div data-lyrics-container=true><button>share</button>Финал</div>"));
    }
}
