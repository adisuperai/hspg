package com.bgarena.modules.room.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.bgarena.modules.auth.service.BotService;
import com.bgarena.modules.room.model.Room;
import com.bgarena.modules.room.model.RoomSettings;
import com.bgarena.modules.room.repository.RoomRepository;

/** Which rooms exist, their settings and who owns them. Who waits in one is the lobby's business. */
@Service
public class RoomService {
    private static final Pattern NAME = Pattern.compile("[a-z0-9_-]{2,20}");
    private static final Duration UNUSED = Duration.ofDays(14);
    private static final int MOST_ROOMS = 200;

    public enum Refusal { BAD_ROOM_NAME, ROOM_TAKEN, TOO_MANY_ROOMS, BAD_SETTINGS }

    public static class Refused extends RuntimeException {
        private final Refusal why;

        public Refused(Refusal why) {
            super(why.name());
            this.why = why;
        }

        public Refusal why() { return why; }
    }

    private final RoomRepository rooms;
    private final SecureRandom random = new SecureRandom();

    public RoomService(RoomRepository rooms) {
        this.rooms = rooms;
    }

    /** Room names are lower case, so that "Abc" typed in a terminal finds the room "abc". */
    public static String normal(String name) {
        return name == null ? "" : name.trim().toLowerCase(java.util.Locale.ROOT);
    }

    /** Makes the room and returns its owner's token, which is not stored and cannot be shown again. */
    public String create(String name, RoomSettings settings) {
        if (!NAME.matcher(name).matches()) {
            throw new Refused(Refusal.BAD_ROOM_NAME);
        }
        check(settings);
        rooms.deleteByLastUsedAtBefore(Instant.now().minus(UNUSED));
        if (rooms.findByName(name).isPresent()) {
            throw new Refused(Refusal.ROOM_TAKEN);
        }
        if (rooms.count() >= MOST_ROOMS) {
            throw new Refused(Refusal.TOO_MANY_ROOMS);
        }
        byte[] b = new byte[24];
        random.nextBytes(b);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(b);
        try {
            rooms.saveAndFlush(new Room(name, settings.json().toString(), BotService.hash(token)));
        } catch (DataIntegrityViolationException e) {
            throw new Refused(Refusal.ROOM_TAKEN); // someone took the name a moment ago
        }
        return token;
    }

    public Optional<RoomSettings> settings(String name) {
        return rooms.findByName(name).map(r -> RoomSettings.parse(r.getSettings()));
    }

    /** Every room with its settings, most recently used first. */
    public Map<String, RoomSettings> all() {
        Map<String, RoomSettings> out = new LinkedHashMap<>();
        rooms.findAllByOrderByLastUsedAtDesc().forEach(r -> out.put(r.getName(), RoomSettings.parse(r.getSettings())));
        return out;
    }

    public boolean owns(String name, String token) {
        return token != null && rooms.findByName(name).filter(r -> MessageDigest.isEqual(
                r.getOwnerHash().getBytes(StandardCharsets.UTF_8),
                BotService.hash(token).getBytes(StandardCharsets.UTF_8))).isPresent();
    }

    @Transactional
    public void change(String name, RoomSettings settings) {
        check(settings);
        rooms.findByName(name).ifPresent(r -> {
            r.setSettings(settings.json().toString());
            r.touch();
        });
    }

    @Transactional
    public void touch(String name) {
        rooms.findByName(name).ifPresent(Room::touch);
    }

    @Transactional
    public void delete(String name) {
        rooms.findByName(name).ifPresent(rooms::delete);
    }

    private static void check(RoomSettings s) {
        if (s == null || !s.valid()) {
            throw new Refused(Refusal.BAD_SETTINGS);
        }
    }
}
