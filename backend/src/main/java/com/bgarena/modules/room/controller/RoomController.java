package com.bgarena.modules.room.controller;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.bgarena.modules.match.service.Lobby;
import com.bgarena.modules.record.dto.Dtos.GameRow;
import com.bgarena.modules.record.service.RecordService;
import com.bgarena.modules.room.model.RoomSettings;
import com.bgarena.modules.room.service.RoomService;
import com.bgarena.modules.room.service.RoomService.Refused;

/**
 * The lobby and its rooms, for the website. Anyone may look and make a room; changing one needs the
 * token its maker got, in the X-Room-Token header (which a form on another site cannot send).
 */
@RestController
@RequestMapping("/api")
public class RoomController {
    private static final String TOKEN = "X-Room-Token";
    private static final int NEW_ROOMS_PER_MINUTE = 20;
    private static final int MOST_GAMES = 50;

    public record NewRoom(String name, RoomSettings settings) {
    }

    /** Who plays; built-in bots take the seats that are left. How many may play depends on the settings. */
    public record Start(List<String> bots, int games) {
    }

    private final RoomService rooms;
    private final Lobby lobby;
    private final RecordService records;
    private long windowStart;
    private int made;

    public RoomController(RoomService rooms, Lobby lobby, RecordService records) {
        this.rooms = rooms;
        this.lobby = lobby;
        this.records = records;
    }

    @GetMapping("/lobby")
    public Lobby.LobbyView lobby() {
        return lobby.view();
    }

    @GetMapping("/rooms/{name}")
    public ResponseEntity<?> room(@PathVariable("name") String name,
            @RequestHeader(name = TOKEN, required = false) String token) {
        return rooms.settings(name).<ResponseEntity<?>>map(s -> ResponseEntity.ok(
                Map.of("room", lobby.room(name, s), "owner", rooms.owns(name, token))))
                .orElseGet(() -> refuse(HttpStatus.NOT_FOUND, "no_such_room"));
    }

    @GetMapping("/rooms/{name}/games")
    public List<GameRow> games(@PathVariable("name") String name) {
        return records.ofRoom(name, 100);
    }

    @PostMapping(value = "/rooms", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> create(@RequestBody NewRoom r) {
        if (tooMany()) {
            return refuse(HttpStatus.TOO_MANY_REQUESTS, "too_many");
        }
        String name = RoomService.normal(r.name());
        try {
            String token = rooms.create(name, r.settings() == null ? RoomSettings.DEFAULT : r.settings());
            return ResponseEntity.ok().header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .body(Map.of("name", name, "token", token));
        } catch (Refused e) {
            return refuse(e);
        }
    }

    @PutMapping(value = "/rooms/{name}/settings", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> change(@PathVariable("name") String name,
            @RequestHeader(name = TOKEN, required = false) String token, @RequestBody RoomSettings settings) {
        return asOwner(name, token, () -> {
            boolean other = rooms.settings(name).filter(s -> !s.mixed().equals(settings.mixed())).isPresent();
            rooms.change(name, settings);
            if (other) {
                lobby.stopSeries(name); // it was meant for the other way to play
            }
            lobby.settingsChanged(name);
            return ok();
        });
    }

    @PostMapping(value = "/rooms/{name}/start", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> start(@PathVariable("name") String name,
            @RequestHeader(name = TOKEN, required = false) String token, @RequestBody Start s) {
        return asOwner(name, token, () -> {
            if (s.bots() == null || s.bots().isEmpty() || s.bots().size() > 8 || s.bots().contains(null)
                    || s.bots().stream().distinct().count() != s.bots().size() || s.games() < 1
                    || s.games() > MOST_GAMES) {
                return refuse(HttpStatus.BAD_REQUEST, "bad_start");
            }
            String no = lobby.startRoom(name, s.bots(), s.games());
            return no == null ? ok() : refuse(HttpStatus.CONFLICT, no);
        });
    }

    /** Lets the game that is on finish, but starts no further one of the series. */
    @PostMapping("/rooms/{name}/stop")
    public ResponseEntity<?> stop(@PathVariable("name") String name,
            @RequestHeader(name = TOKEN, required = false) String token) {
        return asOwner(name, token, () -> {
            lobby.stopSeries(name);
            return ok();
        });
    }

    @DeleteMapping("/rooms/{name}")
    public ResponseEntity<?> delete(@PathVariable("name") String name,
            @RequestHeader(name = TOKEN, required = false) String token) {
        return asOwner(name, token, () -> {
            rooms.delete(name);
            lobby.closeRoom(name);
            return ok();
        });
    }

    private ResponseEntity<?> asOwner(String name, String token, Supplier<ResponseEntity<?>> work) {
        if (!rooms.owns(name, token)) {
            return refuse(HttpStatus.FORBIDDEN, "not_owner");
        }
        try {
            return work.get();
        } catch (Refused e) {
            return refuse(e);
        }
    }

    private static ResponseEntity<?> ok() {
        return ResponseEntity.ok(Map.of("ok", true));
    }

    private static ResponseEntity<?> refuse(Refused e) {
        return refuse(e.why() == RoomService.Refusal.ROOM_TAKEN ? HttpStatus.CONFLICT : HttpStatus.BAD_REQUEST,
                e.why().name().toLowerCase());
    }

    private static ResponseEntity<?> refuse(HttpStatus status, String code) {
        return ResponseEntity.status(status).body(Map.of("error", code));
    }

    private synchronized boolean tooMany() {
        long now = System.currentTimeMillis();
        if (now - windowStart > 60_000) {
            windowStart = now;
            made = 0;
        }
        return ++made > NEW_ROOMS_PER_MINUTE;
    }
}
