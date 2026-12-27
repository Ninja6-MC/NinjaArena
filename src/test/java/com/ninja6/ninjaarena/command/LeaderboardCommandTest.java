package com.ninja6.ninjaarena.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;

class LeaderboardCommandTest {

    private final List<String> messages = new ArrayList<>();
    private final List<Player> opened = new ArrayList<>();
    private final LeaderboardCommand command = new LeaderboardCommand(null, () -> null);

    private <T extends CommandSender> T sender(Class<T> type) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (proxy, method, args) -> {
                    if (method.getName().equals("sendMessage")) {
                        messages.add(PlainTextComponentSerializer.plainText().serialize((Component) args[0]));
                        return null;
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    throw new UnsupportedOperationException(method.getName());
                }));
    }

    @Test
    void aPlayerWithoutArgumentsGetsTheScreenAndNoChat() {
        command.setScreen(opened::add);
        Player player = sender(Player.class);
        command.execute(player, "narena", new String[0]);
        assertEquals(List.of(player), opened);
        assertTrue(messages.isEmpty());
    }

    @Test
    void theConsoleAPlayerWithArgumentsAndARefusedScreenStayInChat() {
        command.setScreen(opened::add);
        command.execute(sender(ConsoleCommandSender.class), "narena", new String[0]);
        assertEquals("Usage: /narena leaderboard <stat> [all_time|season]", messages.getFirst());
        assertTrue(messages.get(1).startsWith("Stats: wins, "));
        messages.clear();
        command.execute(sender(Player.class), "narena", new String[] {"wins"});
        assertEquals(List.of("Arena stats are disabled."), messages);
        assertTrue(opened.isEmpty());
        messages.clear();
        command.setScreen(player -> false);
        command.execute(sender(Player.class), "narena", new String[0]);
        assertEquals("Usage: /narena leaderboard <stat> [all_time|season]", messages.getFirst());
    }
}
