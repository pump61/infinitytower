package com.eternity.infinitytower.tower.session;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.api.DungeonPlayerEnterEvent;
import com.eternity.infinitytower.api.DungeonPlayerLeaveEvent;
import com.eternity.infinitytower.party.Party;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;

import java.util.*;

public final class SessionManager {

    private final InfinityTower plugin;

    // sessionId -> session
    private final Map<UUID, DungeonSession> sessions = new HashMap<>();

    // playerId -> sessionId
    private final Map<UUID, UUID> playerToSession = new HashMap<>();

    /**
     * baseId -> arenas ocupadas (guardamos o índice da arena ocupado)
     * Ex: base=solo_10, ocupado={1,2,3}
     */
    private final Map<String, Set<Integer>> occupiedArenas = new HashMap<>();

    private final PlayerStateGuard guard;

    public SessionManager(InfinityTower plugin) {
        this.plugin = plugin;
        this.guard = new PlayerStateGuard(plugin);
    }

    public PlayerStateGuard getGuard() {
        return guard;
    }

    // =========================================
    // BIND / UNBIND (único lugar que mexe em playerToSession)
    // =========================================

    private void bind(Player player, DungeonSession session) {
        playerToSession.put(player.getUniqueId(), session.getSessionId());
        guard.mark(player, session);
        callSafely(new DungeonPlayerEnterEvent(player, session.getSessionId(), session.getDungeonId(), session.isPartyRun()));
    }

    /**
     * Desliga o jogador da sessão: tira o mapeamento, libera o estado dele (se online) e avisa
     * os outros plugins. Chamado em TODA saída (fim, leave, quit, kick, recuperação, shutdown).
     */
    private void unbind(UUID pid, UUID sessionId, String dungeonId, String reason) {
        UUID mapped = playerToSession.get(pid);
        if (mapped != null && (sessionId == null || mapped.equals(sessionId))) playerToSession.remove(pid);

        Player p = Bukkit.getPlayer(pid);
        if (p != null && p.isOnline()) guard.release(p);

        callSafely(new DungeonPlayerLeaveEvent(pid, sessionId, dungeonId, reason));
    }

    private void callSafely(org.bukkit.event.Event event) {
        try {
            Bukkit.getPluginManager().callEvent(event);
        } catch (Throwable t) {
            plugin.getLogger().warning("Listener de " + event.getEventName() + " falhou: " + t);
        }
    }

    // =========================================
    // ✅ GET SESSION (Player OU UUID)
    // =========================================

    public boolean isInSession(Player player) {
        if (player == null) return false;
        return getSession(player.getUniqueId()) != null;
    }

    public boolean isInSession(UUID playerId) {
        if (playerId == null) return false;
        return getSession(playerId) != null;
    }

    public DungeonSession getSession(Player player) {
        if (player == null) return null;
        return getSession(player.getUniqueId());
    }

    public DungeonSession getSession(UUID playerId) {
        if (playerId == null) return null;
        UUID sid = playerToSession.get(playerId);
        if (sid == null) return null;
        DungeonSession s = sessions.get(sid);

        // end() em andamento (respawn/teleporte disparam eventos): o finally dele já solta o jogador
        if (s != null && s.isEnded()) return null;

        // ✅ mapeamento fantasma (sessão que já não existe, já encerrou ou que não tem mais esse
        // jogador): nunca deixar isso bloquear comando/mochila. Limpa na hora e libera o jogador.
        if (s == null || !s.isPlayerInThisSession(playerId)) {
            plugin.getLogger().warning("Mapeamento de dungeon órfão limpo para " + playerId + " (sessão " + sid + ").");
            unbind(playerId, sid, s != null ? s.getDungeonId() : "unknown", "RECOVERY");
            return null;
        }
        return s;
    }

    // =========================================
    // ✅ LEAVE PLAYER (PLAYER SAINDO POR COMANDO)
    // =========================================

    /**
     * Regras:
     * - SOLO: encerra a sessão (LEAVE)
     * - PARTY:
     *    - líder: encerra a sessão (todo mundo sai) (LEAVE), menos durante a coleta final da vitória
     *    - membro: sai sozinho e sessão continua
     */
    public boolean leavePlayer(Player player) {
        if (player == null) return false;

        DungeonSession s = getSession(player);
        if (s == null) return false;

        UUID pid = player.getUniqueId();

        // SOLO -> encerra tudo
        if (!s.isPartyRun()) {
            s.end(DungeonSession.EndReason.LEAVE);
            return true;
        }

        // PARTY -> líder encerra tudo
        UUID leader = s.getPartyLeader();
        if (leader != null && leader.equals(pid) && !s.isCompleted()) {
            s.end(DungeonSession.EndReason.LEAVE);
            return true;
        }

        // PARTY -> membro sai sozinho (teleporta só ele, depois libera)
        s.removePlayer(player);
        unbind(pid, s.getSessionId(), s.getDungeonId(), "LEAVE");

        // se ficou vazio, encerra
        if (s.getPlayers().isEmpty()) {
            s.end(DungeonSession.EndReason.LEAVE);
        }

        return true;
    }

    // =========================================
    // ✅ DISCONNECT (QUIT/KICK)
    // =========================================

    /**
     * Regras:
     * - SOLO: encerra (DISCONNECT)
     * - PARTY:
     *   - líder: encerra tudo (DISCONNECT)
     *   - membro: sai sozinho (DISCONNECT) e sessão continua
     */
    public void handlePlayerQuit(Player player) {
        if (player == null) return;

        DungeonSession s = getSession(player);
        if (s == null) return;

        UUID pid = player.getUniqueId();

        if (!s.isPartyRun()) {
            s.end(DungeonSession.EndReason.DISCONNECT);
            return;
        }

        UUID leader = s.getPartyLeader();
        if (leader != null && leader.equals(pid) && !s.isCompleted()) {
            s.end(DungeonSession.EndReason.DISCONNECT);
            return;
        }

        // membro desconectou: remove só ele
        s.removePlayer(player);
        unbind(pid, s.getSessionId(), s.getDungeonId(), "DISCONNECT");

        if (s.getPlayers().isEmpty()) {
            s.end(DungeonSession.EndReason.DISCONNECT);
        }
    }

    // =========================================
    // ARENAS (root + _arena2..N)
    // =========================================

    private static final class ArenaPick {
        final String baseId;     // ex: solo_10
        final int arenaIndex;    // 1,2,3...
        ArenaPick(String baseId, int arenaIndex) {
            this.baseId = baseId;
            this.arenaIndex = Math.max(1, arenaIndex);
        }
    }

    private ArenaPick pickArena(String requestedDungeonIdRaw) {
        if (requestedDungeonIdRaw == null) return null;

        String requested = requestedDungeonIdRaw.trim().toLowerCase(Locale.ROOT);
        if (requested.isBlank()) return null;

        String baseId = baseFromRequested(requested);
        int requestedArenaIndex = arenaIndexFromRequested(requested);

        // ✅ não depende de exists(), valida pelo arquivo carregado
        if (plugin.getDungeonRegistry().getDungeon(baseId) == null) {
            return null;
        }

        Set<Integer> occ = occupiedArenas.computeIfAbsent(baseId, k -> new HashSet<>());

        // Se o cara pediu arena específica
        if (requestedArenaIndex > 1) {
            if (!arenaExistsInFile(baseId, requestedArenaIndex)) return null;

            if (occ.contains(requestedArenaIndex)) return null;
            occ.add(requestedArenaIndex);
            return new ArenaPick(baseId, requestedArenaIndex);
        }

        // Arena 1 livre?
        if (!occ.contains(1)) {
            occ.add(1);
            return new ArenaPick(baseId, 1);
        }

        // Procura arena2..N existentes e livres
        for (int i = 2; i <= 999; i++) {
            if (!arenaExistsInFile(baseId, i)) break;
            if (occ.contains(i)) continue;

            occ.add(i);
            return new ArenaPick(baseId, i);
        }

        return null;
    }

    /** Tem arena livre agora? (consultar antes de gastar a chave) */
    public boolean hasFreeArena(String dungeonId) {
        ArenaPick pick = pickArena(dungeonId);
        if (pick == null) return false;
        releaseArena(pick.baseId, pick.arenaIndex);
        return true;
    }

    private void releaseArena(String baseIdRaw, int arenaIndex) {
        if (baseIdRaw == null) return;

        String baseId = baseIdRaw.toLowerCase(Locale.ROOT);
        Set<Integer> occ = occupiedArenas.get(baseId);
        if (occ == null) return;

        occ.remove(arenaIndex);
        if (occ.isEmpty()) occupiedArenas.remove(baseId);
    }

    private String baseFromRequested(String requestedLower) {
        int idx = requestedLower.lastIndexOf("_arena");
        if (idx <= 0) return requestedLower;

        String tail = requestedLower.substring(idx + "_arena".length());
        if (tail.isBlank()) return requestedLower;

        for (int i = 0; i < tail.length(); i++) {
            char c = tail.charAt(i);
            if (c < '0' || c > '9') return requestedLower;
        }

        return requestedLower.substring(0, idx);
    }

    private int arenaIndexFromRequested(String requestedLower) {
        int idx = requestedLower.lastIndexOf("_arena");
        if (idx <= 0) return 1;

        String tail = requestedLower.substring(idx + "_arena".length());
        if (tail.isBlank()) return 1;

        try {
            return Math.max(1, Integer.parseInt(tail));
        } catch (Exception ignored) {
            return 1;
        }
    }

    private boolean arenaExistsInFile(String baseId, int arenaIndex) {
        if (arenaIndex <= 1) return true;
        var cfg = plugin.getDungeonRegistry().getDungeon(baseId);
        if (cfg == null) return false;

        String key = baseId.toLowerCase(Locale.ROOT) + "_arena" + arenaIndex;
        return cfg.getConfigurationSection(key) != null;
    }

    // =========================================
    // CREATE SESSIONS
    // =========================================

    public DungeonSession createSoloSession(Player player, String dungeonId) {
        if (player == null) return null;

        DungeonSession old = getSession(player);
        if (old != null) leavePlayer(player);

        ArenaPick pick = pickArena(dungeonId);
        if (pick == null) {
            player.sendMessage("§cTodas as arenas dessa dungeon estão em uso (ou dungeon inexistente).");
            return null;
        }

        DungeonSession session = new DungeonSession(plugin, pick.baseId, pick.arenaIndex);
        session.setPartyRun(false, player.getUniqueId());

        sessions.put(session.getSessionId(), session);

        session.addPlayer(player);
        bind(player, session);

        String logDungeonId = pick.arenaIndex <= 1 ? pick.baseId : (pick.baseId + "_arena" + pick.arenaIndex);

        if (plugin.getRunLogger() != null) {
            plugin.getRunLogger().logStart(
                    session.getSessionId(),
                    logDungeonId,
                    "SOLO",
                    player.getUniqueId(),
                    session.getPlayers()
            );
        }

        session.start();
        return session;
    }

    public DungeonSession createPartySession(Party party, String dungeonId) {
        if (party == null) return null;

        // encerra sessões antigas de quem estiver online (ou mapeado)
        for (UUID pid : party.getMembers()) {
            Player member = plugin.getServer().getPlayer(pid);
            if (member != null) leavePlayer(member);
        }

        // limpa mapping de quem estiver offline
        for (UUID pid : party.getMembers()) {
            Player p = plugin.getServer().getPlayer(pid);
            if (p == null || !p.isOnline()) {
                playerToSession.remove(pid);
            }
        }

        ArenaPick pick = pickArena(dungeonId);
        if (pick == null) {
            Player leader = plugin.getServer().getPlayer(party.getLeader());
            if (leader != null && leader.isOnline()) {
                leader.sendMessage("§cTodas as arenas dessa dungeon estão em uso (ou dungeon inexistente).");
            }
            return null;
        }

        DungeonSession session = new DungeonSession(plugin, pick.baseId, pick.arenaIndex);
        session.setPartyRun(true, party.getLeader());

        sessions.put(session.getSessionId(), session);

        int added = 0;

        for (UUID pid : party.getMembers()) {
            Player p = plugin.getServer().getPlayer(pid);
            if (p == null || !p.isOnline()) continue;

            session.addPlayer(p);
            bind(p, session);
            added++;
        }

        if (added == 0) {
            sessions.remove(session.getSessionId());
            releaseArena(pick.baseId, pick.arenaIndex);
            return null;
        }

        String logDungeonId = pick.arenaIndex <= 1 ? pick.baseId : (pick.baseId + "_arena" + pick.arenaIndex);

        if (plugin.getRunLogger() != null) {
            plugin.getRunLogger().logStart(
                    session.getSessionId(),
                    logDungeonId,
                    "PARTY",
                    party.getLeader(),
                    session.getPlayers()
            );
        }

        session.start();
        return session;
    }

    // =========================================
    // REMOVE / CLEANUP
    // =========================================

    public void removeSession(DungeonSession session) {
        if (session == null) return;

        UUID sid = session.getSessionId();
        sessions.remove(sid);
        releaseArena(session.getDungeonId(), session.getArenaIndex());

        // ✅ limpa por ID de sessão, não pela lista de jogadores: qualquer UUID que ainda aponte
        // pra essa sessão sai daqui, mesmo que tenha saído do set "players" antes (antes só quem
        // ainda estava no set era limpo).
        Set<UUID> toRelease = new LinkedHashSet<>(session.getPlayers());
        for (Map.Entry<UUID, UUID> e : playerToSession.entrySet()) {
            if (sid.equals(e.getValue())) toRelease.add(e.getKey());
        }

        String reason = session.getEndReason() != null ? session.getEndReason().name() : "LEAVE";
        for (UUID pid : toRelease) {
            unbind(pid, sid, session.getDungeonId(), reason);
        }

        if (plugin.getRunLogger() != null) {
            plugin.getRunLogger().logEnd(sid, session.getDungeonId(), reason, toRelease);
        }
    }

    // =========================================
    // RECUPERAÇÃO (jogador travado fora de qualquer dungeon)
    // =========================================

    /** Mundos onde ficam as arenas (config dungeon.arena_worlds, padrão "dungeons"). */
    public boolean isArenaWorld(org.bukkit.World world) {
        if (world == null) return false;
        List<String> worlds = plugin.getConfig().getStringList("dungeon.arena_worlds");
        if (worlds.isEmpty()) worlds = List.of("dungeons");
        for (String w : worlds) if (w.equalsIgnoreCase(world.getName())) return true;
        return false;
    }

    /** Sinais de estado deixado pela InfinityTower num jogador que não está em sessão nenhuma. */
    public boolean needsRecovery(Player p) {
        if (p == null || isInSession(p)) return false;
        if (playerToSession.containsKey(p.getUniqueId())) return true;
        if (guard.isMarked(p) || !guard.legacyTags(p).isEmpty()) return true;
        return isArenaWorld(p.getWorld()) && p.getGameMode() == GameMode.SPECTATOR;
    }

    /**
     * Destrava um jogador: tira de qualquer sessão (real ou fantasma), tira do mundo das arenas
     * se ainda estiver lá, e desfaz só o estado que é da InfinityTower. Devolve o que foi feito.
     */
    public List<String> recover(Player p, String source) {
        List<String> done = new ArrayList<>();
        if (p == null) return done;
        UUID pid = p.getUniqueId();

        String[] mark = guard.marker(p);
        String dungeonId = mark != null ? mark[0] : null;
        int arena = 1;
        if (mark != null) {
            try { arena = Integer.parseInt(mark[1]); } catch (NumberFormatException ignored) {}
        }

        DungeonSession real = getSession(pid);
        if (real != null) {
            dungeonId = real.getDungeonId();
            arena = real.getArenaIndex();
            leavePlayer(p);
            done.add("removido da sessão ativa " + real.getDungeonId());
        }

        UUID ghost = playerToSession.get(pid);
        if (ghost != null) {
            unbind(pid, ghost, dungeonId != null ? dungeonId : "unknown", "RECOVERY");
            done.add("mapeamento órfão removido");
        }

        if (isArenaWorld(p.getWorld())) {
            Location back = null;
            if (dungeonId != null && plugin.getDungeonRegistry().getDungeon(dungeonId) != null) {
                back = new DungeonSession(plugin, dungeonId, arena).getReturnLocation();
            }
            if (back == null) back = new DungeonSession(plugin, "__fallback__", 1).getReturnLocation();
            if (back != null && back.getWorld() != null && !isArenaWorld(back.getWorld())) {
                p.teleport(back);
                done.add("teleportado pra fora do mundo das arenas");
            }
        }

        if (guard.isMarked(p)) done.add("marca de dungeon removida");
        List<String> tags = guard.legacyTags(p);
        if (!tags.isEmpty()) done.add("tags removidas: " + tags);
        if (p.getGameMode() == GameMode.SPECTATOR || p.getGameMode() == GameMode.ADVENTURE) {
            done.add("gamemode " + p.getGameMode() + " -> SURVIVAL");
        }

        try { p.closeInventory(); } catch (Throwable ignored) {}
        guard.release(p);
        done.add("estado ressincronizado");

        plugin.getLogger().info("[Recuperação] " + p.getName() + " (" + source + "): " + String.join("; ", done));
        if (plugin.getRunLogger() != null) plugin.getRunLogger().logRecovery(pid, source + " | " + String.join("; ", done));
        return done;
    }

    // =========================================
    // MOBS TAGGED
    // =========================================

    public DungeonSession findByMobTags(LivingEntity entity) {
        for (String tag : entity.getScoreboardTags()) {
            if (!tag.startsWith(DungeonSession.TAG_PREFIX)) continue;

            String uuidText = tag.substring(DungeonSession.TAG_PREFIX.length());
            try {
                UUID sid = UUID.fromString(uuidText);
                return sessions.get(sid);
            } catch (Exception ignored) {}
        }
        return null;
    }

    public void handleMobDeath(LivingEntity entity) {
        DungeonSession session = findByMobTags(entity);
        if (session != null) session.handleMobDeath(entity);
    }

    /**
     * Mob nosso que voltou com o chunk mas não pertence a nenhuma run ativa (servidor caiu no meio,
     * sobra de andar anterior): remove, senão fica vivo na arena pra próxima run.
     */
    public void handleEntityLoad(LivingEntity entity) {
        boolean ours = entity.getScoreboardTags().stream().anyMatch(t -> t.startsWith(DungeonSession.TAG_PREFIX));
        if (!ours) return;
        DungeonSession s = findByMobTags(entity);
        if (s == null || !s.isTracking(entity.getUniqueId())) entity.remove();
    }

    public void handleMobSpawn(LivingEntity entity) {
        for (DungeonSession s : new ArrayList<>(sessions.values())) {
            s.handleExternalMobSpawn(entity);
        }
    }

    // =========================================
    // SHUTDOWN
    // =========================================

    public void shutdownAll() {
        for (DungeonSession s : new ArrayList<>(sessions.values())) {
            s.end(DungeonSession.EndReason.SHUTDOWN);
        }
        // sobra (não deveria): libera quem ainda estiver mapeado, sem deixar marca pra trás
        for (Map.Entry<UUID, UUID> e : new ArrayList<>(playerToSession.entrySet())) {
            unbind(e.getKey(), e.getValue(), "unknown", "SHUTDOWN");
        }
        sessions.clear();
        playerToSession.clear();
        occupiedArenas.clear();
    }
}