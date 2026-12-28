package com.bgarena;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.bgarena.support.ArenaTest;

/** What broke pages before: a name declared both in arena.js and in the page, and an old page kept with a new arena.js. */
class WebPagesTest extends ArenaTest {

    private static final Pattern LINE = Pattern.compile("^(?:const|let|var|class|(?:async )?function) .*", Pattern.MULTILINE);
    private static final Pattern NAME = Pattern.compile("(?:^(?:const|let|var|class|(?:async )?function)|,) +([A-Za-z_$][\\w$]*)(?= *[=;({,])");

    @ParameterizedTest
    @ValueSource(strings = { "index.html", "room.html", "replay.html", "stats.html", "console.html" })
    void aPageDoesNotDeclareANameThatArenaJsHas(String page) throws IOException {
        String html = read(page);
        assertThat(html).contains("<script src=\"/arena.js\">");
        Set<String> both = names(html.substring(html.lastIndexOf("<script>")));
        both.retainAll(names(read("arena.js")));
        assertThat(both).as("declared twice, so the browser runs none of %s", page).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = { "", "room.html", "replay.html", "arena.js", "arena.css" })
    void theBrowserAsksWhetherAFileChanged(String path) throws Exception {
        HttpResponse<Void> r = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port() + "/" + path)).build(),
                HttpResponse.BodyHandlers.discarding());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.headers().firstValue("Cache-Control")).hasValue("no-cache");
    }

    /** Names declared at the start of a line, which is where the pages keep their shared ones. */
    private static Set<String> names(String script) {
        Set<String> out = new TreeSet<>();
        for (Matcher line = LINE.matcher(script); line.find();) {
            // calls and lists inside brackets are not declarations
            String flat = line.group(), before;
            do {
                before = flat;
                flat = flat.replaceAll("'[^']*'|`[^`]*`|\\[[^\\[\\]]*\\]|\\{[^{}]*\\}|(?<== {0,3})\\([^()]*\\)|(?<=\\w)\\([^()]*\\)", "0");
            } while (!flat.equals(before));
            Matcher m = NAME.matcher(line.group().startsWith("const") || line.group().startsWith("let") ? flat : line.group());
            while (m.find()) {
                out.add(m.group(1));
                if (line.group().contains("function ") && !line.group().startsWith("const") && !line.group().startsWith("let")) {
                    break; // the rest are its parameters
                }
            }
        }
        return out;
    }

    private static String read(String file) throws IOException {
        try (var in = WebPagesTest.class.getResourceAsStream("/static/" + file)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
    }
}
