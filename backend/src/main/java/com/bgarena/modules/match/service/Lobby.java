package com.bgarena.modules.match.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.bgarena.config.ArenaProperties;
import com.bgarena.modules.engine.service.EngineClient;
import com.bgarena.modules.record.service.RecordService;
import com.bgarena.modules.room.model.RoomSettings;
import com.bgarena.modules.room.service.RoomService;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

/** Who is connected, who is waiting, and which table each bot sits at. */
@Service
public class Lobby {
    private static final Logger log = LoggerFactory.getLogger(Lobby.class);
    private static final JsonNodeFactory J = JsonNodeFactory.instance;

    private final ArenaProperties props;
    private final EngineClient engine;
    private final RecordService records;
    private final RoomService rooms;
    private final Map<String, Conn> conns = new ConcurrentHashMap<>();
    private final Map<String, Table> seated = new ConcurrentHashMap<>();
    private final Set<String> waiting = new LinkedHashSet<>(); // guarded by this
    private final Set<String> duelWaiting = new LinkedHashSet<>(); // guarded by this
    private final Map<String, Set<String>> inRoom = new HashMap<>(); // who waits in each room; guarded by this
    private final Map<String, Series> series = new HashMap<>(); // by room; guarded by this
    private boolean startPending; // guarded by this
    private final ExecutorService tables = Executors.newCachedThreadPool();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    /** Games a room still has to play between the same bots, after the one that is on. */
    public record Series(List<String> bots, int remaining) {
    }

    public record TableView(String id, String mode, String room, boolean mixed, List<String> bots, int turn,
            long startedAt) {
    }

    public record RoomView(String name, RoomSettings settings, List<String> waiting, TableView live, Series series) {
    }

    public record LobbyView(List<RoomView> rooms, List<String> ranked, List<String> mixed, List<TableView> tables) {
    }

    public Lobby(ArenaProperties props, EngineClient engine, RecordService records, RoomService rooms) {
        this.rooms = rooms;
        this.props = props;
        this.engine = engine;
        this.records = records;
    }

    @PostConstruct
    void startHeartbeat() {
        timer.scheduleAtFixedRate(this::heartbeat, props.pingSeconds(), props.pingSeconds(), TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        timer.shutdownNow();
        tables.shutdownNow();
    }

    public Conn conn(String bot) {
        return bot == null ? null : conns.get(bot);
    }

    /** A bot proved its key. A second connection with the same key replaces the first. */
    public void connected(Conn c) {
        Conn old = conns.put(c.bot(), c);
        if (old != null && old != c) {
            old.send(J.objectNode().put("type", "error").put("reason", "replaced by a newer connection"));
            old.close("replaced");
        }
        Table t = seated.get(c.bot());
        boolean resumed = t != null && t.hasSeat(c.bot());
        ObjectNode w = J.objectNode().put("type", "welcome").put("bot", c.bot());
        w.put("turn_seconds", props.turnSeconds()).put("max_actions_per_turn", props.maxActionsPerTurn());
        w.put("ping_seconds", props.pingSeconds()).put("resumed", resumed);
        c.send(w);
        log.info("bot '{}' connected{}", c.bot(), resumed ? " and resumed table " + t.id() : "");
        if (resumed) {
            t.offer(new Table.ReconnectEvent(c.bot()));
        }
    }

    public void disconnected(Conn c) {
        if (conns.remove(c.bot(), c)) {
            synchronized (this) {
                stopWaiting(c.bot());
            }
            log.info("bot '{}' disconnected", c.bot());
        }
    }

    /** Takes a bot out of every queue and room. */
    private synchronized void stopWaiting(String bot) {
        waiting.remove(bot);
        duelWaiting.remove(bot);
        inRoom.values().forEach(s -> s.remove(bot));
        inRoom.values().removeIf(Set::isEmpty);
    }

    /** room is null unless the bot asked for one; then the mode does not matter. */
    public void ready(Conn c, String mode, String room) {
        if (seated.containsKey(c.bot())) {
            c.send(J.objectNode().put("type", "error").put("reason", "already in a game"));
            return;
        }
        if (room != null) {
            enterRoom(c, RoomService.normal(room));
            return;
        }
        if ("practice".equals(mode)) {
            stopWaiting(c.bot());
            start("practice", List.of(c.bot()), Table.Rules.standard(props));
            return;
        }
        if (!"mixed".equals(mode)) { // "ranked", and "duel" as this mode was called at first
            duel(c);
            return;
        }
        synchronized (this) {
            stopWaiting(c.bot());
            waiting.add(c.bot());
            c.send(J.objectNode().put("type", "queued").put("waiting", waiting.size())
                    .put("needed", props.rankedMinBots()));
            if (waiting.size() >= props.rankedMinBots() && !startPending) {
                startPending = true;
                timer.schedule(() -> startMixed(null), props.lobbyWaitMs(), TimeUnit.MILLISECONDS);
            }
            // Normally a bot waits until another one comes. With a maximum set, it then plays
            // against built-in bots instead.
            if (props.rankedMaxWaitSeconds() > 0) {
                String bot = c.bot();
                timer.schedule(() -> startMixed(bot), props.rankedMaxWaitSeconds(), TimeUnit.SECONDS);
            }
        }
    }

    /** Two bots, four seats each. Waits as long as it takes: a duel without an opponent means nothing. */
    private synchronized void duel(Conn c) {
        stopWaiting(c.bot());
        duelWaiting.add(c.bot());
        c.send(J.objectNode().put("type", "queued").put("waiting", duelWaiting.size()).put("needed", 2));
        duelWaiting.removeIf(b -> conn(b) == null);
        if (duelWaiting.size() < 2) {
            return;
        }
        List<String> two = duelWaiting.stream().limit(2).toList();
        duelWaiting.removeAll(two);
        List<String> bots = new ArrayList<>();
        two.forEach(b -> bots.addAll(Collections.nCopies(Table.SEATS / 2, b)));
        start("ranked", bots, Table.Rules.standard(props));
    }

    // ---------- rooms ----------

    private void enterRoom(Conn c, String room) {
        RoomSettings settings = rooms.settings(room).orElse(null);
        if (settings == null) {
            c.send(J.objectNode().put("type", "error").put("reason", "no such room"));
            return;
        }
        synchronized (this) {
            stopWaiting(c.bot());
            Set<String> here = inRoom.computeIfAbsent(room, r -> new LinkedHashSet<>());
            here.add(c.bot());
            c.send(J.objectNode().put("type", "queued").put("room", room).put("waiting", here.size()).put("needed", 2));
        }
        proceed(room, settings);
    }

    /** Starts what is due without the owner: the next game of a series, or an automatic first one. */
    private synchronized void proceed(String room, RoomSettings settings) {
        Series s = series.get(room);
        if (s != null) {
            if (startRoom(room, s.bots(), s.remaining()) != null) {
                return; // not everyone is back yet
            }
        } else if (settings.autoStart()) {
            List<String> here = present(room);
            if (here.size() >= 2 && liveIn(room) == null) {
                rooms.change(room, settings.withAutoStart(false)); // first: it is meant to happen once
                startRoom(room, here.subList(0, 2), 1);
            }
        }
    }

    private synchronized List<String> present(String room) {
        return inRoom.getOrDefault(room, Set.of()).stream().filter(b -> conn(b) != null).toList();
    }

    /**
     * Seats these waiting bots, four seats each or one each as the room is set. Built-in bots take
     * the seats that are left.
     * Returns null when the game started, otherwise why not.
     */
    public synchronized String startRoom(String room, List<String> bots, int games) {
        RoomSettings settings = rooms.settings(room).orElse(null);
        if (settings == null) {
            return "no_such_room";
        }
        if (liveIn(room) != null) {
            return "room_busy";
        }
        if (bots.size() > settings.mostBots()) {
            return "too_many_bots";
        }
        if (!present(room).containsAll(bots)) {
            return "bot_not_here";
        }
        bots.forEach(this::stopWaiting);
        if (games > 1) {
            series.put(room, new Series(List.copyOf(bots), games - 1));
        } else {
            series.remove(room);
        }
        List<String> seats = new ArrayList<>();
        bots.forEach(b -> seats.addAll(Collections.nCopies(Table.SEATS / settings.mostBots(), b)));
        start("room", seats, new Table.Rules(room, settings, settings.turnSeconds()));
        rooms.touch(room);
        return null;
    }

    public synchronized void stopSeries(String room) {
        series.remove(room);
    }

    public void settingsChanged(String room) {
        rooms.settings(room).ifPresent(s -> proceed(room, s));
    }

    public synchronized void closeRoom(String room) {
        series.remove(room);
        for (String b : inRoom.getOrDefault(room, Set.of())) {
            Conn c = conn(b);
            if (c != null) {
                c.send(J.objectNode().put("type", "error").put("reason", "the room was closed"));
            }
        }
        inRoom.remove(room);
    }

    private Table liveIn(String room) {
        return seated.values().stream().filter(t -> room.equals(t.room())).findFirst().orElse(null);
    }

    public synchronized RoomView room(String name, RoomSettings settings) {
        Table t = liveIn(name);
        return new RoomView(name, settings, present(name), t == null ? null : t.view(), series.get(name));
    }

    public LobbyView view() {
        Map<String, RoomSettings> all = rooms.all();
        synchronized (this) {
            return new LobbyView(all.entrySet().stream().map(e -> room(e.getKey(), e.getValue())).toList(),
                    List.copyOf(duelWaiting), List.copyOf(waiting),
                    seated.values().stream().distinct().map(Table::view).toList());
        }
    }

    public void action(Conn c, long seq, int action) {
        Table t = seated.get(c.bot());
        if (t == null || !t.hasSeat(c.bot())) {
            c.send(J.objectNode().put("type", "rejected").put("seq", seq).put("reason", "you are not in a game"));
            return;
        }
        t.offer(new Table.ActionEvent(c.bot(), seq, action));
    }

    /**
     * Opens a mixed table for the waiting bots. With waitedOut == null this is the normal start
     * and needs the minimum number of bots; otherwise it is the maximum-wait timer of that bot,
     * and starts with whoever is waiting as long as that bot still is.
     */
    private void startMixed(String waitedOut) {
        try {
            List<String> bots = new ArrayList<>();
            synchronized (this) {
                if (waitedOut == null) {
                    startPending = false;
                }
                waiting.removeIf(b -> conn(b) == null);
                boolean enough = waitedOut == null ? waiting.size() >= props.rankedMinBots()
                        : waiting.contains(waitedOut);
                if (!enough) {
                    return;
                }
                for (String b : waiting) {
                    if (bots.size() < Table.SEATS) {
                        bots.add(b);
                    }
                }
                waiting.removeAll(bots);
            }
            start("mixed", bots, Table.Rules.standard(props));
        } catch (RuntimeException e) {
            log.error("could not start a mixed table", e);
        }
    }

    private void start(String mode, List<String> bots, Table.Rules rules) {
        List<String> bySeat = new ArrayList<>(Collections.nCopies(Table.SEATS, (String) null));
        List<Integer> order = new ArrayList<>(List.of(0, 1, 2, 3, 4, 5, 6, 7));
        Collections.shuffle(order);
        for (int i = 0; i < bots.size(); i++) {
            bySeat.set(order.get(i), bots.get(i));
        }
        long seed = ThreadLocalRandom.current().nextLong(1, 1L << 31);
        Table t = new Table(UUID.randomUUID().toString().substring(0, 8), mode, seed, bySeat, engine, this, records,
                props, rules);
        for (String b : bots) {
            seated.put(b, t);
        }
        tables.execute(t);
    }

    /** The bot's game is decided; it may queue for another. */
    void release(String bot, Table t) {
        seated.remove(bot, t);
    }

    void tableClosed(Table t) {
        seated.values().removeIf(x -> x == t);
    }

    public int connectedCount() { return conns.size(); }

    public synchronized int waitingCount() {
        return waiting.size() + duelWaiting.size() + inRoom.values().stream().mapToInt(Set::size).sum();
    }

    public long liveTables() { return seated.values().stream().distinct().count(); }

    private void heartbeat() {
        try {
            long now = System.currentTimeMillis();
            long limit = props.pingSeconds() * 3000L;
            for (Conn c : conns.values()) {
                if (now - c.lastSeen() > limit) {
                    log.info("bot '{}' missed its heartbeats; closing", c.bot());
                    c.close("heartbeat timeout");
                    disconnected(c);
                } else {
                    c.send(J.objectNode().put("type", "ping").put("t", now));
                }
            }
        } catch (RuntimeException e) {
            log.warn("heartbeat pass failed", e);
        }
    }
}
