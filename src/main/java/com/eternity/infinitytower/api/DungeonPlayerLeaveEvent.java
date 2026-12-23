package com.eternity.infinitytower.api;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;

import java.util.UUID;

/**
 * Disparado (thread principal) quando um jogador deixa de fazer parte de uma sessão de dungeon,
 * já depois do teleporte de volta. Vale pra qualquer saída: conclusão, /tower leave, morte de todos,
 * desconexão, kick, cancelamento por admin, recuperação (/tower admin unstuck) e desligamento.
 *
 * {@link #getPlayer()} pode ser null se o jogador já estiver offline; use {@link #getPlayerId()}.
 */
public final class DungeonPlayerLeaveEvent extends Event {

    private static final HandlerList HANDLERS = new HandlerList();

    private final UUID playerId;
    private final UUID sessionId;
    private final String dungeonId;
    private final String reason;

    public DungeonPlayerLeaveEvent(UUID playerId, UUID sessionId, String dungeonId, String reason) {
        this.playerId = playerId;
        this.sessionId = sessionId;
        this.dungeonId = dungeonId;
        this.reason = reason;
    }

    public Player getPlayer() {
        return Bukkit.getPlayer(playerId);
    }

    public UUID getPlayerId() {
        return playerId;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public String getDungeonId() {
        return dungeonId;
    }

    /** FINISH, LEAVE, DISCONNECT, ERROR, SHUTDOWN ou RECOVERY. */
    public String getReason() {
        return reason;
    }

    @Override
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
