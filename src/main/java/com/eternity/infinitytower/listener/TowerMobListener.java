package com.eternity.infinitytower.listener;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.tower.session.DungeonSession;
import org.bukkit.entity.LivingEntity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDeathEvent;

public final class TowerMobListener implements Listener {

    private final InfinityTower plugin;

    public TowerMobListener(InfinityTower plugin) {
        this.plugin = plugin;
    }

    /**
     * ✅ MONITOR priority
     * roda depois que todos plugins processaram
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMobDeath(EntityDeathEvent event) {

        LivingEntity entity = event.getEntity();

        // segurança extra
        if (entity == null) return;

        // mob de dungeon nunca deve soltar o loot vanilla dele (carne podre,
        // ossos, flecha, etc) - só o que a tabela de drop customizada da
        // dungeon der. handleMobDeath so recebe a entity (nao o event), entao
        // limpa aqui antes de delegar.
        DungeonSession session = plugin.getInfinityTowerManager().getSessionManager().findByMobTags(entity);
        if (session != null) {
            event.getDrops().clear();
            event.setDroppedExp(0);
        }

        // delega pro manager
        plugin.getInfinityTowerManager().handleMobDeath(entity);
    }

    @EventHandler
    public void onEntitiesLoad(org.bukkit.event.world.EntitiesLoadEvent event) {
        var sessions = plugin.getInfinityTowerManager().getSessionManager();
        for (var entity : event.getEntities()) {
            if (entity instanceof LivingEntity living) sessions.handleEntityLoad(living);
        }
    }
}
