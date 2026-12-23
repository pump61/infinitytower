package com.eternity.infinitytower.tower.session;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.database.PlayerStatsRepository;
import com.eternity.infinitytower.database.RunHistoryRepository;
import com.eternity.infinitytower.util.EssentialsBackUtil;
import com.eternity.infinitytower.util.TextUtil;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;

import net.Indyuce.mmoitems.MMOItems;
import net.Indyuce.mmoitems.api.Type;

import io.github.thebusybiscuit.slimefun4.api.items.SlimefunItem;

import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DungeonSession {

    public static final String TAG_PREFIX = "itower_session:";

    public enum EndReason { LEAVE, DISCONNECT, FINISH, DEFEAT, ERROR, SHUTDOWN }

    private final InfinityTower plugin;
    private final UUID sessionId = UUID.randomUUID();
    private final String dungeonId;

    // ✅ arena 1 = principal (root do yml), 2..N = dungeonId_arenaX
    private final int arenaIndex;

    private final Set<UUID> players = new LinkedHashSet<>();

    private int floor = 1;
    private boolean transitioning = false;
    private boolean ended = false;
    private EndReason endReason = null;

    private final Set<UUID> mobs = new HashSet<>();

    // último lugar onde cada mob foi visto: diferencia "morreu/sumiu" de "chunk descarregou"
    private final Map<UUID, Location> mobLastSeen = new HashMap<>();
    // chunks que seguramos carregados porque tinha mob nosso lá dentro
    private final Set<Chunk> heldChunks = new HashSet<>();

    // config congelada no início: /tower admin reload não pode mudar uma run em andamento
    private final FileConfiguration cfg;

    // quantos ENTRARAM (define SOLO/PARTY nas estatísticas, mesmo que alguém saia no meio)
    private int initialSize = 0;

    // último andar limpo: a vitória já está gravada, só falta a contagem de coleta
    private boolean completed = false;

    // devolve chave/limite se a run acabar por culpa do servidor (ERROR/SHUTDOWN)
    private Runnable refund = null;

    private boolean warnedOutside = false;
    private final List<Location> floorSpawnPoints = new ArrayList<>();

    // ✅ mob (vanilla type: X OU mythic: X) -> entrada "mobs" da config do andar de
    // onde ele veio, usado pra rolar a tabela "drops:" desse mob quando ele morre.
    // Vale pros dois tipos: o "drops:" daqui é próprio do InfinityTower (não é o
    // Drops: nativo do MythicMobs), então funciona igual pra mob vanilla ou mythic
    // e consegue dar item de QUALQUER plugin (mmoitem, slimefun, vanilla).
    private final Map<UUID, Map<?, ?>> vanillaMobEntries = new HashMap<>();

    private int monitorTaskId = -1;

    // ✅ morreu nesse andar (não recebe recompensa desse andar)
    private final Set<UUID> deadThisFloor = new HashSet<>();

    // ✅ spawn “inicial” por player (leader/members/solo)
    private final Map<UUID, Location> entrySpawnByPlayer = new HashMap<>();

    // ✅ fallback (se precisar)
    private Location towerEntrySpawn = null;

    // ✅ local do andar atual, usado só pra limpar itens largados no chão (drop de
    // mob/recompensa) quando a run troca de andar ou termina - evita item de uma
    // run anterior "sobrando" na arena pra próxima run/dungeon que usar o mesmo local.
    private Location currentFloorSpawn = null;

    // =========================
    // RUN / DB META
    // =========================

    private long runStartedAtMs = 0L;

    private boolean partyRun = false;
    private UUID leaderUuid = null;

    public void setPartyRun(boolean partyRun, UUID leaderUuid) {
        this.partyRun = partyRun;
        this.leaderUuid = leaderUuid;
    }

    public boolean isPartyRun() {
        return partyRun;
    }

    public UUID getPartyLeader() {
        return leaderUuid;
    }

    public DungeonSession(InfinityTower plugin, String dungeonId, int arenaIndex) {
        this.plugin = plugin;
        this.dungeonId = dungeonId;
        this.arenaIndex = Math.max(1, arenaIndex);
        this.cfg = plugin.getDungeonRegistry().getDungeon(dungeonId);
    }

    public boolean isCompleted() {
        return completed;
    }

    public void setRefund(Runnable refund) {
        this.refund = refund;
    }

    private boolean isPartyMode() {
        return partyRun && initialSize >= 2;
    }

    public UUID getSessionId() {
        return sessionId;
    }

    public Set<UUID> getPlayers() {
        return Collections.unmodifiableSet(players);
    }

    public void addPlayer(Player player) {
        if (player == null) return;
        players.add(player.getUniqueId());
    }

    // =====================================================
    // ✅ ESSENTIALS /BACK PROTECTION
    // =====================================================

    private void protectBackAfterTeleport(Player p, Location safe) {
        if (p == null || safe == null) return;

        // ✅ bloqueia /back (e variações) por alguns segundos, independente de plugin instalado
        int blockSeconds = plugin.getConfig().getInt("tower.back_block_seconds", 5);
        if (blockSeconds > 0 && plugin.getCommandWhitelistListener() != null) {
            plugin.getCommandWhitelistListener().blockBackFor(p, blockSeconds);
        }

        final UUID pid = p.getUniqueId();
        final Location safeClone = safe.clone();

        // no shutdown o plugin já está desabilitado e agendar task lança exceção
        if (!plugin.isEnabled()) return;

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Player online = Bukkit.getPlayer(pid);
            if (online == null || !online.isOnline()) return;

            // ✅ se o EssentialsX estiver presente, também sobrescreve o /back dele
            EssentialsBackUtil.overrideBackLocation(online, safeClone);
        }, 2L);
    }

    /**
     * ✅ Remove UM jogador da sessão sem encerrar a dungeon pros outros.
     */
    public void removePlayer(Player player) {
        if (player == null) return;

        UUID pid = player.getUniqueId();
        if (!players.contains(pid)) return;

        // quem abandona antes do fim leva a derrota (antes não era registrado)
        if (!completed) recordAbandon(pid);

        players.remove(pid);
        deadThisFloor.remove(pid);
        entrySpawnByPlayer.remove(pid);

        if (player.isOnline()) {
            FileConfiguration d = dungeon();

            Location back = readArenaLocationSection(d, "return_spawn");
            if (back == null) back = getFallbackSpawn();

            forceAliveState(player);

            if (back != null) {
                if (player.isDead()) forceRespawnNow(player); // teleporte em jogador morto é ignorado
                player.teleport(back);
                protectBackAfterTeleport(player, back);
            }
        }
    }

    public String getDungeonId() {
        return dungeonId;
    }

    public int getArenaIndex() {
        return arenaIndex;
    }

    private FileConfiguration dungeon() {
        return cfg;
    }

    public boolean isPlayerInThisSession(UUID playerId) {
        return players.contains(playerId);
    }

    public boolean isDeadThisFloor(UUID playerId) {
        return deadThisFloor.contains(playerId);
    }

    // =========================
    // ARENA PREFIX HELPERS
    // =========================

    private String arenaPrefix(FileConfiguration dungeonCfg) {
        if (arenaIndex <= 1) return "";
        if (dungeonCfg == null) return "";

        String key = dungeonId.toLowerCase(Locale.ROOT) + "_arena" + arenaIndex;
        return (dungeonCfg.getConfigurationSection(key) != null) ? (key + ".") : "";
    }

    // =========================
    // LANG HELPERS
    // =========================

    private String langRaw(String path, String def) {
        FileConfiguration l = plugin.getLang();
        if (l == null) return def;
        String v = l.getString(path);
        return (v == null) ? def : v;
    }

    private String msg(String key, String def) {
        return TextUtil.color(langRaw("messages." + key, def));
    }

    private String msg(String key, String def, Map<String, String> vars) {
        String s = langRaw("messages." + key, def);
        if (vars != null) {
            for (var e : vars.entrySet()) {
                s = s.replace("{" + e.getKey() + "}", e.getValue() == null ? "" : e.getValue());
            }
        }
        return TextUtil.color(s);
    }

    // ✅ mensagem completa de chat/broadcast (não usar em actionbar/título) -
    // coloca o ícone (mesma cor da mensagem) na frente.
    private String fullMsg(String key, String def) {
        return fullMsg(key, def, null);
    }

    private String fullMsg(String key, String def, Map<String, String> vars) {
        String s = langRaw("messages." + key, def);
        if (vars != null) {
            for (var e : vars.entrySet()) {
                s = s.replace("{" + e.getKey() + "}", e.getValue() == null ? "" : e.getValue());
            }
        }
        return TextUtil.color(TextUtil.withIcon(s));
    }

    private String log(String key, String def) {
        return langRaw("logs." + key, def);
    }

    private String log(String key, String def, Map<String, String> vars) {
        String s = langRaw("logs." + key, def);
        if (vars != null) {
            for (var e : vars.entrySet()) {
                s = s.replace("{" + e.getKey() + "}", e.getValue() == null ? "" : e.getValue());
            }
        }
        return s;
    }

    private String titleDefault(String path, String def) {
        return langRaw("titles." + path, def);
    }

    private String subtitleDefault(String path, String def) {
        return langRaw("titles." + path, def);
    }

    // =========================
    // ✅ BOSS FLOOR SYSTEM
    // =========================

    private boolean isBossFloor(FileConfiguration d, int floorNumber) {
        if (d == null) return false;
        return d.getBoolean("floors." + floorNumber + ".boss", false);
    }

    private String bossName(FileConfiguration d, int floorNumber) {
        if (d == null) return "";
        String v = d.getString("floors." + floorNumber + ".boss_name", "");
        return v == null ? "" : v;
    }

    /**
     * Busca texto na ordem:
     * 1) floors.<floor>.titles.<group>.<field>
     * 2) titles.<group>.<field>
     * 3) lang fallback (titles.<fallbackLangPath>)
     */
    private String dungeonTitle(FileConfiguration d, int floorNumber, String group, String field, String fallbackLangPath, String def) {
        String v = d.getString("floors." + floorNumber + ".titles." + group + "." + field);
        if (v != null && !v.isBlank()) return v;

        v = d.getString("titles." + group + "." + field);
        if (v != null && !v.isBlank()) return v;

        return titleDefault(fallbackLangPath, def);
    }

    private String applyExtraPlaceholders(String text, FileConfiguration d, int floorNumber) {
        if (text == null) return "";
        String out = text;
        String bn = bossName(d, floorNumber);
        if (bn == null) bn = "";
        out = out.replace("{boss_name}", bn);
        return out;
    }

    private void announceFloorStart(FileConfiguration d, int floorNumber) {
        boolean boss = isBossFloor(d, floorNumber);

        String group = boss ? "boss_floor_started" : "floor_started";

        String titleRaw = dungeonTitle(
                d, floorNumber,
                group, "title",
                boss ? "boss_floor_started.title" : "floor_started.title",
                boss ? "&4&lBOSS!" : "&eAndar {floor}"
        );

        String subtitleRaw = dungeonTitle(
                d, floorNumber,
                group, "subtitle",
                boss ? "boss_floor_started.subtitle" : "floor_started.subtitle",
                boss ? "&cPrepare-se para o boss!" : "&7Derrote todos os mobs."
        );

        titleRaw = applyExtraPlaceholders(titleRaw, d, floorNumber);
        subtitleRaw = applyExtraPlaceholders(subtitleRaw, d, floorNumber);

        titleRaw = TextUtil.applyPlaceholders(titleRaw, floorNumber, 0);
        subtitleRaw = TextUtil.applyPlaceholders(subtitleRaw, floorNumber, 0);

        sendTitleToAll(titleRaw, subtitleRaw);
    }

    private void announceNextFloorHint(FileConfiguration d, int currentFloor, int nextFloor, int delaySeconds) {
        boolean nextIsBoss = isBossFloor(d, nextFloor);

        String group = nextIsBoss ? "next_is_boss" : "floor_cleared";

        // ✅ pega do PRÓXIMO ANDAR (pra você configurar o anúncio do boss que vem)
        int sourceFloorForTexts = nextIsBoss ? nextFloor : currentFloor;

        String titleRaw = dungeonTitle(
                d, sourceFloorForTexts,
                group, "title",
                nextIsBoss ? "next_is_boss.title" : "floor_cleared.title",
                nextIsBoss ? "&c⚠ Próximo andar: &4&lBOSS" : "Andar {floor} Concluído!"
        );

        String subtitleRaw = dungeonTitle(
                d, sourceFloorForTexts,
                group, "subtitle",
                nextIsBoss ? "next_is_boss.subtitle" : "floor_cleared.subtitle",
                nextIsBoss ? "&7O boss começa em {delay}s!" : "Iniciando próximo andar em {delay}s!"
        );

        titleRaw = applyExtraPlaceholders(titleRaw, d, nextFloor);
        subtitleRaw = applyExtraPlaceholders(subtitleRaw, d, nextFloor);

        titleRaw = TextUtil.applyPlaceholders(titleRaw, currentFloor, delaySeconds);
        subtitleRaw = TextUtil.applyPlaceholders(subtitleRaw, currentFloor, delaySeconds);

        sendTitleToAll(titleRaw, subtitleRaw);
    }

    // =========================
    // FAIL CONDITION (ALL DEAD)
    // =========================

    private boolean allOnlinePlayersDeadThisFloor() {
        boolean hasAnyOnline = false;

        for (UUID pid : new ArrayList<>(players)) {
            Player p = Bukkit.getPlayer(pid);
            if (p == null || !p.isOnline()) continue;

            hasAnyOnline = true;
            if (!deadThisFloor.contains(pid)) return false;
        }

        return hasAnyOnline;
    }

    private void failDungeonAllDead() {
        if (ended) return;
        broadcast(fullMsg("dungeon_all_dead", "&cTodos morreram. A dungeon falhou!"));
        end(EndReason.DEFEAT);
    }

    // =========================
    // PLAYER LIFE (DEATH/RESPAWN)
    // =========================

    public void handlePlayerDeath(Player player) {
        if (ended) return;
        if (player == null) return;
        if (!players.contains(player.getUniqueId())) return;

        deadThisFloor.add(player.getUniqueId());

        // depois da vitória, morrer durante a coleta não desfaz a run
        if (!completed && allOnlinePlayersDeadThisFloor()) {
            Bukkit.getScheduler().runTask(plugin, this::failDungeonAllDead);
            return;
        }

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (ended) return;
            if (!player.isOnline()) return;

            if (player.isDead()) {
                forceRespawnNow(player);
            }

            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!isStillDead(player)) return;

                forceSpectatorState(player);

                Location spec = getSpectatorLocation();
                if (spec != null) player.teleport(spec);
            });

        }, 2L);
    }

    public void handlePlayerRespawn(PlayerRespawnEvent event, Player player) {
        if (ended) return;
        if (event == null || player == null) return;
        if (!players.contains(player.getUniqueId())) return;

        if (deadThisFloor.contains(player.getUniqueId())) {
            Location spec = getSpectatorLocation();
            if (spec != null) event.setRespawnLocation(spec);

            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!isStillDead(player)) return;
                forceSpectatorState(player);
                Location s = getSpectatorLocation();
                if (s != null) player.teleport(s);
            });
            return;
        }

        Location personalEntry = entrySpawnByPlayer.get(player.getUniqueId());
        Location to = (personalEntry != null) ? personalEntry : (towerEntrySpawn != null ? towerEntrySpawn : getFallbackSpawn());
        if (to != null) event.setRespawnLocation(to);

        Bukkit.getScheduler().runTask(plugin, () -> {
            if (ended) return;
            if (!player.isOnline()) return;
            forceAliveState(player);
            if (to != null) player.teleport(to);
        });
    }

    /**
     * As tarefas acima rodam alguns ticks depois da morte: nesse meio tempo o jogador pode ter saído
     * da run ou o próximo andar pode ter começado (todo mundo revive). Sem isso ele virava espectador
     * fora da hora.
     */
    private boolean isStillDead(Player player) {
        UUID pid = player.getUniqueId();
        return !ended && player.isOnline() && players.contains(pid) && deadThisFloor.contains(pid);
    }

    private void forceSpectatorState(Player p) {
        try {
            p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType()));
        } catch (Throwable ignored) {}
        p.setInvisible(false);
        p.setCollidable(false);
        p.setAllowFlight(true);
        p.setFlying(true);
        if (p.getGameMode() != GameMode.SPECTATOR) p.setGameMode(GameMode.SPECTATOR);
    }

    private void forceAliveState(Player p) {
        try {
            p.getActivePotionEffects().forEach(e -> p.removePotionEffect(e.getType()));
        } catch (Throwable ignored) {}
        p.setInvisible(false);
        p.setCollidable(true);
        p.setAllowFlight(false);
        p.setFlying(false);
        if (p.getGameMode() != GameMode.SURVIVAL) p.setGameMode(GameMode.SURVIVAL);
        // A antiga "rede de segurança" despachava /gamemode survival aqui, mas isso não fazia nada:
        // o jogador já está em survival nesse ponto e setGameMode ignora troca pro mesmo modo. A
        // ressincronização de verdade (troca real de modo) agora é feita uma vez, na saída da
        // dungeon, por PlayerStateGuard.release().
    }

    /** Começo de andar: só quem estava morto é "revivido"; os vivos não perdem poção nem efeito. */
    private void readyForFloor(Player p) {
        if (p.getGameMode() == GameMode.SURVIVAL) return;
        forceAliveState(p);
    }

    private Location getSpectatorLocation() {
        for (UUID pid : new ArrayList<>(players)) {
            if (deadThisFloor.contains(pid)) continue;
            Player p = Bukkit.getPlayer(pid);
            if (p != null && p.isOnline()) return p.getLocation().clone().add(0, 2, 0);
        }

        for (UUID pid : new ArrayList<>(players)) {
            if (deadThisFloor.contains(pid)) continue;
            Location loc = entrySpawnByPlayer.get(pid);
            if (loc != null) return loc;
        }

        if (towerEntrySpawn != null) return towerEntrySpawn;

        FileConfiguration d = dungeon();
        Location back = readArenaLocationSection(d, "return_spawn");
        if (back == null) back = getFallbackSpawn();
        return back;
    }

    private void forceRespawnNow(Player p) {
        p.spigot().respawn();
    }

    // =========================
    // START / FLOORS
    // =========================

    public void start() {
        initialSize = players.size();

        final FileConfiguration dungeonCfg = dungeon();
        if (dungeonCfg == null) {
            broadcast(fullMsg("dungeon_not_found", "&cDungeon não encontrada: &f{dungeon}", Map.of("dungeon", dungeonId)));
            end(EndReason.ERROR);
            return;
        }

        int tpDelayTmp = plugin.getConfig().getInt("tower.enter_teleport_delay_seconds", 2);
        if (tpDelayTmp < 0) tpDelayTmp = 0;
        final int tpDelay = tpDelayTmp;

        int startDelayTmp = dungeonCfg.getInt("start_delay_seconds", 10);
        if (startDelayTmp < 0) startDelayTmp = 0;
        final int startDelay = startDelayTmp;

        sendDungeonTitleToAll(dungeonCfg, "titles.on_enter.title", "titles.on_enter.subtitle", 1, startDelay);

        Bukkit.getScheduler().runTaskLater(plugin, () -> guarded("entrada", () -> {
            if (ended) return;

            entrySpawnByPlayer.clear();

            Location fallbackEntry = pickRandomPlayerSpawn(dungeonCfg);
            if (fallbackEntry == null) fallbackEntry = getFallbackSpawn();
            if (fallbackEntry != null) this.towerEntrySpawn = fallbackEntry.clone();

            forEachOnline(p -> {
                Location entry = pickEntryForPlayer(dungeonCfg, p);
                if (entry == null) entry = (towerEntrySpawn != null ? towerEntrySpawn : getFallbackSpawn());
                if (entry != null) entrySpawnByPlayer.put(p.getUniqueId(), entry.clone());

                forceAliveState(p);
                if (entry != null) p.teleport(entry);
            });

            if (runStartedAtMs == 0L) runStartedAtMs = System.currentTimeMillis();

            String prepTitle = dungeonCfg.getString("titles.preparing.title", "");
            String prepSubtitle = dungeonCfg.getString("titles.preparing.subtitle", "");

            if (prepTitle != null && !prepTitle.isBlank()) {
                prepTitle = TextUtil.applyPlaceholders(prepTitle, 1, startDelay);
                prepSubtitle = TextUtil.applyPlaceholders(prepSubtitle, 1, startDelay);
                sendTitleToAll(prepTitle, prepSubtitle);
            }

            Bukkit.getScheduler().runTaskLater(plugin, this::startFloor, startDelay * 20L);

        }), tpDelay * 20L);
    }

    /** Exceção numa tarefa agendada deixaria a sessão parada pra sempre: encerra e devolve a chave. */
    private void guarded(String step, Runnable action) {
        try {
            action.run();
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE,
                    "Falha na etapa '" + step + "' da dungeon " + dungeonId + " (andar " + floor + "), encerrando", t);
            end(EndReason.ERROR);
        }
    }

    private void startFloor() {
        guarded("início de andar", this::startFloorUnsafe);
    }

    private void startFloorUnsafe() {
        if (ended) return;
        transitioning = false;

        FileConfiguration d = dungeon();
        if (d == null) {
            end(EndReason.ERROR);
            return;
        }

        int maxFloors = d.getInt("max_floors", 10);
        if (floor > maxFloors) {
            finishDungeon(d);
            return;
        }

        boolean allowEmpty = d.getBoolean("allow_empty_floors", false);

        stopFloorMonitor();
        clearTrackedMobs();
        mobs.clear();
        floorSpawnPoints.clear();
        vanillaMobEntries.clear();

        deadThisFloor.clear();

        // ✅ floors.<n>.floor_spawn (opcional): teleporta todo mundo pra um local
        // diferente nesse andar, simulando troca de arena/sala ao "subir" de andar.
        // Se não configurado, mantém o spawn de entrada (comportamento de sempre).
        // Aceita tanto UM ponto único (mapa world/x/y/z/yaw/pitch, comportamento de
        // sempre - todo mundo cai no mesmo lugar) quanto uma LISTA de pontos (cada
        // jogador online cai num ponto diferente da lista, na ordem de `players`,
        // repetindo do início se tiver mais jogador que ponto).
        List<Location> floorSpawnList = readArenaLocationList(d, "floors." + floor + ".floor_spawn");
        Location floorSpawn = !floorSpawnList.isEmpty() ? floorSpawnList.get(0) : null;

        Location cleanupCenter = floorSpawn != null ? floorSpawn : towerEntrySpawn;
        clearGroundItems(cleanupCenter);
        currentFloorSpawn = cleanupCenter;

        if (floorSpawnList.size() > 1) {
            int i = 0;
            for (UUID pid : new ArrayList<>(players)) {
                Player p = Bukkit.getPlayer(pid);
                if (p == null || !p.isOnline()) continue;

                Location entry = floorSpawnList.get(i % floorSpawnList.size());
                i++;

                readyForFloor(p);
                p.teleport(entry);
            }
        } else {
            forEachOnline(p -> {
                Location entry = floorSpawn != null ? floorSpawn : entrySpawnByPlayer.get(p.getUniqueId());
                if (entry == null) entry = (towerEntrySpawn != null ? towerEntrySpawn : getFallbackSpawn());

                readyForFloor(p);
                if (entry != null) p.teleport(entry);
            });
        }

        ConfigurationSection floorSec = d.getConfigurationSection("floors." + floor);
        if (floorSec == null) {
            if (!allowEmpty) {
                broadcast(fullMsg("floor_not_configured",
                        "&cEste andar ainda não está configurado (&f{floor}&c). Dungeon encerrada.",
                        Map.of("floor", String.valueOf(floor))));
                end(EndReason.ERROR);
            } else {
                onFloorCleared(d);
            }
            return;
        }

        int expected = countExpectedMobs(floorSec);
        int trackedNow = spawnFloorMobs(floorSec);

        startFloorMonitor();

        if (!allowEmpty && expected > 0 && trackedNow == 0) {
            broadcast(fullMsg("floor_spawn_failed",
                    "&cFalha ao spawnar mobs deste andar (&f{floor}&c). Dungeon encerrada.",
                    Map.of("floor", String.valueOf(floor))));
            end(EndReason.ERROR);
            return;
        }

        if (expected == 0) {
            if (!allowEmpty) {
                broadcast(fullMsg("floor_no_mobs",
                        "&cAndar configurado sem mobs (&f{floor}&c). Dungeon encerrada.",
                        Map.of("floor", String.valueOf(floor))));
                end(EndReason.ERROR);
            } else {
                onFloorCleared(d);
            }
            return;
        }

        // ✅ NOVO: anúncio de início do andar (normal ou boss)
        announceFloorStart(d, floor);

        updateMobsActionBar();
    }

    private int countExpectedMobs(ConfigurationSection floorSec) {
        int expected = 0;
        List<Map<?, ?>> mobList = floorSec.getMapList("mobs");
        for (Map<?, ?> mobEntry : mobList) {
            int amount = 1;
            if (mobEntry.get("amount") instanceof Number n) amount = n.intValue();
            if (amount < 0) amount = 0;
            expected += amount;
        }
        return expected;
    }

    // =========================
    // FLOOR MONITOR
    // =========================

    private void startFloorMonitor() {
        stopFloorMonitor();

        monitorTaskId = Bukkit.getScheduler().scheduleSyncRepeatingTask(plugin, () -> {
            if (ended || transitioning) return;

            if (allOnlinePlayersDeadThisFloor()) {
                failDungeonAllDead();
                return;
            }

            bringBackPlayersOutside();
            pruneMobsSet();
            retargetMobsIfNeeded();
            updateMobsActionBar();

            if (mobs.isEmpty()) {
                FileConfiguration d = dungeon();
                if (d != null) onFloorCleared(d);
            }
        }, 20L, 20L);
    }

    // =========================
    // FORÇA OS MOBS A PERSEGUIREM O(S) JOGADOR(ES)
    // =========================

    /**
     * Garante que todo mob rastreado tenha um jogador da sessão como alvo,
     * independente da IA vanilla de detecção por distância/visão. Roda a
     * cada segundo (junto do floor monitor) pra re-alvejar quem perdeu o
     * alvo (ex: alvo morreu, saiu da dungeon, ou a IA vanilla limpou o target).
     */
    private void retargetMobsIfNeeded() {
        for (UUID mobId : new ArrayList<>(mobs)) {
            Entity e = Bukkit.getEntity(mobId);
            if (!(e instanceof Mob mob)) continue;
            if (!mob.isValid() || mob.isDead()) continue;

            LivingEntity currentTarget = mob.getTarget();
            if (currentTarget instanceof Player p && p.isOnline() && !p.isDead()
                    && players.contains(p.getUniqueId()) && !deadThisFloor.contains(p.getUniqueId())) {
                continue; // já tem um alvo válido da sessão
            }

            Player nearest = findNearestSessionPlayer(mob.getLocation());
            if (nearest != null) mob.setTarget(nearest);
        }
    }

    private Player findNearestSessionPlayer(Location from) {
        Player best = null;
        double bestDist = Double.MAX_VALUE;

        for (UUID pid : players) {
            if (deadThisFloor.contains(pid)) continue;

            Player p = Bukkit.getPlayer(pid);
            if (p == null || !p.isOnline()) continue;
            if (p.getWorld() == null || from.getWorld() == null) continue;
            if (!p.getWorld().equals(from.getWorld())) continue;

            double dist = p.getLocation().distanceSquared(from);
            if (dist < bestDist) {
                bestDist = dist;
                best = p;
            }
        }

        return best;
    }

    // =========================
    // ACTIONBAR: MOBS RESTANTES
    // =========================

    private void updateMobsActionBar() {
        String text = msg("floor_mobs_actionbar", "&cMobs restantes: &f{count}",
                Map.of("count", String.valueOf(mobs.size())));

        forEachOnline(p -> p.sendActionBar(text));
    }

    // =========================
    // ACTIONBAR: CONTAGEM REGRESSIVA DE CONCLUSÃO
    // =========================
    // ✅ roda depois do último andar (ou do boss) ser limpo, antes do
    // teleporte de volta pro spawn - dá tempo real pro jogador pegar o loot
    // que caiu no chão (principalmente o do boss) em vez de ser jogado pra
    // fora instantaneamente.
    private void startCompletionCountdown(int seconds, Runnable onFinish) {
        if (seconds <= 0) {
            onFinish.run();
            return;
        }

        new org.bukkit.scheduler.BukkitRunnable() {
            int remaining = seconds;

            @Override
            public void run() {
                try {
                    if (ended) {
                        cancel();
                        return;
                    }

                    if (remaining <= 0) {
                        cancel();
                        onFinish.run();
                        return;
                    }

                    String text = msg("completion_countdown_actionbar",
                            "&aColetando recompensas... &f{seconds}s&a restantes!",
                            Map.of("seconds", String.valueOf(remaining)));
                    forEachOnline(p -> p.sendActionBar(text));

                    remaining--;
                } catch (Throwable t) {
                    // ✅ se essa tarefa (que repete a cada segundo) travar de alguma
                    // forma, o Bukkit cancela ela sozinho depois da exceção e
                    // onFinish() nunca roda - sessão fica presa pra sempre. Em vez
                    // de deixar travado, força a conclusão imediatamente.
                    plugin.getLogger().severe(log(
                            "dungeon.completion_countdown_failed",
                            "startCompletionCountdown falhou, forçando conclusão: {err}",
                            Map.of("err", String.valueOf(t))
                    ));
                    t.printStackTrace();
                    cancel();
                    if (!ended) onFinish.run();
                }
            }
        }.runTaskTimer(plugin, 0L, 20L);
    }

    private void stopFloorMonitor() {
        if (monitorTaskId != -1) {
            Bukkit.getScheduler().cancelTask(monitorTaskId);
            monitorTaskId = -1;
        }
    }

    /**
     * Tira da contagem só quem morreu ou sumiu de verdade. Bukkit.getEntity() também devolve null
     * quando o chunk do mob descarregou; antes isso contava como morto e limpava o andar sozinho.
     */
    private void pruneMobsSet() {
        mobs.removeIf(uuid -> {
            Entity e = Bukkit.getEntity(uuid);
            if (e != null) {
                if (e.isDead() || !(e instanceof LivingEntity)) {
                    mobLastSeen.remove(uuid);
                    return true;
                }
                mobLastSeen.put(uuid, e.getLocation());
                return false;
            }

            if (loadAround(mobLastSeen.get(uuid))) return false; // reaparece quando o chunk carregar
            mobLastSeen.remove(uuid);
            return true;
        });
    }

    /**
     * Segura carregados os chunks em volta de onde o mob estava (ele pode ter cruzado a borda entre
     * uma checagem e outra). True se algum ainda não estava pronto, ou seja, se o mob pode estar nele.
     */
    private boolean loadAround(Location loc) {
        if (loc == null || loc.getWorld() == null) return false;
        World w = loc.getWorld();
        int cx = loc.getBlockX() >> 4, cz = loc.getBlockZ() >> 4;

        boolean pending = false;
        for (int x = cx - 1; x <= cx + 1; x++) {
            for (int z = cz - 1; z <= cz + 1; z++) {
                boolean loaded = w.isChunkLoaded(x, z);
                if (loaded && w.getChunkAt(x, z).isEntitiesLoaded()) continue;
                pending = true;
                if (!loaded && w.addPluginChunkTicket(x, z, plugin)) heldChunks.add(w.getChunkAt(x, z));
            }
        }
        return pending;
    }

    private void releaseChunks() {
        for (Chunk c : heldChunks) c.getWorld().removePluginChunkTicket(c.getX(), c.getZ(), plugin);
        heldChunks.clear();
    }

    /** Mob dessa sessão que ainda conta no andar atual? (o resto é sobra e pode ser removido) */
    public boolean isTracking(UUID mobId) {
        return mobs.contains(mobId);
    }

    /** Está no mundo da arena do andar atual. Sem local conhecido, não dá pra dizer que não está. */
    private boolean isInArenaWorld(Player p) {
        return currentFloorSpawn == null || currentFloorSpawn.getWorld() == null
                || currentFloorSpawn.getWorld().equals(p.getWorld());
    }

    /** Quem saiu do mundo da arena sem /tower leave (teleporte de outro plugin, portal...) volta pro andar. */
    private void bringBackPlayersOutside() {
        forEachOnline(p -> {
            if (deadThisFloor.contains(p.getUniqueId()) || p.isDead() || isInArenaWorld(p)) return;
            if (!warnedOutside) {
                warnedOutside = true;
                plugin.getLogger().warning(p.getName() + " saiu da arena de " + dungeonId + " (foi pra "
                        + p.getWorld().getName() + ") no andar " + floor + "; trazendo de volta.");
            }
            p.teleport(currentFloorSpawn);
        });
    }

    // =========================
    // SPAWN MOBS (MYTHIC)
    // =========================

    private int spawnFloorMobs(ConfigurationSection floorSec) {
        int tracked = 0;

        FileConfiguration d = dungeon();
        if (d == null) return 0;

        List<Map<?, ?>> mobListBase = floorSec.getMapList("mobs");
        List<Map<?, ?>> mobListArena = getArenaMobOverrides(d, floor);

        for (int idx = 0; idx < mobListBase.size(); idx++) {

            Map<?, ?> mobEntry = mobListBase.get(idx);

            String vanillaType = mobEntry.get("type") != null ? String.valueOf(mobEntry.get("type")) : null;
            String mythicMob = mobEntry.get("mythic") != null ? String.valueOf(mobEntry.get("mythic")) : null;

            int amount = 1;
            if (mobEntry.get("amount") instanceof Number n) amount = n.intValue();
            if (amount < 0) amount = 0;

            Object spawnsObj = mobEntry.get("spawns");

            if (mobListArena != null && idx < mobListArena.size()) {
                Map<?, ?> arenaEntry = mobListArena.get(idx);
                if (arenaEntry != null && arenaEntry.get("spawns") instanceof List<?>) {
                    spawnsObj = arenaEntry.get("spawns");
                }
            }

            List<Location> spawns = new ArrayList<>();
            if (spawnsObj instanceof List<?> list) {
                for (Object o : list) {
                    if (o instanceof Map<?, ?> map) {
                        Location loc = readLocation(map);
                        if (loc != null) spawns.add(loc);
                    }
                }
            }

            if (spawns.isEmpty()) {
                Player any = firstOnlinePlayer();
                if (any != null) spawns.add(any.getLocation());
            }

            if (spawns.isEmpty()) continue;

            floorSpawnPoints.addAll(spawns);

            for (int i = 0; i < amount; i++) {
                Location loc = spawns.get(i % spawns.size());

                if (mythicMob == null || mythicMob.isBlank()) {
                    if (vanillaType == null || vanillaType.isBlank()) continue;

                    LivingEntity spawned = spawnVanillaMob(vanillaType, loc);
                    if (spawned != null) {
                        applyVanillaEquipment(spawned, mobEntry, vanillaType);
                        trackMob(spawned);
                        vanillaMobEntries.put(spawned.getUniqueId(), mobEntry);
                        tracked++;
                    }
                    continue;
                }

                UUID uuid = spawnMythicMobUUID(mythicMob, loc);
                if (uuid == null) continue;

                mobs.add(uuid);
                mobLastSeen.put(uuid, loc);
                vanillaMobEntries.put(uuid, mobEntry);

                if (!tryTagMythicNow(uuid)) {
                    scheduleTagRetry(uuid);
                } else {
                    tracked++;
                }
            }
        }

        return tracked;
    }

    private List<Map<?, ?>> getArenaMobOverrides(FileConfiguration d, int floorNumber) {
        if (arenaIndex <= 1) return null;
        if (d == null) return null;

        String key = dungeonId.toLowerCase(Locale.ROOT) + "_arena" + arenaIndex;
        String path = key + ".floors." + floorNumber + ".mobs";

        List<Map<?, ?>> list = d.getMapList(path);
        return (list == null || list.isEmpty()) ? null : list;
    }

    private LivingEntity spawnVanillaMob(String typeName, Location loc) {
        try {
            EntityType type = EntityType.valueOf(typeName.toUpperCase(Locale.ROOT));
            Entity e = loc.getWorld().spawnEntity(loc, type);
            if (e instanceof LivingEntity le) return le;
            return null;
        } catch (Exception ex) {
            plugin.getLogger().warning(log(
                    "dungeon.vanilla_mob_invalid",
                    "Mob vanilla inválido: {mob} (dungeon {dungeon}, floor {floor})",
                    Map.of(
                            "mob", String.valueOf(typeName),
                            "dungeon", String.valueOf(dungeonId),
                            "floor", String.valueOf(floor)
                    )
            ));
            return null;
        }
    }

    // =========================
    // EQUIPAMENTO (MOBS VANILLA)
    // =========================

    private void applyVanillaEquipment(LivingEntity entity, Map<?, ?> mobEntry, String vanillaType) {
        Object equipObj = mobEntry.get("equipment");
        if (!(equipObj instanceof Map<?, ?> equipMap)) return;

        EntityEquipment eq = entity.getEquipment();
        if (eq == null) return;

        setEquipmentSlot(eq, equipMap, "hand", vanillaType, eq::setItemInMainHand);
        setEquipmentSlot(eq, equipMap, "offhand", vanillaType, eq::setItemInOffHand);
        setEquipmentSlot(eq, equipMap, "helmet", vanillaType, eq::setHelmet);
        setEquipmentSlot(eq, equipMap, "chestplate", vanillaType, eq::setChestplate);
        setEquipmentSlot(eq, equipMap, "leggings", vanillaType, eq::setLeggings);
        setEquipmentSlot(eq, equipMap, "boots", vanillaType, eq::setBoots);

        // não dropa o equipamento configurado quando o mob morre
        eq.setItemInMainHandDropChance(0f);
        eq.setItemInOffHandDropChance(0f);
        eq.setHelmetDropChance(0f);
        eq.setChestplateDropChance(0f);
        eq.setLeggingsDropChance(0f);
        eq.setBootsDropChance(0f);
    }

    private void setEquipmentSlot(EntityEquipment eq, Map<?, ?> equipMap, String slot, String vanillaType, Consumer<ItemStack> setter) {
        Object raw = equipMap.get(slot);
        if (raw == null) return;

        // aceita tanto "slot: MATERIAL" quanto "slot: { material: MATERIAL, enchantments: {...} }"
        String materialName;
        Map<?, ?> enchantments = null;

        if (raw instanceof Map<?, ?> slotMap) {
            Object matObj = slotMap.get("material");
            materialName = matObj == null ? null : String.valueOf(matObj);

            Object enchObj = slotMap.get("enchantments");
            if (enchObj instanceof Map<?, ?> em) enchantments = em;
        } else {
            materialName = String.valueOf(raw);
        }

        if (materialName == null || materialName.isBlank()) return;

        try {
            Material mat = Material.valueOf(materialName.toUpperCase(Locale.ROOT));
            ItemStack stack = new ItemStack(mat);
            applyEnchantments(stack, enchantments, slot, vanillaType);
            setter.accept(stack);
        } catch (Exception ex) {
            plugin.getLogger().warning(log(
                    "dungeon.equipment_invalid_item",
                    "Equipamento inválido: {item} (slot {slot}, mob {mob})",
                    Map.of("item", materialName, "slot", slot, "mob", String.valueOf(vanillaType))
            ));
        }
    }

    private void applyEnchantments(ItemStack stack, Map<?, ?> enchantments, String slot, String vanillaType) {
        if (enchantments == null || enchantments.isEmpty()) return;

        for (var e : enchantments.entrySet()) {
            String enchName = String.valueOf(e.getKey()).toLowerCase(Locale.ROOT);

            int level = 1;
            if (e.getValue() instanceof Number n) level = n.intValue();
            if (level < 1) level = 1;

            Enchantment ench = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(enchName));
            if (ench == null) {
                plugin.getLogger().warning(log(
                        "dungeon.equipment_invalid_enchantment",
                        "Encantamento inválido: {enchant} (slot {slot}, mob {mob})",
                        Map.of("enchant", enchName, "slot", slot, "mob", String.valueOf(vanillaType))
                ));
                continue;
            }

            stack.addUnsafeEnchantment(ench, level);
        }
    }

    private UUID spawnMythicMobUUID(String mythicInternalName, Location loc) {
        if (Bukkit.getPluginManager().getPlugin("MythicMobs") == null) {
            plugin.getLogger().warning(log(
                    "dungeon.mythic_missing",
                    "MythicMobs não instalado, mas pediu mythic: {mob}",
                    Map.of("mob", String.valueOf(mythicInternalName))
            ));
            return null;
        }

        try {
            Class<?> mythicBukkit = Class.forName("io.lumine.mythic.bukkit.MythicBukkit");
            Method inst = mythicBukkit.getMethod("inst");
            Object instObj = inst.invoke(null);

            Method getMobManager = instObj.getClass().getMethod("getMobManager");
            Object mobManager = getMobManager.invoke(instObj);

            Method spawnMob = mobManager.getClass().getMethod("spawnMob", String.class, Location.class);
            Object activeMob = spawnMob.invoke(mobManager, mythicInternalName, loc);

            try {
                Method getEntity = activeMob.getClass().getMethod("getEntity");
                Object ent = getEntity.invoke(activeMob);

                if (ent instanceof Entity bukkitEntity) return bukkitEntity.getUniqueId();

                try {
                    Method getBukkitEntity = ent.getClass().getMethod("getBukkitEntity");
                    Object bukkit = getBukkitEntity.invoke(ent);
                    if (bukkit instanceof Entity bukkitEntity) return bukkitEntity.getUniqueId();
                } catch (Throwable ignored) {}
            } catch (Throwable ignored) {}

            return null;

        } catch (Throwable t) {
            plugin.getLogger().warning(log(
                    "dungeon.mythic_spawn_failed",
                    "Falha MythicMob: {mob} ({err})",
                    Map.of(
                            "mob", String.valueOf(mythicInternalName),
                            "err", t.getClass().getSimpleName()
                    )
            ));
            return null;
        }
    }

    private boolean tryTagMythicNow(UUID uuid) {
        Entity e = Bukkit.getEntity(uuid);
        if (!(e instanceof LivingEntity le)) return false;
        trackMob(le);
        return true;
    }

    private void scheduleTagRetry(UUID uuid) {
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (ended) return;
            Entity e = Bukkit.getEntity(uuid);
            if (e instanceof LivingEntity le) {
                boolean has = false;
                for (String t : le.getScoreboardTags()) {
                    if (t.startsWith(TAG_PREFIX)) {
                        has = true;
                        break;
                    }
                }
                if (!has) trackMob(le);
            }
        }, 1L);
    }

    private void trackMob(LivingEntity entity) {
        entity.addScoreboardTag(TAG_PREFIX + sessionId.toString());
        mobs.add(entity.getUniqueId());
        mobLastSeen.put(entity.getUniqueId(), entity.getLocation());
        entity.setRemoveWhenFarAway(false); // despawn por distância contava como morte

        // ✅ já nasce perseguindo alguém da sessão, em vez de esperar a IA vanilla notar o player
        if (entity instanceof Mob mob) {
            Player nearest = findNearestSessionPlayer(entity.getLocation());
            if (nearest != null) mob.setTarget(nearest);
        }
    }

    // =========================
    // EXTERNAL SPAWNS
    // =========================

    public void handleExternalMobSpawn(LivingEntity entity) {
        if (ended) return;
        // armor stand, NPC e pet domesticado não são inimigos: rastrear um deles travaria o andar
        if (!(entity instanceof Mob) || entity.hasMetadata("NPC")) return;
        if (entity instanceof Tameable pet && pet.isTamed()) return;

        for (String t : entity.getScoreboardTags()) {
            if (t.startsWith(TAG_PREFIX)) return;
        }

        // ✅ mob invocado por outro mob (ex: Vex de um Evoker) - se quem invocou
        // já é um mob rastreado dessa sessão, rastreia o filhote direto, sem
        // depender do raio abaixo. Sem isso, um Evoker que andou longe do ponto
        // de spawn original do andar faz o Vex nascer fora do raio e nunca ser
        // rastreado - ele sobra vivo quando o andar muda (clearTrackedMobs só
        // remove quem está no set `mobs`).
        if (entity instanceof Vex vex) {
            if (tryTrackVexBySummoner(vex)) return;
        }

        int radius = plugin.getConfig().getInt("tower.tracking.spawn_radius", 30);
        if (!floorSpawnPoints.isEmpty()) {
            for (Location point : floorSpawnPoints) {
                if (point == null) continue;
                if (point.getWorld() == null || entity.getWorld() == null) continue;
                if (!point.getWorld().equals(entity.getWorld())) continue;

                if (point.distanceSquared(entity.getLocation()) <= (radius * radius)) {
                    trackMob(entity);
                    return;
                }
            }
        }

        // ✅ Vex.getSummoner() pode ainda não estar preenchido no exato instante
        // do CreatureSpawnEvent (timing do NMS) - se as duas checagens acima
        // falharam, tenta de novo daqui a alguns ticks, quando o vínculo com o
        // invocador já está garantido. Confirmado em produção 2026-08-23: sem
        // isso, Vex ficavam sem rastrear e sobravam vivos na arena depois da
        // dungeon acabar, além de não terem o drop vanilla limpo na morte.
        if (entity instanceof Vex vex) {
            scheduleVexSummonerRetry(vex);
        }
    }

    private boolean tryTrackVexBySummoner(Vex vex) {
        Mob summoner = vex.getSummoner();
        if (summoner != null && mobs.contains(summoner.getUniqueId())) {
            trackMob(vex);
            return true;
        }
        return false;
    }

    private void scheduleVexSummonerRetry(Vex vex) {
        UUID vexId = vex.getUniqueId();
        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            if (ended) return;
            Entity e = Bukkit.getEntity(vexId);
            if (!(e instanceof Vex freshVex) || !freshVex.isValid()) return;

            for (String t : freshVex.getScoreboardTags()) {
                if (t.startsWith(TAG_PREFIX)) return;
            }

            tryTrackVexBySummoner(freshVex);
        }, 5L);
    }

    // =========================
    // MOB DEATH
    // =========================

    public void handleMobDeath(LivingEntity entity) {
        if (ended) return;

        Map<?, ?> mobEntry = vanillaMobEntries.remove(entity.getUniqueId());
        if (mobEntry != null) {
            rollVanillaDrops(entity, mobEntry);
        }

        mobs.remove(entity.getUniqueId());
        mobLastSeen.remove(entity.getUniqueId());
        if (transitioning) return;
        pruneMobsSet();

        if (mobs.isEmpty()) {
            FileConfiguration d = dungeon();
            if (d != null) onFloorCleared(d);
        }
    }

    // =========================
    // DROPS CUSTOM (VANILLA E MYTHIC)
    // =========================
    // Sistema de drop PRÓPRIO do InfinityTower (nada a ver com o "Drops:" nativo
    // do MythicMobs) - vale tanto pra mob vanilla (type: X) quanto pra mob mythic
    // (mythic: X). Existe justamente pra não ficar preso ao que o MythicMobs
    // consegue dropar nativamente (só vanilla/mythic/mmoitems) - aqui dá pra dar
    // item de QUALQUER plugin, inclusive Slimefun/AbsolutUtils.
    //
    // Formato esperado na config do andar, dentro de cada entrada de "mobs" - uma
    // string por drop, mesmo estilo "chave{param=valor,...}" já usado nos
    // ingredientes das crafting-stations do MMOItems:
    //   drops:
    //     - 'mmoitem{type=MATERIAL,id=FOSSILIZED_BONE,amount=1,chance=30}'
    //     - 'mmoitem{type=MATERIAL,id=CORRUPTED_SPORE,amount=1-2,chance=25}'
    //     - 'material{type=GOLD_NUGGET,amount=1,chance=10}'
    //     - 'slimefun{id=RADIANT_SHARD,amount=1,chance=6}'
    // "amount" aceita número fixo ou faixa "min-max". "chance" é 0-100, cada
    // entrada da lista é rolada de forma independente (não é um sorteio único).
    private static final Pattern DROP_STRING_PATTERN = Pattern.compile("^(\\w+)\\{(.*)\\}$");

    private void rollVanillaDrops(LivingEntity entity, Map<?, ?> mobEntry) {
        Object dropsObj = mobEntry.get("drops");
        if (!(dropsObj instanceof List<?> dropsList) || dropsList.isEmpty()) return;

        Location loc = entity.getLocation();
        if (loc.getWorld() == null) return;

        for (Object o : dropsList) {
            if (o == null) continue;
            ItemStack drop = parseDropString(String.valueOf(o).trim());
            if (drop != null) {
                loc.getWorld().dropItemNaturally(loc, drop);
            }
        }
    }

    private ItemStack parseDropString(String raw) {
        Matcher matcher = DROP_STRING_PATTERN.matcher(raw);
        if (!matcher.matches()) {
            plugin.getLogger().warning(log(
                    "dungeon.drop_invalid_format",
                    "Formato de drop inválido: {raw} (dungeon {dungeon}, floor {floor})",
                    Map.of("raw", raw, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
            ));
            return null;
        }

        String kind = matcher.group(1).toLowerCase(Locale.ROOT);
        Map<String, String> params = parseDropParams(matcher.group(2));

        double chance = parseChance(params.get("chance"));
        if (chance < 100.0 && ThreadLocalRandom.current().nextDouble(100.0) >= chance) return null;

        int amount = parseAmount(params.get("amount"));
        if (amount <= 0) return null;

        if (kind.equals("mmoitem")) {
            return buildMmoitemDrop(params.get("type"), params.get("id"), amount, raw);
        }

        if (kind.equals("material") || kind.equals("vanilla")) {
            return buildMaterialDrop(params.get("type"), amount, raw);
        }

        if (kind.equals("slimefun")) {
            return buildSlimefunDrop(params.get("id"), amount, raw);
        }

        plugin.getLogger().warning(log(
                "dungeon.drop_unknown_kind",
                "Tipo de drop desconhecido '{kind}' em: {raw} (dungeon {dungeon}, floor {floor})",
                Map.of("kind", kind, "raw", raw, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
        ));
        return null;
    }

    private ItemStack buildMmoitemDrop(String typeName, String id, int amount, String raw) {
        if (typeName == null || id == null) {
            plugin.getLogger().warning(log(
                    "dungeon.drop_missing_params",
                    "Drop mmoitem sem type/id: {raw} (dungeon {dungeon}, floor {floor})",
                    Map.of("raw", raw, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
            ));
            return null;
        }

        try {
            Type type = Type.get(typeName.toUpperCase(Locale.ROOT));
            if (type == null) {
                plugin.getLogger().warning(log(
                        "dungeon.drop_invalid_mmoitem_type",
                        "Tipo de mmoitem inválido no drop: {type} (dungeon {dungeon}, floor {floor})",
                        Map.of("type", typeName, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
                ));
                return null;
            }

            ItemStack item = MMOItems.plugin.getItem(type, id.toUpperCase(Locale.ROOT));
            if (item == null || item.getType().isAir()) {
                plugin.getLogger().warning(log(
                        "dungeon.drop_invalid_mmoitem_id",
                        "Item mmoitem não encontrado no drop: {type}/{id} (dungeon {dungeon}, floor {floor})",
                        Map.of("type", typeName, "id", id, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
                ));
                return null;
            }

            item.setAmount(Math.min(amount, item.getMaxStackSize()));
            return item;
        } catch (Exception ex) {
            plugin.getLogger().warning(log(
                    "dungeon.drop_mmoitem_error",
                    "Erro ao gerar drop mmoitem {type}/{id}: {error}",
                    Map.of("type", typeName, "id", id, "error", String.valueOf(ex.getMessage()))
            ));
            return null;
        }
    }

    private ItemStack buildMaterialDrop(String typeName, int amount, String raw) {
        if (typeName == null) {
            plugin.getLogger().warning(log(
                    "dungeon.drop_missing_params",
                    "Drop material sem type: {raw} (dungeon {dungeon}, floor {floor})",
                    Map.of("raw", raw, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
            ));
            return null;
        }

        try {
            Material material = Material.valueOf(typeName.toUpperCase(Locale.ROOT));
            return new ItemStack(material, amount);
        } catch (Exception ex) {
            plugin.getLogger().warning(log(
                    "dungeon.drop_invalid_material",
                    "Material inválido no drop: {material} (dungeon {dungeon}, floor {floor})",
                    Map.of("material", typeName, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
            ));
            return null;
        }
    }

    private ItemStack buildSlimefunDrop(String id, int amount, String raw) {
        if (id == null) {
            plugin.getLogger().warning(log(
                    "dungeon.drop_missing_params",
                    "Drop slimefun sem id: {raw} (dungeon {dungeon}, floor {floor})",
                    Map.of("raw", raw, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
            ));
            return null;
        }

        // Slimefun é softdepend (opcional) - nunca chamar a API dele sem
        // checar antes, senão dá NoClassDefFoundError em servidor sem o plugin.
        if (!Bukkit.getPluginManager().isPluginEnabled("Slimefun")) {
            plugin.getLogger().warning(log(
                    "dungeon.drop_slimefun_not_installed",
                    "Drop slimefun ignorado (Slimefun não está instalado/ativo): {raw} (dungeon {dungeon}, floor {floor})",
                    Map.of("raw", raw, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
            ));
            return null;
        }

        try {
            SlimefunItem sfItem = SlimefunItem.getById(id.toUpperCase(Locale.ROOT));
            if (sfItem == null) {
                plugin.getLogger().warning(log(
                        "dungeon.drop_invalid_slimefun_id",
                        "Item slimefun não encontrado no drop: {id} (dungeon {dungeon}, floor {floor})",
                        Map.of("id", id, "dungeon", String.valueOf(dungeonId), "floor", String.valueOf(floor))
                ));
                return null;
            }

            ItemStack item = sfItem.getItem().clone();
            item.setAmount(Math.min(amount, item.getMaxStackSize()));
            return item;
        } catch (Throwable t) {
            plugin.getLogger().warning(log(
                    "dungeon.drop_slimefun_error",
                    "Erro ao gerar drop slimefun {id}: {error}",
                    Map.of("id", id, "error", String.valueOf(t.getMessage()))
            ));
            return null;
        }
    }

    private Map<String, String> parseDropParams(String body) {
        Map<String, String> params = new HashMap<>();
        for (String part : body.split(",")) {
            int eq = part.indexOf('=');
            if (eq <= 0) continue;
            params.put(part.substring(0, eq).trim().toLowerCase(Locale.ROOT), part.substring(eq + 1).trim());
        }
        return params;
    }

    private int parseAmount(String s) {
        if (s == null) return 1;

        int dash = s.indexOf('-');
        if (dash > 0) {
            try {
                int min = Integer.parseInt(s.substring(0, dash).trim());
                int max = Integer.parseInt(s.substring(dash + 1).trim());
                if (max < min) { int tmp = min; min = max; max = tmp; }
                return ThreadLocalRandom.current().nextInt(min, max + 1);
            } catch (NumberFormatException ignored) {
                return 1;
            }
        }

        try {
            return Math.max(0, Integer.parseInt(s.trim()));
        } catch (NumberFormatException ignored) {
            return 1;
        }
    }

    private double parseChance(String s) {
        if (s == null) return 100.0;
        try {
            return Double.parseDouble(s.trim());
        } catch (NumberFormatException ignored) {
            return 100.0;
        }
    }

    // =========================
    // FLOOR CLEARED / NEXT
    // =========================

    private void onFloorCleared(FileConfiguration d) {
        if (ended) return;
        if (transitioning) return;
        transitioning = true;

        stopFloorMonitor();

        try {
            onFloorClearedUnsafe(d);
        } catch (Throwable t) {
            // ✅ rede de segurança: qualquer exceção não prevista aqui dentro
            // (título mal configurado, placeholder quebrado, etc) antes travava
            // a sessão pra sempre com transitioning=true e ended=false - o
            // jogador nunca saía da dungeon, ficava com todo comando/interface
            // bloqueado pelo CommandWhitelistListener até relogar (e nem isso
            // sempre resolvia) ou um admin encerrar a run na mão. Agora, se
            // acontecer, encerra a sessão como ERROR em vez de deixar travado.
            plugin.getLogger().severe(log(
                    "dungeon.floor_cleared_failed",
                    "onFloorCleared falhou de forma inesperada, encerrando a sessão: {err}",
                    Map.of("err", String.valueOf(t))
            ));
            t.printStackTrace();
            end(EndReason.ERROR);
        }
    }

    private void onFloorClearedUnsafe(FileConfiguration d) {
        final int clearedFloor = this.floor;
        final int delay = getDelaySeconds(d);
        final int maxFloors = d.getInt("max_floors", 10);

        giveFloorRewards(d, clearedFloor);

        if (clearedFloor % 10 == 0) {
            String name = firstOnlinePlayerName();
            if (name != null) {
                String display = d.getString("display", dungeonId);
                Bukkit.broadcastMessage(
                        TextUtil.color(
                                langRaw("messages.dungeon_broadcast_floor10",
                                        "&6⚔ &f{player} &econcluiu &6{floor}ª &eorda na &f{dungeon}&e!")
                                        .replace("{player}", name)
                                        .replace("{floor}", String.valueOf(clearedFloor))
                                        .replace("{dungeon}", display)
                        )
                );
            }
        }

        if (clearedFloor >= maxFloors) {
            String display = d.getString("display", dungeonId);

            String titleRaw = d.getString("titles.completed.title");
            String subtitleRaw = d.getString("titles.completed.subtitle");

            if (titleRaw == null) titleRaw = titleDefault("completed.title", "Dungeon Concluída!");
            if (subtitleRaw == null) subtitleRaw = subtitleDefault("completed.subtitle", "Voltando ao spawn...");

            titleRaw = titleRaw.replace("{dungeon}", display);
            subtitleRaw = subtitleRaw.replace("{dungeon}", display);

            titleRaw = TextUtil.applyPlaceholders(titleRaw, clearedFloor, delay);
            subtitleRaw = TextUtil.applyPlaceholders(subtitleRaw, clearedFloor, delay);

            sendTitleToAll(titleRaw, subtitleRaw);

            // grava já: sair, cair ou reiniciar durante a coleta não pode virar derrota
            completed = true;
            recordRunToDatabase(true, maxFloors, elapsedMs());

            startCompletionCountdown(getCompletionDelaySeconds(d), () -> finishDungeon(d));
            return;
        }

        // ✅ NOVO: anuncia "andar limpo" ou "próximo é boss" (textos do próximo andar quando boss)
        int nextFloor = clearedFloor + 1;
        announceNextFloorHint(d, clearedFloor, nextFloor, delay);

        Bukkit.getScheduler().runTaskLater(plugin, () -> {
            this.floor = clearedFloor + 1;
            startFloor();
        }, delay * 20L);
    }

    // =========================
    // FINISH (DB SAVE HERE)
    // =========================

    private void finishDungeon(FileConfiguration d) {
        if (!completed) { // max_floors menor que o andar atual (config estranha): grava aqui
            completed = true;
            recordRunToDatabase(true, d.getInt("max_floors", 10), elapsedMs());
        }

        end(EndReason.FINISH);
    }

    private long elapsedMs() {
        return runStartedAtMs > 0L ? Math.max(0L, System.currentTimeMillis() - runStartedAtMs) : 0L;
    }

    /** Tudo que depende da sessão é copiado aqui; o banco roda em outra thread. */
    private void recordRunToDatabase(boolean finished, int reachedFloor, long durationMs) {
        var db = plugin.getDatabaseManager();
        if (db == null || !db.isConnected()) return;

        final Set<UUID> members = new LinkedHashSet<>(players);
        final UUID leader = (leaderUuid != null) ? leaderUuid : (members.isEmpty() ? null : members.iterator().next());
        if (leader == null) return;
        final boolean party = isPartyMode();

        db.runAsync(() -> {
            for (UUID pid : members) plugin.getPlayerStatsRepository().recordRun(pid, party, finished);

            plugin.getTowerStatsRepository().recordRun(members, dungeonId, party, finished, reachedFloor, durationMs);

            plugin.getRunHistoryRepository().insertRun(
                    dungeonId,
                    finished,
                    reachedFloor,
                    durationMs,
                    party,
                    party ? RunHistoryRepository.partyKey(members) : "",
                    Math.max(1, members.size()),
                    leader,
                    RunHistoryRepository.membersCsv(members)
            );
        });
    }

    private void recordAbandon(UUID pid) {
        var db = plugin.getDatabaseManager();
        if (db == null || !db.isConnected() || runStartedAtMs <= 0L) return;

        final boolean party = isPartyMode();
        final int reached = floor;
        final long duration = elapsedMs();
        db.runAsync(() -> {
            plugin.getPlayerStatsRepository().recordRun(pid, party, false);
            plugin.getTowerStatsRepository().recordRun(Set.of(pid), dungeonId, party, false, reached, duration);
        });
    }

    // =========================
    // END / CLEANUP
    // =========================

    public boolean isEnded() {
        return ended;
    }

    public EndReason getEndReason() {
        return endReason;
    }

    public void end(EndReason reason) {
        if (ended) return;
        // já venceu: o que quer que encerre a contagem de coleta, a run terminou
        if (completed) reason = EndReason.FINISH;
        ended = true;
        endReason = reason;

        // ✅ CRÍTICO: removeSession() precisa rodar sempre, não importa o que
        // quebrar aqui dentro (world de return_spawn inválido/descarregado faz
        // p.teleport() jogar IllegalArgumentException, por exemplo). Antes,
        // qualquer exceção nesse meio abortava o método e nunca chegava no
        // removeSession() no final - como "ended" já tinha virado true, uma
        // nova chamada a end() (por /tower leave, desconexão, etc) fazia
        // nada (guard do topo), deixando o jogador com sessão "fantasma" pra
        // sempre: playerToSession nunca limpo, isInSession() sempre true,
        // todo comando/interface bloqueado pelo CommandWhitelistListener sem
        // nenhum jeito de sair - nem relogar resolvia. Por isso todo o corpo
        // fica num try/finally com o removeSession() garantido no finally.
        try {
            // falha do servidor (ERROR/SHUTDOWN) devolve a chave e não conta como derrota de ninguém
            boolean serverFault = reason == EndReason.ERROR || reason == EndReason.SHUTDOWN;
            if (reason != EndReason.FINISH && !serverFault && runStartedAtMs > 0L && dungeon() != null) {
                recordRunToDatabase(false, Math.max(0, this.floor), elapsedMs());
            }

            announceSessionEnded(reason);

            stopFloorMonitor();
            clearTrackedMobs();
            vanillaMobEntries.clear();
            clearGroundItems(currentFloorSpawn);

            FileConfiguration d = dungeon();

            Location back = readArenaLocationSection(d, "return_spawn");
            if (back == null) back = getFallbackSpawn();

            final Location backFinal = back;
            if (backFinal != null && backFinal.getWorld() != null) {
                forEachOnline(p -> {
                    try {
                        if (p.isDead()) forceRespawnNow(p); // teleporte em jogador morto é ignorado
                        forceAliveState(p);
                        p.teleport(backFinal);
                        protectBackAfterTeleport(p, backFinal);
                    } catch (Throwable t) {
                        // ✅ falha no teleporte de UM jogador não pode impedir a
                        // limpeza da sessão nem o teleporte dos outros.
                        plugin.getLogger().severe(log(
                                "dungeon.end_teleport_failed",
                                "Falha ao teleportar {player} de volta ao fim da dungeon: {err}",
                                Map.of("player", p.getName(), "err", String.valueOf(t))
                        ));
                        t.printStackTrace();
                    }
                });
            } else {
                plugin.getLogger().severe(log(
                        "dungeon.end_no_return_location",
                        "Nenhum return_spawn/fallback válido para {dungeon} - jogadores não foram teleportados de volta.",
                        Map.of("dungeon", dungeonId)
                ));
            }

            deadThisFloor.clear();
            entrySpawnByPlayer.clear();
        } catch (Throwable t) {
            plugin.getLogger().severe(log(
                    "dungeon.end_failed",
                    "end() falhou de forma inesperada: {err}",
                    Map.of("err", String.valueOf(t))
            ));
            t.printStackTrace();
        } finally {
            plugin.getInfinityTowerManager().getSessionManager().removeSession(this);
            if (refund != null && (endReason == EndReason.ERROR || endReason == EndReason.SHUTDOWN)) {
                try {
                    refund.run();
                } catch (Throwable t) {
                    plugin.getLogger().log(java.util.logging.Level.SEVERE, "Falha ao devolver a chave de " + dungeonId, t);
                }
            }
        }
    }

    /**
     * Title avisando o motivo do encerramento pros jogadores que ainda estão online
     * na sessão (ex: o líder saiu/desconectou e a run acabou pra todo mundo).
     * ERROR e FINISH não passam por aqui — já têm suas próprias mensagens/title.
     * Configurável por dungeon em titles.session_ended_leave/disconnect/shutdown
     * (mesmo esquema de titles.completed), com fallback pro lang e depois hardcoded.
     */
    private void announceSessionEnded(EndReason reason) {
        String group = switch (reason) {
            case LEAVE -> "session_ended_leave";
            case DISCONNECT -> "session_ended_disconnect";
            case SHUTDOWN -> "session_ended_shutdown";
            default -> null; // ERROR / FINISH já tratam sua própria mensagem
        };
        if (group == null) return;

        String subtitleDef = switch (reason) {
            case LEAVE -> "&7O líder saiu da dungeon.";
            case DISCONNECT -> "&7O líder desconectou.";
            case SHUTDOWN -> "&7O servidor está reiniciando.";
            default -> "";
        };

        FileConfiguration d = dungeon();

        String titleRaw = (d != null) ? d.getString("titles." + group + ".title") : null;
        String subtitleRaw = (d != null) ? d.getString("titles." + group + ".subtitle") : null;

        if (titleRaw == null || titleRaw.isBlank()) titleRaw = titleDefault(group + ".title", "&c&lRun Encerrada");
        if (subtitleRaw == null || subtitleRaw.isBlank()) subtitleRaw = subtitleDefault(group + ".subtitle", subtitleDef);

        sendTitleToAll(titleRaw, subtitleRaw);
        broadcast(fullMsg(group, subtitleDef));
    }

    private void clearTrackedMobs() {
        stopFloorMonitor();

        for (UUID mobId : new HashSet<>(mobs)) {
            Entity e = Bukkit.getEntity(mobId);
            if (e != null && !e.isDead()) e.remove();
        }
        mobs.clear();
        mobLastSeen.clear();
        releaseChunks();
    }

    // ✅ remove item/xp orb largados no chão perto de um ponto (drop de mob morto,
    // recompensa em item, etc.) - raio generoso o bastante pra cobrir a "sala" toda
    // das arenas reais (dungeons world), sem varrer o mundo inteiro (evitaria pegar
    // item de outra sessão rodando em outro andar/dungeon ao mesmo tempo).
    private static final double GROUND_ITEM_CLEANUP_RADIUS_XZ = 80.0;
    private static final double GROUND_ITEM_CLEANUP_RADIUS_Y = 40.0;

    private void clearGroundItems(Location center) {
        if (center == null || center.getWorld() == null) return;

        for (Entity e : center.getWorld().getNearbyEntities(center,
                GROUND_ITEM_CLEANUP_RADIUS_XZ, GROUND_ITEM_CLEANUP_RADIUS_Y, GROUND_ITEM_CLEANUP_RADIUS_XZ)) {
            if (e instanceof Item || e instanceof ExperienceOrb) {
                e.remove();
            }
        }
    }

    // =========================
    // REWARDS (VIVOS NO ANDAR)
    // =========================

    private void giveFloorRewards(FileConfiguration d, int floorValue) {
        ConfigurationSection rewardsSec = d.getConfigurationSection("floors." + floorValue + ".rewards");
        if (rewardsSec == null) return;
        if (!rewardsSec.getBoolean("enabled", true)) return;

        List<Map<?, ?>> items = rewardsSec.getMapList("items");

        for (UUID pid : new ArrayList<>(players)) {
            if (deadThisFloor.contains(pid)) continue;

            Player p = Bukkit.getPlayer(pid);
            if (p == null || !p.isOnline() || !isInArenaWorld(p)) continue;

            for (Map<?, ?> map : items) {
                String typeName = map.get("type") != null ? String.valueOf(map.get("type")) : null;

                int amount = 1;
                Object amtObj = map.get("amount");
                if (amtObj instanceof Number n) amount = n.intValue();

                if (typeName == null || typeName.isBlank() || amount <= 0) continue;

                try {
                    Material mat = Material.valueOf(typeName.toUpperCase(Locale.ROOT));
                    ItemStack stack = new ItemStack(mat, amount);

                    Map<Integer, ItemStack> leftover = p.getInventory().addItem(stack);
                    if (!leftover.isEmpty()) {
                        for (ItemStack item : leftover.values()) {
                            p.getWorld().dropItemNaturally(p.getLocation(), item);
                        }
                    }
                } catch (Exception ex) {
                    plugin.getLogger().warning(log(
                            "dungeon.reward_invalid_item",
                            "Reward item inválido: {item} (floor {floor})",
                            Map.of("item", String.valueOf(typeName), "floor", String.valueOf(floorValue))
                    ));
                }
            }
        }

        List<String> commands = rewardsSec.getStringList("commands");
        for (UUID pid : new ArrayList<>(players)) {
            if (deadThisFloor.contains(pid)) continue;

            Player p = Bukkit.getPlayer(pid);
            if (p == null || !p.isOnline() || !isInArenaWorld(p)) continue;

            for (String cmd : commands) {
                if (cmd == null || cmd.isBlank()) continue;
                try {
                    Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cmd.replace("{player}", p.getName()));
                } catch (Exception ex) {
                    // ✅ um comando de recompensa quebrado (typo, plugin fora do ar, etc)
                    // não pode travar onFloorCleared() no meio - se propagar daqui, o
                    // startCompletionCountdown()/finishDungeon() nunca roda e o jogador
                    // fica preso pra sempre na sessão (isInSession=true), bloqueado pelo
                    // CommandWhitelistListener de abrir qualquer outra interface do
                    // servidor até relogar ou um admin remover a sessão na mão.
                    plugin.getLogger().warning(log(
                            "dungeon.reward_command_failed",
                            "Comando de recompensa falhou: {cmd} ({err})",
                            Map.of("cmd", String.valueOf(cmd), "err", String.valueOf(ex.getMessage()))
                    ));
                }
            }
        }
    }

    // =========================
    // TITLES / HELPERS
    // =========================

    private int getDelaySeconds(FileConfiguration d) {
        return d.getInt("next_floor_delay_seconds", 5);
    }

    // ✅ tempo antes do teleporte de volta ao completar a dungeon (último
    // andar/boss) - separado do next_floor_delay_seconds (usado só entre
    // andares) porque precisa ser maior o suficiente pro jogador se abaixar
    // e pegar o loot que caiu no chão, principalmente do boss. Configurável
    // por dungeon (chave completion_delay_seconds no yml), padrão 10s.
    private int getCompletionDelaySeconds(FileConfiguration d) {
        return Math.max(0, d.getInt("completion_delay_seconds", 10));
    }

    private void sendDungeonTitleToAll(FileConfiguration d, String titlePath, String subtitlePath, int floor, int delay) {
        String titleRaw = d.getString(titlePath);
        String subtitleRaw = d.getString(subtitlePath);

        if (titleRaw == null) titleRaw = titleDefault("tower_started.title", "Infinity Tower");
        if (subtitleRaw == null) subtitleRaw = subtitleDefault("tower_started.subtitle", "Boa sorte!");

        titleRaw = TextUtil.applyPlaceholders(titleRaw, floor, delay);
        subtitleRaw = TextUtil.applyPlaceholders(subtitleRaw, floor, delay);
        sendTitleToAll(titleRaw, subtitleRaw);
    }

    private void sendTitleToAll(String titleRaw, String subtitleRaw) {
        int fadeIn = plugin.getConfig().getInt("tower.title_times.fade_in_ticks", 10);
        int stay = plugin.getConfig().getInt("tower.title_times.stay_ticks", 60);
        int fadeOut = plugin.getConfig().getInt("tower.title_times.fade_out_ticks", 10);

        forEachOnline(p -> p.sendTitle(TextUtil.color(titleRaw), TextUtil.color(subtitleRaw), fadeIn, stay, fadeOut));
    }

    private void broadcast(String msg) {
        forEachOnline(p -> p.sendMessage(msg));
    }

    private void forEachOnline(java.util.function.Consumer<Player> action) {
        for (UUID pid : new ArrayList<>(players)) {
            Player p = Bukkit.getPlayer(pid);
            if (p != null && p.isOnline()) action.accept(p);
        }
    }

    private Player firstOnlinePlayer() {
        for (UUID pid : new ArrayList<>(players)) {
            Player p = Bukkit.getPlayer(pid);
            if (p != null && p.isOnline()) return p;
        }
        return null;
    }

    private String firstOnlinePlayerName() {
        Player p = firstOnlinePlayer();
        return p != null ? p.getName() : null;
    }

    // =========================
    // ENTRY SPAWNS (SOLO / PARTY)
    // =========================

    private Location pickEntryForPlayer(FileConfiguration d, Player p) {
        if (d == null || p == null) return null;

        if (partyRun && leaderUuid != null) {
            if (p.getUniqueId().equals(leaderUuid)) {
                Location leader = readArenaLocationSection(d, "party_leader_spawn");
                if (leader != null) return leader;
            } else {
                Location member = pickRandomArenaListSpawn(d, "party_member_spawns");
                if (member != null) return member;
            }
        }

        return pickRandomPlayerSpawn(d);
    }

    private Location pickRandomArenaListSpawn(FileConfiguration d, String pathWithoutPrefix) {
        String pfx = arenaPrefix(d);
        List<Map<?, ?>> list = d.getMapList(pfx + pathWithoutPrefix);
        if (list == null || list.isEmpty()) return null;
        Map<?, ?> pick = list.get(new Random().nextInt(list.size()));
        return readLocation(pick);
    }

    // =========================
    // LOCATIONS
    // =========================

    private Location pickRandomPlayerSpawn(FileConfiguration d) {
        String pfx = arenaPrefix(d);
        List<Map<?, ?>> list = d.getMapList(pfx + "player_spawns");
        if (list == null || list.isEmpty()) return null;
        Map<?, ?> pick = list.get(new Random().nextInt(list.size()));
        return readLocation(pick);
    }

    private Location readArenaLocationSection(FileConfiguration cfg, String pathWithoutPrefix) {
        if (cfg == null) return null;
        String pfx = arenaPrefix(cfg);
        return readLocationSection(cfg, pfx + pathWithoutPrefix);
    }

    /**
     * Lê um caminho que pode ser tanto UM ponto único (mapa world/x/y/z/yaw/pitch)
     * quanto uma LISTA de pontos (cada item um mapa igual). Lista vazia == "não
     * configurado" (mesmo caso de readArenaLocationSection retornando null).
     */
    private List<Location> readArenaLocationList(FileConfiguration cfg, String pathWithoutPrefix) {
        List<Location> result = new ArrayList<>();
        if (cfg == null) return result;

        String pfx = arenaPrefix(cfg);
        String path = pfx + pathWithoutPrefix;

        if (cfg.isList(path)) {
            for (Map<?, ?> map : cfg.getMapList(path)) {
                Location loc = readLocation(map);
                if (loc != null) result.add(loc);
            }
        } else {
            Location single = readLocationSection(cfg, path);
            if (single != null) result.add(single);
        }

        return result;
    }

    private Location readLocationSection(FileConfiguration cfg, String path) {
        if (cfg == null) return null;
        ConfigurationSection sec = cfg.getConfigurationSection(path);
        if (sec == null) return null;

        Map<String, Object> map = new HashMap<>();
        for (String key : sec.getKeys(false)) map.put(key, sec.get(key));
        return readLocation(map);
    }

    private Location readLocation(Map<?, ?> map) {
        if (map == null) return null;

        String worldName = map.get("world") != null ? String.valueOf(map.get("world")) : "world";
        World world = Bukkit.getWorld(worldName);
        if (world == null) return null;

        double x = getDouble(map.get("x"), 0);
        double y = getDouble(map.get("y"), 64);
        double z = getDouble(map.get("z"), 0);
        float yaw = (float) getDouble(map.get("yaw"), 0);
        float pitch = (float) getDouble(map.get("pitch"), 0);

        return new Location(world, x, y, z, yaw, pitch);
    }

    /** return_spawn da arena (ou o spawn global de fallback). Usado também pela recuperação de jogador travado. */
    public Location getReturnLocation() {
        Location back = readArenaLocationSection(dungeon(), "return_spawn");
        if (back == null || back.getWorld() == null) back = getFallbackSpawn();
        return back;
    }

    private Location getFallbackSpawn() {
        String worldName = plugin.getConfig().getString("spawn.world", "world");
        World world = Bukkit.getWorld(worldName);
        if (world == null) return null;

        double x = plugin.getConfig().getDouble("spawn.x", 0.5);
        double y = plugin.getConfig().getDouble("spawn.y", 100.0);
        double z = plugin.getConfig().getDouble("spawn.z", 0.5);
        float yaw = (float) plugin.getConfig().getDouble("spawn.yaw", 0.0);
        float pitch = (float) plugin.getConfig().getDouble("spawn.pitch", 0.0);

        return new Location(world, x, y, z, yaw, pitch);
    }

    private double getDouble(Object o, double def) {
        if (o instanceof Number n) return n.doubleValue();
        try {
            if (o != null) return Double.parseDouble(String.valueOf(o));
        } catch (Exception ignored) {}
        return def;
    }
}