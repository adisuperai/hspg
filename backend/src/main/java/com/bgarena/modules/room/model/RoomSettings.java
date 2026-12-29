package com.bgarena.modules.room.model;

import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * What can be changed about a room's games. What is not here, such as the Timewarped Tavern,
 * stays as the simulator plays it by default.
 *
 * @param tribes      the minion types in the game, exactly these, from one to all; empty: five are drawn
 * @param heroChoices how many heroes each seat may pick from
 * @param turnSeconds time per seat and turn
 * @param mixed       one seat per bot, up to eight bots; otherwise two bots with four seats each
 * @param autoStart   play the first two bots that wait together, once, without anyone pressing start
 */
public record RoomSettings(List<String> tribes, int heroChoices, int turnSeconds, Boolean mixed, boolean autoStart) {
    public static final List<String> TRIBES = List.of("BEAST", "DEMON", "DRAGON", "ELEMENTAL", "MECHANICAL", "MURLOC",
            "PIRATE", "QUILBOAR", "UNDEAD", "ABERRATION");
    private static final Set<Integer> TURN_SECONDS = Set.of(15, 30, 60, 120, 300);
    private static final ObjectMapper JSON = new ObjectMapper();

    public static final RoomSettings DEFAULT = new RoomSettings(List.of(), 2, 60, false, false);

    public RoomSettings {
        tribes = tribes == null ? List.of() : List.copyOf(tribes);
        mixed = mixed != null && mixed; // pages from before this setting do not send it
    }

    public boolean valid() {
        return TRIBES.containsAll(tribes)
                && Set.copyOf(tribes).size() == tribes.size() && heroChoices >= 2 && heroChoices <= 4
                && TURN_SECONDS.contains(turnSeconds);
    }

    public RoomSettings withAutoStart(boolean on) {
        return new RoomSettings(tribes, heroChoices, turnSeconds, mixed, on);
    }

    public int mostBots() {
        return mixed ? 8 : 2;
    }

    /** The simulator's own names for these settings; null when they are all its defaults. */
    public String engineConfig() {
        ObjectNode c = JSON.createObjectNode();
        if (!tribes.isEmpty()) {
            tribes.forEach(c.putArray("lobby_types")::add);
            c.put("lobby_races", tribes.size()); // how many the game has; the simulator would add up to it
        }
        if (heroChoices != DEFAULT.heroChoices) {
            c.put("hero_choices", heroChoices);
        }
        return c.isEmpty() ? null : c.toString();
    }

    public ObjectNode json() {
        ObjectNode n = JSON.createObjectNode();
        tribes.forEach(n.putArray("tribes")::add);
        return n.put("heroChoices", heroChoices).put("turnSeconds", turnSeconds)
                .put("mixed", mixed).put("autoStart", autoStart);
    }

    public static RoomSettings parse(String json) {
        try {
            JsonNode n = JSON.readTree(json);
            List<String> tribes = new java.util.ArrayList<>();
            n.path("tribes").forEach(t -> tribes.add(t.asText()));
            return new RoomSettings(tribes, n.path("heroChoices").asInt(DEFAULT.heroChoices),
                    n.path("turnSeconds").asInt(DEFAULT.turnSeconds),
                    n.path("mixed").asBoolean(), n.path("autoStart").asBoolean());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("stored room settings are not JSON", e);
        }
    }
}
