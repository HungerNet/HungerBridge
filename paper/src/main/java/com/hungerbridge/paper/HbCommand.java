package com.hungerbridge.paper;

import com.hungerbridge.common.BridgeServer;
import com.hungerbridge.common.CommonCommandHandler;
import com.hungerbridge.common.message.BridgeMessage;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.command.RemoteConsoleCommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.server.RemoteServerCommandEvent;
import org.bukkit.event.server.ServerCommandEvent;

import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * {@code /hungerbridge} ({@code /hb}). Console only: token pickups print a secret that must
 * not end up in player chat (same rule as the Fabric command). All behaviour lives in
 * {@link CommonCommandHandler}.
 *
 * <p>The sender alone does not prove that: scheduled, tick and load functions of a data pack
 * run as the {@link ConsoleCommandSender} too. Paper announces what is typed on the console or
 * sent through RCON with a {@link ServerCommandEvent} from that sender, right before running it, so
 * the command must be the one just announced. Command blocks announce theirs as well, from the
 * block; those don't count, or a function could run the line that a block announced.
 */
public final class HbCommand implements CommandExecutor, Listener {

    private record Announced(String line, long nanos) {}

    private final BridgeServer bridgeServer;
    private final AtomicReference<Announced> announced = new AtomicReference<>();

    public HbCommand(BridgeServer bridgeServer) {
        this.bridgeServer = bridgeServer;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onServerCommand(ServerCommandEvent event) {
        if (!isConsole(event.getSender())) return;
        announced.set(event.isCancelled() ? null : new Announced(normalize(event.getCommand()), System.nanoTime()));
    }

    /** A subclass whose listeners are registered separately. */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onRemoteServerCommand(RemoteServerCommandEvent event) {
        onServerCommand(event);
    }

    /** The command line without a leading slash and namespace, so that it can be compared. */
    private static String normalize(String line) {
        String[] words = line.strip().split("\\s+");
        words[0] = words[0].substring(words[0].startsWith("/") ? 1 : 0).toLowerCase(Locale.ROOT);
        words[0] = words[0].substring(words[0].indexOf(':') + 1);
        return String.join(" ", words);
    }

    private static boolean isConsole(CommandSender sender) {
        return sender instanceof ConsoleCommandSender || sender instanceof RemoteConsoleCommandSender;
    }

    private boolean isTyped(CommandSender sender, String label, String[] args) {
        if (!isConsole(sender)) return false;
        Announced last = announced.getAndSet(null);
        return last != null && System.nanoTime() - last.nanos() < TimeUnit.SECONDS.toNanos(5)
                && last.line().equals(normalize(label + " " + String.join(" ", args)));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!isTyped(sender, label, args)) {
            sender.sendMessage(PaperMessages.render(BridgeMessage.error("/" + label + " can only be used from the server console")));
            return true;
        }
        for (BridgeMessage message : CommonCommandHandler.handle(bridgeServer, args)) {
            sender.sendMessage(PaperMessages.render(message));
        }
        return true;
    }
}
