package com.ninja6.ninjaarena.stats;

import static com.ninja6.ninjaarena.stats.Records.ALICE;
import static com.ninja6.ninjaarena.stats.Records.BOB;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.ninja6.ninjaarena.room.RoomScreen;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.logging.Logger;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerQuitEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The screen over a real SQLite store; the queue stands in for the server thread. */
class LeaderboardMenusTest {

    @TempDir
    Path dir;

    private record Shown(RoomScreen screen, RoomScreen.Press press) { }

    private static final class Surface implements RoomScreen.Screens {
        private final List<Shown> shown = new ArrayList<>();
        private int closes;
        private boolean fail;

        @Override
        public void show(Player player, RoomScreen screen, RoomScreen.Press press) {
            if (fail) {
                throw new IllegalStateException("unavailable");
            }
            shown.add(new Shown(screen, press));
        }

        @Override
        public void close(Player player) {
            closes++;
        }
    }

    private final BlockingQueue<Runnable> main = new LinkedBlockingQueue<>();
    private final List<String> messages = new ArrayList<>();
    private final List<String> warnings = new ArrayList<>();
    private final Surface dialog = new Surface();
    private final Surface chest = new Surface();
    private boolean connected = true;
    private boolean permitted = true;
    private boolean locked;
    private String mode = "dialog";
    private StatsStore real;
    private StatsStore store;
    private LeaderboardMenus menus;
    private final Player player = (Player) Proxy.newProxyInstance(Player.class.getClassLoader(),
            new Class<?>[] {Player.class}, (proxy, method, args) -> switch (method.getName()) {
                case "getUniqueId" -> ALICE;
                case "isConnected" -> connected;
                case "hasPermission" -> permitted && args[0].equals("ninjaarena.leaderboard");
                case "sendMessage" -> {
                    messages.add(PlainTextComponentSerializer.plainText().serialize((Component) args[0]));
                    yield null;
                }
                default -> throw new UnsupportedOperationException(method.getName());
            });

    @BeforeEach
    void open() throws Exception {
        ConnectionSource source = Records.sqliteSource(dir.resolve("stats.db"));
        real = new StatsStore(() -> StatsDatabase.open(source, Dialect.SQLITE, "na_"), "Season 1",
                Logger.getAnonymousLogger(), Instant::now, Duration.ofMillis(20), Duration.ofMillis(80));
        real.connect();
        real.record(Records.match(Records.player(ALICE, "Alice", 2, 0, 5, 0, 0, 0),
                Records.player(BOB, "Bob", 1, 0, 9, 0, 0, 0)));
        store = real;
        menus = new LeaderboardMenus(() -> store, id -> locked, () -> mode, dialog, chest, main::add, warnings::add);
    }

    @AfterEach
    void close() {
        real.close(Duration.ofSeconds(5));
    }

    /** Waits for the read to reach the server thread, without running it. */
    private Runnable completed() throws InterruptedException {
        Runnable task = main.poll(10, TimeUnit.SECONDS);
        assertTrue(task != null, "the read did not complete");
        return task;
    }

    private void openScreen() throws InterruptedException {
        assertTrue(menus.open(player));
        completed().run();
    }

    private void press(Shown shown, String label) {
        List<String> labels = shown.screen().options().stream().map(RoomScreen.Option::label).toList();
        assertTrue(labels.contains(label), labels.toString());
        shown.press().run(player, labels.indexOf(label), Map.of());
    }

    @Test
    void opensAllTimeWinsOnceTheReadReturnsToTheServerThread() throws Exception {
        assertTrue(menus.open(player));
        Runnable result = completed();
        assertTrue(dialog.shown.isEmpty());
        result.run();
        RoomScreen screen = dialog.shown.getLast().screen();
        assertEquals("Arena leaderboards", screen.title());
        assertEquals(List.of("Top 10 - wins (all-time)", "1. Alice - 2", "2. Bob - 1"), screen.lines());
        assertEquals(List.of("Show current season", "Rounds won", "Player kills", "Enemy kills", "Deaths",
                "Best overrun", "Matches played"), screen.options().stream().map(RoomScreen.Option::label).toList());
        assertEquals("Close", screen.exit());
        assertTrue(messages.isEmpty());
    }

    @Test
    void buttonsSwitchTheStatAndThePeriodAndKeepTheOther() throws Exception {
        openScreen();
        press(dialog.shown.getLast(), "Player kills");
        completed().run();
        assertEquals(List.of("Top 10 - player kills (all-time)", "1. Bob - 9", "2. Alice - 5"),
                dialog.shown.getLast().screen().lines());
        press(dialog.shown.getLast(), "Show current season");
        completed().run();
        assertEquals("Top 10 - player kills (Season 1)", dialog.shown.getLast().screen().lines().getFirst());
        press(dialog.shown.getLast(), "Wins");
        completed().run();
        assertEquals("Top 10 - wins (Season 1)", dialog.shown.getLast().screen().lines().getFirst());
        press(dialog.shown.getLast(), "Show all-time");
        completed().run();
        assertEquals("Top 10 - wins (all-time)", dialog.shown.getLast().screen().lines().getFirst());
    }

    @Test
    void anOldOrClosedScreenDoesNothingWhenPressed() throws Exception {
        openScreen();
        Shown old = dialog.shown.getLast();
        press(old, "Deaths");
        press(old, "Deaths");
        completed().run();
        assertTrue(main.isEmpty());
        assertEquals(2, dialog.shown.size());
        Shown current = dialog.shown.getLast();
        current.press().run(player, -1, Map.of());
        assertEquals(2, dialog.closes);
        press(current, "Wins");
        real.flush().get(10, TimeUnit.SECONDS);
        assertTrue(main.isEmpty());
    }

    @Test
    void disabledStatsAndAFailedReadAreToldInChat() throws Exception {
        store = null;
        assertTrue(menus.open(player));
        assertEquals(List.of("Arena stats are disabled."), messages);
        assertTrue(main.isEmpty());
        messages.clear();
        store = real;
        real.close(Duration.ofSeconds(5));
        openScreen();
        assertEquals(List.of("Arena stats are temporarily unavailable."), messages);
        assertTrue(dialog.shown.isEmpty());
    }

    @Test
    void aMissingSeasonIsToldOnTheScreenWithAWayBack() throws Exception {
        openScreen();
        real.flush().get(10, TimeUnit.SECONDS);
        try (var connection = Records.sqliteSource(dir.resolve("stats.db")).connect();
                var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE na_seasons SET ended_at = started_at");
        }
        press(dialog.shown.getLast(), "Show current season");
        completed().run();
        assertEquals(List.of("No active Arena season."), dialog.shown.getLast().screen().lines());
        press(dialog.shown.getLast(), "Show all-time");
        completed().run();
        assertEquals("Top 10 - wins (all-time)", dialog.shown.getLast().screen().lines().getFirst());
    }

    @Test
    void nothingOpensForAPlayerWhoLeftBeforeTheReadCompleted() throws Exception {
        assertTrue(menus.open(player));
        Runnable result = completed();
        connected = false;
        result.run();
        connected = true;
        assertTrue(menus.open(player));
        result = completed();
        menus.onQuit(new PlayerQuitEvent(player, Component.empty(), PlayerQuitEvent.QuitReason.DISCONNECTED));
        result.run();
        assertTrue(dialog.shown.isEmpty());
        assertTrue(chest.shown.isEmpty());
        assertTrue(messages.isEmpty());
    }

    @Test
    void aMatchOrSpectatingKeepsTheScreenShut() throws Exception {
        assertTrue(menus.open(player));
        Runnable result = completed();
        locked = true;
        result.run();
        assertTrue(dialog.shown.isEmpty());
        assertFalse(menus.open(player));
        locked = false;
        openScreen();
        locked = true;
        press(dialog.shown.getLast(), "Deaths");
        assertEquals(1, dialog.closes);
        real.flush().get(10, TimeUnit.SECONDS);
        assertTrue(main.isEmpty());
        assertTrue(messages.isEmpty());
    }

    @Test
    void aLostPermissionIsRefusedBeforeShowingAndOnAPress() throws Exception {
        assertTrue(menus.open(player));
        Runnable result = completed();
        permitted = false;
        result.run();
        assertTrue(dialog.shown.isEmpty());
        permitted = true;
        openScreen();
        permitted = false;
        press(dialog.shown.getLast(), "Deaths");
        assertEquals(2, messages.size());
        assertEquals("You do not have permission to use this command.", messages.getLast());
    }

    @Test
    void chestModeAndAFailedDialogUseTheChestAndWarnOnce() throws Exception {
        dialog.fail = true;
        openScreen();
        assertEquals("Wins", chest.shown.getLast().screen().options().getFirst().label());
        press(chest.shown.getLast(), "Deaths");
        completed().run();
        assertEquals(2, chest.shown.size());
        assertEquals("Deaths", chest.shown.getLast().screen().options().getFirst().label());
        assertEquals(1, warnings.size());
        mode = "chest";
        openScreen();
        assertEquals(3, chest.shown.size());
        assertEquals(List.of("Wins", "Show current season", "Rounds won", "Player kills", "Enemy kills",
                "Deaths", "Best overrun", "Matches played"), chest.shown.getLast().screen().options().stream()
                .map(RoomScreen.Option::label).toList());
        press(chest.shown.getLast(), "Wins");
        completed().run();
        assertEquals("Top 10 - wins (all-time)", chest.shown.getLast().screen().lines().getFirst());
        assertEquals(1, warnings.size());
    }

    @Test
    void shutdownClosesTheScreenAndDropsAReadInFlight() throws Exception {
        openScreen();
        menus.closeAll(id -> player);
        assertEquals(1, dialog.closes);
        assertTrue(menus.open(player));
        Runnable result = completed();
        menus.closeAll(id -> player);
        result.run();
        assertEquals(1, dialog.closes);
        assertEquals(1, dialog.shown.size());
    }
}
