package showcase;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.minestom.server.MinecraftServer;
import net.minestom.server.entity.Player;
import net.minestom.server.event.GlobalEventHandler;
import net.minestom.server.event.player.AsyncPlayerConfigurationEvent;
import net.minestom.server.event.player.PlayerPacketOutEvent;
import net.minestom.server.event.server.ServerListPingEvent;
import net.minestom.server.event.server.ServerTickMonitorEvent;
import net.minestom.server.ping.Status;
import net.minestom.server.timer.TaskSchedule;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/** Who may come in, what the server list says, and the numbers behind the Tab key. */
public final class Door {
    private static final int MAX_PLAYERS = 20;

    private final Map<Player, LongAdder> packets = new ConcurrentHashMap<>();
    private volatile double tickTime;

    public Door(GlobalEventHandler events) throws IOException {
        byte[] icon;
        try (var in = Door.class.getResourceAsStream("/server-icon.png")) { icon = in == null ? null : in.readAllBytes(); }
        events.addListener(AsyncPlayerConfigurationEvent.class, event -> admit(event.getPlayer()));
        events.addListener(PlayerPacketOutEvent.class, event -> packets.computeIfAbsent(event.getPlayer(), _ -> new LongAdder()).increment());
        events.addListener(ServerTickMonitorEvent.class, event -> tickTime = event.getTickMonitor().getTickTime());
        events.addListener(ServerListPingEvent.class, event -> {
            var status = Status.builder(event.getStatus())
                    .description(Component.text("WorldSeed Entity Engine", NamedTextColor.GREEN)
                            .append(Component.text("\nAnimated Blockbench models, no client mod", NamedTextColor.GRAY)))
                    .playerInfo(MinecraftServer.getConnectionManager().getOnlinePlayerCount(), MAX_PLAYERS);
            event.setStatus((icon == null ? status : status.favicon(icon)).build());
        });
        MinecraftServer.getSchedulerManager().scheduleTask(this::everySecond, TaskSchedule.seconds(1), TaskSchedule.seconds(1));
    }

    /** Turns away players when the server is full, and ends an older connection of the same account. */
    private void admit(Player player) {
        var online = MinecraftServer.getConnectionManager();
        for (int wait = 0; wait < 40; wait++) {
            var old = online.getOnlinePlayers().stream().filter(p -> p != player && p.getUuid().equals(player.getUuid())).findFirst();
            if (old.isEmpty()) break;
            if (wait == 0) old.get().kick(Component.text("You joined from another place."));
            LockSupport.parkNanos(50_000_000);
        }
        if (online.getOnlinePlayers().stream().filter(p -> p != player).count() >= MAX_PLAYERS)
            player.kick(Component.text("The demo is full. Please try again in a few minutes."));
    }

    private void everySecond() {
        var online = MinecraftServer.getConnectionManager().getOnlinePlayers();
        packets.keySet().retainAll(online);
        for (Player player : online) {
            long sent = packets.computeIfAbsent(player, _ -> new LongAdder()).sumThenReset();
            player.sendPlayerListHeaderAndFooter(
                    Component.text("\n   WorldSeed Entity Engine   \n", TextColor.color(57, 200, 73)),
                    Component.text("\n").append(value(String.format("%,d", sent), " packets/s")).append(Component.text("     "))
                            .append(value(String.format("%.1f", tickTime), " ms/tick")).append(Component.text("\n")));
        }
    }

    private static Component value(String number, String unit) {
        return Component.text(number, NamedTextColor.WHITE).append(Component.text(unit, NamedTextColor.GRAY));
    }
}
