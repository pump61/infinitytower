package com.eternity.infinitytower.api;

import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.UUID;

/**
 * Disparado (thread principal) quando um jogador passa a fazer parte de uma sessão de dungeon,
 * antes do teleporte pra arena. Outros plugins usam isso pra desligar coisas durante a dungeon
 * (ex: MagicCosmetics esconde os cosméticos). Sempre é seguido de um {@link DungeonPlayerLeaveEvent}
 * pro mesmo jogador, inclusive em desconexão, morte em massa, cancelamento e desligamento do servidor.
 */
public final class DungeonPlayerEnterEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final Player player;
    private final UUID sessionId;
    private final String dungeonId;
    private final boolean party;

    public DungeonPlayerEnterEvent(Player player, UUID sessionId, String dungeonId, boolean party) {
        this.player = player;
        this.sessionId = sessionId;
        this.dungeonId = dungeonId;
        this.party = party;
    }

    public Player getPlayer() {
        return player;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public String getDungeonId() {
        return dungeonId;
    }

    public boolean isParty() {
        return party;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
