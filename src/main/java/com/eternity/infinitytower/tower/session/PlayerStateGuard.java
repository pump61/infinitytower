package com.eternity.infinitytower.tower.session;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.listener.CommandWhitelistListener;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Tudo que a InfinityTower muda num jogador, e como desfazer.
 *
 * Ao entrar numa sessão o jogador recebe uma marca no PersistentDataContainer (fica salva no
 * playerdata, então sobrevive a relog, restart e crash do servidor). Ela só sai quando ele é
 * liberado de verdade ({@link #release}). Se o servidor cair no meio da dungeon (nenhum end()
 * roda), o jogador volta com a marca e o {@link SessionManager#recover} desfaz o estado dele
 * ao entrar, sem precisar de restart nem de staff.
 *
 * A liberação só mexe no que é da InfinityTower: gamemode/voo/colisão/invisibilidade aplicados
 * pela dungeon e as tags itower_player:*. Não toca em permissão, região ou estado de outro plugin.
 */
public final class PlayerStateGuard {

    private final InfinityTower plugin;
    private final NamespacedKey markerKey;

    public PlayerStateGuard(InfinityTower plugin) {
        this.plugin = plugin;
        this.markerKey = new NamespacedKey(plugin, "active_dungeon");
    }

    // quem podia voar ao entrar (VIP com /fly) volta podendo; a dungeon desliga o voo
    private final java.util.Set<UUID> couldFly = new java.util.HashSet<>();

    /** Marca o jogador como "dentro de uma dungeon" (dungeonId|arena|sessão). */
    void mark(Player p, DungeonSession s) {
        if (p.getGameMode() == GameMode.SURVIVAL && p.getAllowFlight()) couldFly.add(p.getUniqueId());
        try {
            p.getPersistentDataContainer().set(markerKey, PersistentDataType.STRING,
                    s.getDungeonId() + "|" + s.getArenaIndex() + "|" + s.getSessionId());
        } catch (Throwable t) {
            plugin.getLogger().warning("Não consegui marcar " + p.getName() + " como em dungeon: " + t);
        }
    }

    public boolean isMarked(Player p) {
        return p.getPersistentDataContainer().has(markerKey, PersistentDataType.STRING);
    }

    /** [dungeonId, arenaIndex, sessionId] da marca, ou null. */
    public String[] marker(Player p) {
        String raw = p.getPersistentDataContainer().get(markerKey, PersistentDataType.STRING);
        if (raw == null) return null;
        String[] parts = raw.split("\\|", -1);
        return parts.length == 3 ? parts : null;
    }

    public List<String> legacyTags(Player p) {
        List<String> out = new ArrayList<>();
        for (String t : p.getScoreboardTags()) {
            if (t != null && t.startsWith(CommandWhitelistListener.PLAYER_TAG_PREFIX)) out.add(t);
        }
        return out;
    }

    /**
     * Saída definitiva da dungeon: remove a marca e as tags e devolve o estado de jogo normal.
     * Seguro de chamar em qualquer jogador, várias vezes.
     */
    void release(Player p) {
        if (p == null) return;

        try {
            p.getPersistentDataContainer().remove(markerKey);
            for (String t : legacyTags(p)) p.removeScoreboardTag(t);

            p.setInvisible(false);
            p.setCollidable(true);
            if (p.getGameMode() == GameMode.SPECTATOR || p.getGameMode() == GameMode.ADVENTURE) {
                p.setGameMode(GameMode.SURVIVAL);
            }
            if (p.getGameMode() == GameMode.SURVIVAL) {
                p.setFlying(false);
                p.setAllowFlight(false);
            }
        } catch (Throwable t) {
            plugin.getLogger().warning("Falha ao liberar o estado de " + p.getName() + ": " + t);
        }

        // Ressincronização real 1 tick depois (o teleporte de volta já foi processado): troca de
        // modo de verdade, que recalcula as permissões de construir/interagir no servidor e reenvia
        // tudo pro client. Foi exatamente isso (creative -> survival na mão) que destravou a
        // jogadora em 2026-08-22; /gamemode survival em quem já está em survival não faz nada.
        UUID id = p.getUniqueId();
        final boolean fly = couldFly.remove(id);
        Runnable resync = () -> {
            Player online = Bukkit.getPlayer(id);
            if (online == null || !online.isOnline()) return;
            if (plugin.getInfinityTowerManager() != null
                    && plugin.getInfinityTowerManager().getSessionManager().isInSession(online)) return;
            hardResync(online);
            if (fly && online.getGameMode() == GameMode.SURVIVAL) online.setAllowFlight(true);
        };
        if (plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin, resync);
        else resync.run();
    }

    /** Troca real de gamemode (survival -> adventure -> survival) + reenvio do inventário. */
    void hardResync(Player p) {
        try {
            if (p.getGameMode() == GameMode.SURVIVAL) {
                p.setGameMode(GameMode.ADVENTURE);
                p.setGameMode(GameMode.SURVIVAL);
                if (p.getGameMode() != GameMode.SURVIVAL) {
                    // outro plugin cancelou a volta: nunca deixar o jogador em adventure
                    p.setGameMode(GameMode.SURVIVAL);
                    if (p.getGameMode() != GameMode.SURVIVAL) {
                        plugin.getLogger().warning("Outro plugin impediu " + p.getName()
                                + " de voltar pro survival (está em " + p.getGameMode() + ").");
                    }
                }
            }
            p.updateInventory();
        } catch (Throwable t) {
            plugin.getLogger().warning("Falha na ressincronização de " + p.getName() + ": " + t);
        }
    }
}
