package com.ninja6.ninjaarena.stats;

import static com.ninja6.ninjaarena.message.Messages.msg;
import static com.ninja6.ninjaarena.message.Messages.text;

import com.ninja6.ninjaarena.room.RoomScreen;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;

/** The leaderboard screen, shown on the room screens' dialog and chest. Server thread only. */
public final class LeaderboardMenus implements Listener {
    private static final String PERMISSION = "ninjaarena.leaderboard";

    /** One read or shown screen; surface is null until it is shown. */
    private static final class Active {
        private RoomScreen.Screens surface;
    }

    private final Supplier<StatsStore> stats;
    private final Predicate<UUID> locked;
    private final Supplier<String> mode;
    private final RoomScreen.Screens dialog;
    private final RoomScreen.Screens chest;
    private final Executor main;
    private final Consumer<String> log;
    private final Map<UUID, Active> active = new HashMap<>();
    private boolean warned;

    public LeaderboardMenus(Supplier<StatsStore> stats, Predicate<UUID> locked, Supplier<String> mode,
            RoomScreen.Screens dialog, RoomScreen.Screens chest, Executor main, Consumer<String> log) {
        this.stats = stats;
        this.locked = locked;
        this.mode = mode;
        this.dialog = dialog;
        this.chest = chest;
        this.main = main;
        this.log = log;
    }

    /** Opens all-time wins; false, with nothing sent, during a match or while spectating. */
    public boolean open(Player player) {
        if (locked.test(player.getUniqueId())) {
            return false;
        }
        read(player, Stat.WINS, false);
        return true;
    }

    private void read(Player player, Stat stat, boolean season) {
        UUID id = player.getUniqueId();
        StatsStore store = stats.get();
        if (store == null) {
            active.remove(id);
            player.sendMessage(msg("leaderboard.disabled"));
            return;
        }
        // A newer request, a quit or a shutdown replaces or removes this and drops the result.
        Active request = new Active();
        active.put(id, request);
        Leaderboards.read(store, stat, season).whenComplete((lines, error) -> {
            try {
                main.execute(() -> loaded(player, request, stat, season, lines, error));
            } catch (org.bukkit.plugin.IllegalPluginAccessException ignored) {
                // The plugin was disabled while the read was in flight.
            }
        });
    }

    private void loaded(Player player, Active request, Stat stat, boolean season, List<Component> lines,
            Throwable error) {
        UUID id = player.getUniqueId();
        if (active.get(id) != request) {
            return;
        }
        if (!player.isConnected() || locked.test(id)) {
            active.remove(id);
        } else if (!player.hasPermission(PERMISSION)) {
            active.remove(id);
            player.sendMessage(msg("command.no-permission"));
        } else if (error != null) {
            active.remove(id);
            player.sendMessage(msg("leaderboard.unavailable"));
        } else {
            show(player, request, stat, season, lines);
        }
    }

    /** The chest shows the lines only as item lore, so there the shown board gets an item of its own. */
    private RoomScreen screen(Stat stat, boolean season, List<Component> lines, boolean asChest) {
        List<RoomScreen.Option> options = new ArrayList<>();
        if (asChest) {
            options.add(new RoomScreen.Option(name(stat), Material.WRITTEN_BOOK,
                    (player, values) -> read(player, stat, season)));
        }
        options.add(new RoomScreen.Option(text(season ? "leaderboard.screen.all-time" : "leaderboard.screen.season"),
                Material.CLOCK, (player, values) -> read(player, stat, !season)));
        for (Stat other : Stat.values()) {
            if (other != stat) {
                options.add(new RoomScreen.Option(name(other), Material.PAPER,
                        (player, values) -> read(player, other, season)));
            }
        }
        return new RoomScreen(text("leaderboard.screen.title"),
                lines.stream().map(PlainTextComponentSerializer.plainText()::serialize).toList(),
                List.copyOf(options), null, text("leaderboard.screen.close"));
    }

    private static String name(Stat stat) {
        return text("leaderboard.screen.stat." + stat.column().replace('_', '-'));
    }

    private void show(Player player, Active request, Stat stat, boolean season, List<Component> lines) {
        request.surface = mode.get().equalsIgnoreCase("chest") ? chest : dialog;
        try {
            render(player, request, screen(stat, season, lines, request.surface == chest));
        } catch (RuntimeException | LinkageError failure) {
            if (request.surface == chest) {
                active.remove(player.getUniqueId(), request);
                throw failure;
            }
            if (!warned) {
                warned = true;
                log.accept("Leaderboard dialog unavailable; using chest menus. Set rooms.menu to chest. "
                        + failure.getClass().getSimpleName());
            }
            request.surface = chest;
            try {
                render(player, request, screen(stat, season, lines, true));
            } catch (RuntimeException | LinkageError fallbackFailure) {
                active.remove(player.getUniqueId(), request);
                throw fallbackFailure;
            }
        }
    }

    private void render(Player player, Active shown, RoomScreen screen) {
        UUID owner = player.getUniqueId();
        shown.surface.show(player, screen, (presser, index, values) -> {
            if (!presser.getUniqueId().equals(owner) || active.get(owner) != shown) {
                return;
            }
            active.remove(owner);
            shown.surface.close(presser);
            if (index < 0 || index >= screen.options().size() || locked.test(owner)) {
                return;
            }
            if (!presser.hasPermission(PERMISSION)) {
                presser.sendMessage(msg("command.no-permission"));
                return;
            }
            screen.options().get(index).action().run(presser, values);
        });
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        active.remove(event.getPlayer().getUniqueId());
    }

    public void closeAll(Function<UUID, Player> players) {
        for (var entry : Map.copyOf(active).entrySet()) {
            Player player = players.apply(entry.getKey());
            if (player != null && entry.getValue().surface != null) {
                entry.getValue().surface.close(player);
            }
        }
        active.clear();
    }
}
