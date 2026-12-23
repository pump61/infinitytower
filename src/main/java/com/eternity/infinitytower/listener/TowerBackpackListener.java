package com.eternity.infinitytower.listener;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.util.TextUtil;
import io.github.thebusybiscuit.slimefun4.api.events.PlayerRightClickEvent;
import io.github.thebusybiscuit.slimefun4.api.player.PlayerBackpack;
import io.github.thebusybiscuit.slimefun4.implementation.items.backpacks.SlimefunBackpack;
import org.bukkit.Bukkit;
import org.bukkit.entity.HumanEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.Inventory;

/**
 * Impede usar mochilas do Slimefun dentro da dungeon (senão dá pra levar itens proibidos nelas).
 *
 * NUNCA cancelar o InventoryOpenEvent de uma mochila. O BackpackListener do Slimefun registra
 * "jogador X está com a mochila aberta" logo depois de abrir, sem conferir se abriu mesmo, e só
 * apaga no InventoryCloseEvent. Com a abertura cancelada o fechamento nunca vem: o registro fica
 * preso por UUID (não sai nem no relog) e o Slimefun passa a negar mochila, NPC e shulker pro
 * jogador até o servidor reiniciar. Era essa a causa do "terminei a torre e não consigo mexer em
 * nada" (ago-dez/2026).
 *
 * Por isso: barra o clique ANTES do Slimefun começar a abrir; e, se alguma mochila abrir por outro
 * caminho, deixa abrir travada e fecha no tick seguinte, o que limpa o registro.
 */
public final class TowerBackpackListener implements Listener {

    private final InfinityTower plugin;

    public TowerBackpackListener(InfinityTower plugin) {
        this.plugin = plugin;
    }

    private boolean isRestricted(HumanEntity human) {
        if (!(human instanceof Player p)) return false;
        if (p.hasPermission("infinitytower.admin") || p.hasPermission("infinitytower.commandbypass")) return false;
        return plugin.getInfinityTowerManager().getSessionManager().isInSession(p);
    }

    private static boolean isBackpack(Inventory inv) {
        return inv != null && inv.getHolder(false) instanceof PlayerBackpack;
    }

    private void warn(HumanEntity human) {
        human.sendMessage(TextUtil.color(TextUtil.withIcon(plugin.getLang().getString(
                "messages.backpack_blocked_in_dungeon",
                "&cVocê não pode abrir mochilas dentro da dungeon."))));
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onUse(PlayerRightClickEvent event) {
        if (!(event.getSlimefunItem().orElse(null) instanceof SlimefunBackpack)) return;
        if (!isRestricted(event.getPlayer())) return;

        event.setUseItem(Event.Result.DENY);
        warn(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent event) {
        if (!isBackpack(event.getInventory()) || !isRestricted(event.getPlayer())) return;

        HumanEntity human = event.getPlayer();
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!isBackpack(human.getOpenInventory().getTopInventory())) return;
            human.closeInventory();
            warn(human);
        });
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onClick(InventoryClickEvent event) {
        if (isBackpack(event.getView().getTopInventory()) && isRestricted(event.getWhoClicked())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onDrag(InventoryDragEvent event) {
        if (isBackpack(event.getView().getTopInventory()) && isRestricted(event.getWhoClicked())) event.setCancelled(true);
    }
}
