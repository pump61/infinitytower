package com.eternity.infinitytower.listener;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.party.Party;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.UUID;

public final class PlayerConnectionListener implements Listener {

    private final InfinityTower plugin;

    public PlayerConnectionListener(InfinityTower plugin) {
        this.plugin = plugin;
    }

    /**
     * Quem entra com estado de dungeon sobrando (servidor caiu no meio da run, versão antiga do
     * plugin, sessão fantasma) é destravado sozinho: sai do mundo das arenas e volta ao normal.
     * Não depende de staff nem de restart.
     */
    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        final UUID id = event.getPlayer().getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player p = Bukkit.getPlayer(id);
            if (p == null || !p.isOnline() || plugin.getInfinityTowerManager() == null) return;
            var sm = plugin.getInfinityTowerManager().getSessionManager();
            if (sm.needsRecovery(p)) sm.recover(p, "JOIN");
        }, 5L);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) {
        handleDisconnect(event.getPlayer());
    }

    // PlayerKickEvent não é tratado de propósito: pode ser cancelado por outro plugin, e um kick
    // que acontece de verdade sempre dispara PlayerQuitEvent.

    private void handleDisconnect(Player player) {
        if (player == null) return;

        final UUID id = player.getUniqueId();

        // 1) Se estiver em dungeon, encerra sessão por disconnect
        try {
            if (plugin.getInfinityTowerManager() != null && plugin.getInfinityTowerManager().getSessionManager() != null) {
                plugin.getInfinityTowerManager().getSessionManager().handlePlayerQuit(player);
            }
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE,
                    "Falha ao tirar " + player.getName() + " da dungeon na desconexão", t);
        }

        // 2) Party cleanup (líder disband / membro remove)
        try {
            if (plugin.getPartyManager() != null) {
                Party party = plugin.getPartyManager().getParty(id);
                if (party != null) {
                    if (party.isLeader(id)) {
                        // ✅ precisa existir no PartyManager
                        plugin.getPartyManager().disbandByLeader(id);
                    } else {
                        // ✅ precisa existir no PartyManager
                        plugin.getPartyManager().leaveById(id);
                    }
                }
            }
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE,
                    "Falha ao tirar " + player.getName() + " da party na desconexão", t);
        }
    }
}