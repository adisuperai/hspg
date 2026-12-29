package com.bgarena.modules.match.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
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
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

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

/** Who is connected, who is waiting, and which tables each bot sits at. */
@Service
public class Lobby {
    private static final Logger log = LoggerFactory.getLogger(Lobby.class);
    private static final JsonNodeFactory J = JsonNodeFactory.instance;

    private final ArenaProperties props;
    private final EngineClient engine;
    private final RecordService records;
    private final RoomService rooms;
    private final Map<String, Conn> conns = new ConcurrentHashMap<>();
    private final Map<String, Desk> desks = new ConcurrentHashMap<>(); // changed only while holding this
    private final Set<String> waiting = new LinkedHashSet<>(); // guarded by this
    private final Set<String> duelWaiting = new LinkedHashSet<>(); // guarded by this
    private final Map<String, Set<String>> inRoom = new HashMap<>(); // who waits in each room; guarded by this
    private final Map<String, Series> series = new HashMap<>(); // by room; guarded by this
    private final Map<Table, Series> playing = new HashMap<>(); // the room tables that are open; guarded by this
    private boolean startPending; // guarded by this
    private final ExecutorService tables = Executors.newCachedThreadPool();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();

    /** After a game that broke off, how long a room waits before it opens another. */
    private static final long RETRY_MS = 15_000;

    /**
     * All tables of one bot. Only the games of one series are ever played side by side. The states of
     * all of them are numbered together, so the seq an action quotes also says which game it is for.
     */
    private static final class Desk {
        final Set<Table> tables = ConcurrentHashMap.newKeySet();
        final Map<Long, Table> bySeq = new ConcurrentHashMap<>();
        final AtomicLong seq = new AtomicLong();
    }

    /** The games a room was asked to play between the same bots. Guarded by the lobby. */
    private static final class Series {
        final List<String> bots;
        final int total;
        final int sideBySide;
        int remaining; // not started yet
        int running;
        int finished;
        long notBefore;

        Series(List<String> bots, int total, int sideBySide) {
            this.bots = List.copyOf(bots);
            this.total = total;
            this.remaining = total;
            this.sideBySide = Math.min(total, sideBySide);
        }

        SeriesView view() {
            return new SeriesView(bots, total, finished, running, remaining);
        }
    }

    public record SeriesView(List<String> bots, int total, int finished, int running, int remaining) {
    }

    public record TableView(String id, String mode, String room, boolean mixed, List<String> bots, int turn,
            long startedAt) {
    }

    public record RoomView(String name, RoomSettings settings, List<String> waiting, TableView live, SeriesView series) {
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
        Desk desk = desks.get(c.bot());
        List<Table> open = desk == null ? List.of() : desk.tables.stream().filter(t -> t.hasSeat(c.bot())).toList();
        boolean resumed = !open.isEmpty();
        ObjectNode w = J.objectNode().put("type", "welcome").put("bot", c.bot());
        w.put("turn_seconds", props.turnSeconds()).put("max_actions_per_turn", props.maxActionsPerTurn());
        w.put("ping_seconds", props.pingSeconds()).put("resumed", resumed);
        c.send(w);
        log.info("bot '{}' connected{}", c.bot(), resumed ? " and resumed " + open.size() + " table(s)" : "");
        open.forEach(t -> t.offer(new Table.ReconnectEvent(c.bot())));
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
        Desk desk = desks.get(c.bot());
        if (desk != null) {
            // One game of several is over and the bot asks for the next: it gets it without asking.
            if (room != null && desk.tables.stream().allMatch(t -> RoomService.normal(room).equals(t.room()))) {
                return;
            }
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

    /** Starts what is due without anyone pressing start: more of a series, or an automatic first game. */
    private synchronized void proceed(String room, RoomSettings settings) {
        if (series.containsKey(room)) {
            fill(room);
        } else if (settings.autoStart()) {
            List<String> here = present(room);
            if (here.size() >= 2 && liveIn(room) == null) {
                rooms.change(room, settings.withAutoStart(false)); // first: it is meant to happen once
                startRoom(room, here.subList(0, 2), 1);
            }
        }
    }

    /** Opens tables until as many are on as may be at once, or a bot is away, or none are left to play. */
    private synchronized void fill(String room) {
        Series s = series.get(room);
        RoomSettings settings = s == null ? null : rooms.settings(room).orElse(null);
        if (settings == null) {
            return;
        }
        while (s.remaining > 0 && s.running < s.sideBySide && System.currentTimeMillis() >= s.notBefore
                && s.bots.stream().allMatch(b -> canPlayIn(room, b))) {
            s.remaining--;
            s.running++;
            s.bots.forEach(this::stopWaiting);
            List<String> seats = new ArrayList<>();
            s.bots.forEach(b -> seats.addAll(Collections.nCopies(Table.SEATS / settings.mostBots(), b)));
            // A bot answers its games one after another, so each game must wait for the others too.
            Table t = start("room", seats, new Table.Rules(room, settings, settings.turnSeconds() * s.sideBySide,
                    s.total > 1));
            playing.put(t, s);
            rooms.touch(room);
        }
    }

    private boolean canPlayIn(String room, String bot) {
        if (conn(bot) == null) {
            return false;
        }
        Desk desk = desks.get(bot);
        return desk == null ? inRoom.getOrDefault(room, Set.of()).contains(bot)
                : desk.tables.stream().allMatch(t -> room.equals(t.room()));
    }

    private synchronized List<String> present(String room) {
        return inRoom.getOrDefault(room, Set.of()).stream().filter(b -> conn(b) != null).toList();
    }

    /**
     * Seats these waiting bots, four seats each or one each as the room is set, for this many games,
     * several of them at once. Built-in bots take the seats that are left.
     * Returns null when the first game started, otherwise why not.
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
        series.put(room, new Series(bots, games, props.roomParallel()));
        fill(room);
        return null;
    }

    /** What is on is played to its end; nothing more is started. */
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

    private Stream<Table> openTables() {
        return desks.values().stream().flatMap(d -> d.tables.stream()).distinct();
    }

    /** The game of this room that has been on the longest. */
    private Table liveIn(String room) {
        return openTables().filter(t -> room.equals(t.room())).min(Comparator.comparingLong(Table::startedAt)).orElse(null);
    }

    public synchronized RoomView room(String name, RoomSettings settings) {
        Table t = liveIn(name);
        Series s = series.get(name);
        return new RoomView(name, settings, present(name), t == null ? null : t.view(), s == null ? null : s.view());
    }

    public LobbyView view() {
        Map<String, RoomSettings> all = rooms.all();
        synchronized (this) {
            return new LobbyView(all.entrySet().stream().map(e -> room(e.getKey(), e.getValue())).toList(),
                    List.copyOf(duelWaiting), List.copyOf(waiting),
                    openTables().map(Table::view).toList());
        }
    }

    public void action(Conn c, long seq, int action) {
        Desk desk = desks.get(c.bot());
        List<Table> open = desk == null ? List.of() : List.copyOf(desk.tables);
        Table t = desk == null ? null : desk.bySeq.get(seq);
        if (t == null && open.size() > 1) {
            c.send(J.objectNode().put("type", "rejected").put("seq", seq)
                    .put("reason", "stale: state " + seq + " is not the current one of any of your games"));
            return;
        }
        if (t == null && !open.isEmpty()) {
            t = open.get(0); // it knows what the current state is and says so
        }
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

    private synchronized Table start(String mode, List<String> bots, Table.Rules rules) {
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
            desks.computeIfAbsent(b, x -> new Desk()).tables.add(t);
        }
        tables.execute(t);
        return t;
    }

    /** The number for the next state of this bot at this table; it takes the place of the seat's last one. */
    long nextSeq(String bot, Table t, long last) {
        Desk desk = desks.get(bot);
        if (desk == null) {
            return last + 1; // already released; nobody will answer
        }
        long seq = desk.seq.incrementAndGet();
        desk.bySeq.remove(last, t);
        desk.bySeq.put(seq, t);
        return seq;
    }

    /** The bot's game is decided; with no other game on, it may queue again. */
    synchronized void release(String bot, Table t) {
        Desk desk = desks.get(bot);
        if (desk != null) {
            desk.tables.remove(t);
            desk.bySeq.values().removeIf(x -> x == t);
            if (desk.tables.isEmpty()) {
                desks.remove(bot);
            }
        }
    }

    /** saved: the game was played to its end and is in the records. */
    synchronized void tableClosed(Table t, boolean saved) {
        List.copyOf(desks.keySet()).forEach(b -> release(b, t));
        Series s = playing.remove(t);
        if (s == null) {
            return;
        }
        s.running--;
        if (saved) {
            s.finished++;
        } else {
            s.remaining++;
            s.notBefore = System.currentTimeMillis() + RETRY_MS;
        }
        if (series.get(t.room()) != s) {
            return; // stopped
        }
        if (s.finished == s.total) {
            series.remove(t.room());
        } else if (saved) {
            fill(t.room());
        } else if (!timer.isShutdown()) {
            timer.schedule(() -> fill(t.room()), RETRY_MS + 100, TimeUnit.MILLISECONDS);
        }
    }

    public int connectedCount() { return conns.size(); }

    public synchronized int waitingCount() {
        return waiting.size() + duelWaiting.size() + inRoom.values().stream().mapToInt(Set::size).sum();
    }

    public long liveTables() { return openTables().count(); }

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
