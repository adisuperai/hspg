package com.bgarena;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.bgarena.support.ArenaTest;
import com.bgarena.support.BotClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** A room that plays many games between the same two bots, three of them at a time. */
@TestPropertySource(properties = "arena.room-parallel=3")
class ManyGamesTest extends ArenaTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** Plays like the example bot: answers every state, and says ready after every game. */
    private static final class Played {
        final Set<String> open = new HashSet<>();
        final Set<Long> seqs = new HashSet<>();
        final Map<String, Integer> places = new HashMap<>();
        int most;
    }

    private static Played play(BotClient bot, String room, int games) {
        Played p = new Played();
        while (p.places.size() < games) {
            JsonNode m = bot.next();
            String game = m.path("game").asText();
            switch (m.get("type").asText()) {
                case "game_start" -> {
                    assertThat(m.get("turn_seconds").asInt()).as("four seats, three games").isEqualTo(4 * 3 * 60);
                    if (p.open.isEmpty()) {
                        p.seqs.clear(); // with no game on, the numbers start again
                    }
                    p.open.add(game);
                    p.most = Math.max(p.most, p.open.size());
                }
                case "state" -> {
                    assertThat(p.open).contains(game);
                    assertThat(p.seqs.add(m.get("seq").asLong())).as("a seq is used once over the games that are on").isTrue();
                    bot.send("action", "seq", m.get("seq").asLong(), "action", 0);
                }
                case "game_over" -> {
                    p.open.remove(game);
                    p.places.put(game, m.get("placements").size());
                    bot.send("ready", "room", room);
                }
                case "queued" -> { }
                default -> throw new AssertionError("unexpected " + m);
            }
        }
        return p;
    }

    @Test
    void manyGamesArePlayedSideBySideAndAllAreRecorded() throws Exception {
        call("POST", "/api/rooms", Map.of("name", "many"));
        try (BotClient a = enter("t1", "many"); BotClient b = enter("t2", "many")) {
            assertThat(call("POST", "/api/rooms/many/start", Map.of("bots", List.of("t1", "t2"), "games", 10)).get("ok").asBoolean()).isTrue();
            JsonNode series = room("many").get("series");
            assertThat(series.get("total").asInt()).isEqualTo(10);
            assertThat(series.get("running").asInt()).isEqualTo(3);
            assertThat(series.get("remaining").asInt()).isEqualTo(7);

            CompletableFuture<Played> pa = CompletableFuture.supplyAsync(() -> play(a, "many", 10));
            Played pb = play(b, "many", 10);
            assertThat(pa.join().places.keySet()).isEqualTo(pb.places.keySet());
            assertThat(pa.join().most).isBetween(2, 3);

            JsonNode room = room("many");
            for (int i = 0; i < 50 && (!room.get("series").isNull() || room.get("waiting").size() < 2); i++) {
                Thread.sleep(100);
                room = room("many");
            }
            assertThat(room.get("series").isNull()).as("all played").isTrue();
            assertThat(room.get("waiting")).as("both are back in the room").hasSize(2);
            JsonNode games = call("GET", "/api/rooms/many/games", null);
            assertThat(games).hasSize(10);
            for (JsonNode g : games) {
                assertThat(call("GET", "/api/games/" + g.get("id").asLong() + "/log", null).get("log")).hasSize(24);
                g.get("seats").forEach(s -> assertThat(s.get("takenOverRounds").asInt() + s.get("timeouts").asInt()).isZero());
            }
        }
    }

    @Test
    void stoppingFinishesWhatIsOnAndStartsNothingMore() throws Exception {
        call("POST", "/api/rooms", Map.of("name", "halt"));
        try (BotClient a = enter("t3", "halt"); BotClient b = enter("t4", "halt")) {
            call("POST", "/api/rooms/halt/start", Map.of("bots", List.of("t3", "t4"), "games", 1000));
            call("POST", "/api/rooms/halt/stop", Map.of());
            assertThat(room("halt").get("series").isNull()).isTrue();
            CompletableFuture<Played> pa = CompletableFuture.supplyAsync(() -> play(a, "halt", 3));
            play(b, "halt", 3);
            pa.join();
            Thread.sleep(500);
            assertThat(room("halt").get("live").isNull()).isTrue();
            assertThat(room("halt").get("waiting")).hasSize(2);
            assertThat(call("GET", "/api/rooms/halt/games", null)).hasSize(3);
        }
    }

    @Test
    void nothingNewStartsWhileABotIsAwayAndItGoesOnWhenItIsBack() throws Exception {
        call("POST", "/api/rooms", Map.of("name", "away"));
        try (BotClient a = enter("t5", "away")) {
            BotClient gone = enter("t6", "away");
            call("POST", "/api/rooms/away/start", Map.of("bots", List.of("t5", "t6"), "games", 5));
            CompletableFuture<Played> pa = CompletableFuture.supplyAsync(() -> play(a, "away", 5));
            play(gone, "away", 1);
            gone.close();
            JsonNode series = room("away").get("series");
            for (int i = 0; i < 80 && series.get("running").asInt() > 0; i++) {
                Thread.sleep(100);
                series = room("away").get("series");
            }
            assertThat(series.get("running").asInt()).as("built-in bots ended what was on").isZero();
            int before = series.get("remaining").asInt();
            assertThat(before).isPositive();
            Thread.sleep(300);
            assertThat(room("away").get("series").get("remaining").asInt()).isEqualTo(before);
            try (BotClient back = enter("t6", "away")) {
                play(back, "away", before);
                pa.join();
            }
        }
    }

    private BotClient enter(String bot, String room) {
        BotClient c = BotClient.hello(port(), key(bot));
        c.send("ready", "room", room);
        c.next("queued");
        return c;
    }

    private JsonNode room(String name) throws Exception {
        return call("GET", "/api/rooms/" + name, null).get("room");
    }

    private JsonNode call(String method, String path, Object body) throws Exception {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port() + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .build(), HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).as(path + " " + r.body()).isEqualTo(200);
        return JSON.readTree(r.body());
    }
}
