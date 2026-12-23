package com.eternity.infinitytower.listener;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.util.TextUtil;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerBackpack;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.InventoryHolder;

import java.util.Locale;

/**
 * Impede abrir mochilas do Slimefun (SlimefunBackpack/EnderBackpack/etc, todas
 * expõem InventoryHolder como PlayerBackpack) enquanto o player está dentro de
 * uma dungeon. Sem isso, o player consegue guardar itens restritos (proibidos
 * pelo ItemRestrictionManager na entrada) dentro da mochila e usá-los lá dentro.
 */
public final class TowerBackpackListener implements Listener {

    private final InfinityTower plugin;

    public TowerBackpackListener(InfinityTower plugin) {
        this.plugin = plugin;
    }

    private boolean isInDungeonByTag(Player p) {
        for (String t : p.getScoreboardTags()) {
            if (t != null && t.startsWith(CommandWhitelistListener.PLAYER_TAG_PREFIX)) return true;
        }
        return false;
    }

    private String msg(String path, String def) {
        return TextUtil.color(TextUtil.withIcon(plugin.getLang().getString(path, def)));
    }

    @EventHandler(priority = EventPriority.LOW, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent event) {

        InventoryHolder holder = event.getInventory().getHolder(false);
        if (!(holder instanceof PlayerBackpack)) return;

        HumanEntity human = event.getPlayer();
        if (!(human instanceof Player)) return;

        Player p = (Player) human;

        if (p.hasPermission("infinitytower.admin") || p.hasPermission("infinitytower.commandbypass")) return;

        var sessionManager = plugin.getInfinityTowerManager().getSessionManager();
        boolean inSession = sessionManager.isInSession(p);
        if (!inSession) return;

        event.setCancelled(true);
        p.sendMessage(msg(
                "messages.backpack_blocked_in_dungeon",
                "&cVocê não pode abrir mochilas dentro da dungeon."
        ));
    }
}
