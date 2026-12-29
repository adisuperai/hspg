package com.bgarena;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.bgarena.support.ArenaTest;
import com.bgarena.support.BotClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/** Rooms: bots wait until somebody has picked who plays, and the room's settings reach the engine. */
@TestPropertySource(properties = "arena.room-parallel=1") // see ManyGamesTest for more
class RoomTest extends ArenaTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    private record Reply(int status, JsonNode body) {
    }

    /** With "trinkets", which pages from before it was removed still send; it is ignored. */
    private static Map<String, Object> settings(List<String> tribes, boolean autoStart) {
        return Map.of("tribes", tribes, "heroChoices", 3, "trinkets", true, "turnSeconds", 30, "autoStart", autoStart);
    }

    @Test
    void whoPlaysIsPickedAndTheSettingsReachTheEngineAndTheRecord() throws Exception {
        String token = make("pick", settings(List.of("MURLOC", "DEMON"), false));
        try (BotClient a = enter("t13", "Pick"); BotClient b = enter("t14", "pick"); BotClient c = enter("t15", "pick")) {
            assertThat(a.quietFor(400)).as("nobody plays before somebody presses start").isTrue();
            assertThat(names(room("pick").get("waiting"))).containsExactly("t13", "t14", "t15");

            List<String> before = ENGINE.gameIds();
            assertThat(start("pick", token, 1, "t13", "t15").status()).isEqualTo(200);
            JsonNode started = a.next("game_start");
            c.next("game_start");
            assertThat(b.quietFor(300)).as("the bot that was not picked stays").isTrue();
            assertThat(started.get("mode").asText()).isEqualTo("room");
            assertThat(started.get("room").asText()).isEqualTo("pick");
            assertThat(started.get("settings").get("tribes")).hasSize(2);
            assertThat(started.get("your_seats")).hasSize(4);
            assertThat(started.get("turn_seconds").asInt()).isEqualTo(4 * 30);
            assertThat(started.get("seats").toString()).contains("t13", "t15").doesNotContain("t14");

            String game = ENGINE.gameIds().stream().filter(g -> !before.contains(g)).findFirst().orElseThrow();
            assertThat(JSON.readTree(ENGINE.configOf(game))).isEqualTo(JSON.readTree(
                    "{\"lobby_types\":[\"MURLOC\",\"DEMON\"],\"lobby_races\":2,\"hero_choices\":3}"));

            JsonNode r = room("pick");
            assertThat(names(r.get("waiting"))).containsExactly("t14");
            assertThat(names(r.get("live").get("bots"))).containsExactlyInAnyOrder("t13", "t15");
            assertThat(start("pick", token, 1, "t14").body().get("error").asText()).isEqualTo("room_busy");

            finish(a, c);
            JsonNode played = null;
            for (int i = 0; i < 50 && (played == null || played.isEmpty()); i++) {
                Thread.sleep(100);
                played = call("GET", "/api/rooms/pick/games", null, null).body();
            }
            assertThat(played).hasSize(1);
            assertThat(played.get(0).get("room").asText()).isEqualTo("pick");
            JsonNode log = call("GET", "/api/games/" + played.get(0).get("id").asLong() + "/log", null, null).body();
            assertThat(log.get("config").get("hero_choices").asInt()).as("a replay needs the settings").isEqualTo(3);
            // other settings, so not comparable with ordinary games
            assertThat(names(call("GET", "/api/leaderboard?minBots=1", null, null).body(), "bot")).doesNotContain("t13");
            assertThat(names(call("GET", "/api/bots", null, null).body(), "bot")).contains("t13", "t15");
        }
    }

    @Test
    void aSeriesGoesOnWhenBothAreBackAndEndsAfterTheLastGame() throws Exception {
        String token = make("series", settings(List.of(), false));
        try (BotClient a = enter("t16", "series"); BotClient b = enter("t17", "series")) {
            start("series", token, 2, "t16", "t17");
            a.next("game_start");
            b.next("game_start");
            assertThat(room("series").get("series").get("remaining").asInt()).isEqualTo(1);
            finish(a, b);
            a.send("ready", "room", "series");
            a.next("queued");
            assertThat(a.quietFor(300)).as("waits for the other one").isTrue();
            b.send("ready", "room", "series");
            b.next("queued");
            a.next("game_start");
            b.next("game_start");
            finish(a, b);
            a.send("ready", "room", "series");
            b.send("ready", "room", "series");
            a.next("queued");
            b.next("queued");
            assertThat(a.quietFor(400)).as("two games were asked for").isTrue();
        }
    }

    @Test
    void aMixedRoomGivesEachBotOneSeat() throws Exception {
        Map<String, Object> mixed = Map.of("tribes", List.of(), "heroChoices", 2, "turnSeconds", 30,
                "mixed", true, "autoStart", false);
        String token = make("mix", mixed);
        try (BotClient a = enter("t13", "mix"); BotClient b = enter("t14", "mix"); BotClient c = enter("t15", "mix")) {
            assertThat(start("mix", token, 2, "t13", "t14", "t15").status()).isEqualTo(200);
            for (BotClient bot : List.of(a, b, c)) {
                JsonNode started = bot.next("game_start");
                assertThat(started.get("your_seats")).hasSize(1);
                assertThat(started.get("turn_seconds").asInt()).isEqualTo(30);
                assertThat(names(started.get("seats")).stream().filter("(built-in)"::equals)).hasSize(5);
            }
            assertThat(room("mix").get("live").get("mixed").asBoolean()).isTrue();
            assertThat(room("mix").get("series").get("remaining").asInt()).isEqualTo(1);
            // the other way to play: the series for three bots makes no sense any more
            assertThat(call("PUT", "/api/rooms/mix/settings", token, settings(List.of(), false)).status()).isEqualTo(200);
            assertThat(room("mix").get("series").isNull()).isTrue();
            finish(a, b, c);
            for (BotClient bot : List.of(a, b, c)) {
                bot.send("ready", "room", "mix");
                bot.next("queued");
            }
            Reply no = null;
            for (int i = 0; i < 50 && (no == null || no.body().get("error").asText().equals("room_busy")); i++) {
                Thread.sleep(50);
                no = start("mix", token, 1, "t13", "t14", "t15");
            }
            assertThat(no.body().get("error").asText()).as("two at most when they play each other").isEqualTo("too_many_bots");
        }
    }

    @Test
    void oneBotAlonePlaysTheBuiltInOnes() throws Exception {
        String token = make("alone", settings(List.of(), false));
        try (BotClient a = enter("t18", "alone")) {
            assertThat(start("alone", token, 1, "t18").status()).isEqualTo(200);
            JsonNode started = a.next("game_start");
            assertThat(started.get("your_seats")).hasSize(4);
            assertThat(started.get("seats").toString()).contains("(built-in)");
        }
    }

    @Test
    void anAutomaticRoomStartsOnceWhenTheSecondBotComes() throws Exception {
        make("auto", settings(List.of(), true));
        try (BotClient a = enter("t19", "auto"); BotClient b = enter("t20", "auto")) {
            a.next("game_start");
            b.next("game_start");
            assertThat(room("auto").get("settings").get("autoStart").asBoolean()).isFalse();
        }
    }

    @Test
    void anyoneMayChangeAndStartButOnlyTheOwnerMayCloseARoom() throws Exception {
        String token = make("mine", settings(List.of(), false));
        assertThat(call("POST", "/api/rooms", null, Map.of("name", "MINE")).body().get("error").asText())
                .isEqualTo("room_taken");
        try (BotClient a = enter("t21", "mine")) {
            assertThat(call("DELETE", "/api/rooms/mine", "guess", null).status()).isEqualTo(403);
            assertThat(call("GET", "/api/rooms/mine", "guess", null).body().get("owner").asBoolean()).isFalse();
            assertThat(call("GET", "/api/rooms/mine", token, null).body().get("owner").asBoolean()).isTrue();

            assertThat(call("PUT", "/api/rooms/mine/settings", null, settings(List.of("DRAGON"), false)).status()).isEqualTo(200);
            assertThat(room("mine").get("settings").get("tribes").get(0).asText()).isEqualTo("DRAGON");
            assertThat(start("mine", null, 1, "t22").body().get("error").asText()).isEqualTo("bot_not_here");

            for (int games : List.of(0, 10_001)) {
                assertThat(start("mine", null, games, "t21").body().get("error").asText()).isEqualTo("bad_start");
            }
            assertThat(start("nowhere", null, 1, "t21").status()).isEqualTo(404);

            assertThat(call("DELETE", "/api/rooms/mine", token, null).status()).isEqualTo(200);
            assertThat(a.next("error").get("reason").asText()).isEqualTo("the room was closed");
            a.send("ready", "room", "mine");
            assertThat(a.next("error").get("reason").asText()).isEqualTo("no such room");
        }
    }

    @Test
    void settingsTheSimulatorCannotPlayAreRefused() throws Exception {
        for (Object bad : List.of(settings(List.of("CAT"), false), settings(List.of("DEMON", "DEMON"), false),
                Map.of("tribes", List.of(), "heroChoices", 9, "turnSeconds", 60, "autoStart", false),
                Map.of("tribes", List.of(), "heroChoices", 2, "turnSeconds", 1, "autoStart", false))) {
            assertThat(call("POST", "/api/rooms", null, Map.of("name", "bad", "settings", bad)).body().get("error").asText())
                    .isEqualTo("bad_settings");
        }
        assertThat(call("POST", "/api/rooms", null, Map.of("name", "<b>")).body().get("error").asText())
                .isEqualTo("bad_room_name");
    }

    @Test
    void theLobbyShowsWhoWaitsWhere() throws Exception {
        make("shown", settings(List.of(), false));
        try (BotClient a = enter("t22", "shown"); BotClient b = BotClient.hello(port(), key("t23"))) {
            b.send("ready", "mode", "ranked");
            b.next("queued");
            JsonNode lobby = call("GET", "/api/lobby", null, null).body();
            JsonNode shown = null;
            for (JsonNode r : lobby.get("rooms")) {
                shown = r.get("name").asText().equals("shown") ? r : shown;
            }
            assertThat(names(shown.get("waiting"))).containsExactly("t22");
            assertThat(names(lobby.get("ranked"))).containsExactly("t23");
            // moving to the room takes it out of the queue
            b.send("ready", "room", "shown");
            b.next("queued");
            assertThat(call("GET", "/api/lobby", null, null).body().get("ranked")).isEmpty();
            assertThat(names(room("shown").get("waiting"))).containsExactly("t22", "t23");
        }
    }

    private BotClient enter(String bot, String room) {
        BotClient c = BotClient.hello(port(), key(bot));
        c.send("ready", "room", room);
        c.next("queued");
        return c;
    }

    private static void finish(BotClient... bots) {
        CompletableFuture<?>[] all = new CompletableFuture<?>[bots.length];
        for (int i = 0; i < bots.length; i++) {
            BotClient bot = bots[i];
            all[i] = CompletableFuture.runAsync(() -> {
                JsonNode m = bot.next();
                while (!m.get("type").asText().equals("game_over")) {
                    bot.send("action", "seq", m.get("seq").asLong(), "action", 0);
                    m = bot.next();
                }
            });
        }
        CompletableFuture.allOf(all).join();
    }

    private String make(String name, Object settings) throws Exception {
        Reply r = call("POST", "/api/rooms", null, Map.of("name", name, "settings", settings));
        assertThat(r.status()).as(r.body().toString()).isEqualTo(200);
        return r.body().get("token").asText();
    }

    private Reply start(String room, String token, int games, String... bots) throws Exception {
        return call("POST", "/api/rooms/" + room + "/start", token, Map.of("bots", List.of(bots), "games", games));
    }

    private JsonNode room(String name) throws Exception {
        return call("GET", "/api/rooms/" + name, null, null).body().get("room");
    }

    private static List<String> names(JsonNode array) {
        List<String> out = new java.util.ArrayList<>();
        array.forEach(n -> out.add(n.asText()));
        return out;
    }

    private static List<String> names(JsonNode array, String field) {
        List<String> out = new java.util.ArrayList<>();
        array.forEach(n -> out.add(n.get(field).asText()));
        return out;
    }

    private Reply call(String method, String path, String token, Object body) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port() + path))
                .header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        if (token != null) {
            b.header("X-Room-Token", token);
        }
        HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
        return new Reply(r.statusCode(), JSON.readTree(r.body()));
    }
}
