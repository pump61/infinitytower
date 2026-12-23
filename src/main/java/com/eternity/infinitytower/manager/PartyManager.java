package com.eternity.infinitytower.manager;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.party.Party;
import com.eternity.infinitytower.util.TextUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.*;

public final class PartyManager {

    private final InfinityTower plugin;

    // player -> party
    private final Map<UUID, Party> partyByPlayer = new java.util.concurrent.ConcurrentHashMap<>();

    // invited -> invite info
    private final Map<UUID, Invite> invites = new HashMap<>();

    private final int maxSize = 4;

    private static final class Invite {
        final UUID inviterLeader;
        final String inviterNameSnapshot;
        final String targetNameSnapshot;
        final long expiresAtMillis;
        final int taskId;

        Invite(UUID inviterLeader, String inviterNameSnapshot, String targetNameSnapshot, long expiresAtMillis, int taskId) {
            this.inviterLeader = inviterLeader;
            this.inviterNameSnapshot = inviterNameSnapshot;
            this.targetNameSnapshot = targetNameSnapshot;
            this.expiresAtMillis = expiresAtMillis;
            this.taskId = taskId;
        }
    }

    public PartyManager(InfinityTower plugin) {
        this.plugin = plugin;
    }

    public Party getParty(UUID player) {
        return partyByPlayer.get(player);
    }

    public int getMaxSize() {
        return maxSize;
    }

    // =========================
    // DISCONNECT / FORCE REMOVE
    // =========================

    /**
     * Remove o player da party por desconexão.
     * - líder: disband
     * - membro: remove; se sobrar 1 => disband
     */
    public void handleDisconnect(UUID uuid) {
        if (uuid == null) return;

        Party party = partyByPlayer.get(uuid);

        // sempre limpa convite do cara
        clearInvite(uuid);

        if (party == null) return;

        boolean isLeader = party.isLeader(uuid);

        if (isLeader) {
            disbandParty(party);
            return;
        }

        // remove membro
        party.remove(uuid);
        partyByPlayer.remove(uuid);

        String name = Bukkit.getOfflinePlayer(uuid).getName();
        if (name == null) name = "Desconhecido";

        // se ficou só 1 (ou 0) dissolve
        if (party.size() <= 1) {
            dissolve(party);
            return;
        }

        broadcastParty(party, "party_player_left", Map.of(
                "player", name,
                "size", String.valueOf(party.size()),
                "max", String.valueOf(maxSize)
        ));
    }

    public void leaveById(UUID playerId) {
        handleDisconnect(playerId);
    }

    /**
     * Força disband se o líder desconectou.
     * Se não for líder, cai no handleDisconnect padrão.
     */
    public void disbandByLeader(UUID leaderId) {
        if (leaderId == null) return;

        Party party = partyByPlayer.get(leaderId);
        clearInvite(leaderId);

        if (party == null) return;

        if (!party.isLeader(leaderId)) {
            handleDisconnect(leaderId);
            return;
        }

        disbandParty(party);
    }

    /** Líder desfez a party (comando ou desconexão): a run da party acaba junto. */
    public void disbandParty(Party party) {
        if (party == null) return;
        List<UUID> members = new ArrayList<>(party.getMembers());

        dissolve(party);

        for (UUID m : members) {
            Player p = Bukkit.getPlayer(m);
            if (p != null && p.isOnline()) syncDungeonSessionLeave(p);
        }
    }

    /**
     * Só apaga a party, sem tocar em dungeon nenhuma. Usado quando sobra 1 pessoa: antes isso
     * encerrava a run de quem ficou só porque o parceiro caiu.
     */
    private void dissolve(Party party) {
        broadcastParty(party, "party_disbanded");
        removeMappings(party);
        for (UUID m : new ArrayList<>(party.getMembers())) party.remove(m);
    }

    private void removeMappings(Party party) {
        for (UUID m : new ArrayList<>(party.getMembers())) {
            partyByPlayer.remove(m);
            clearInvite(m);
        }
    }

    // =========================
    // SYNC COM DUNGEON EM ANDAMENTO
    // =========================

    /**
     * Reflete uma saída/remoção da party numa dungeon em andamento:
     * - se o jogador era o líder da SESSÃO (party run), encerra a run pra todo mundo.
     * - se era só um membro da sessão, sai sozinho dela (resto continua).
     * - se ele nem estava em nenhuma sessão, não faz nada.
     */
    private void syncDungeonSessionLeave(Player player) {
        try {
            var sessionManager = plugin.getInfinityTowerManager().getSessionManager();
            var session = sessionManager.getSession(player);
            // run SOLO não tem nada a ver com a party: sair da party não pode encerrar ela
            // (e run já vencida segue até o fim da coleta do loot)
            if (session != null && session.isPartyRun() && !session.isCompleted()) sessionManager.leavePlayer(player);
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.WARNING,
                    "Falha ao tirar " + player.getName() + " da dungeon ao sair da party", t);
        }
    }

    // =========================
    // INVITE
    // =========================

    public void invite(Player inviter, Player target) {
        if (inviter == null || target == null) return;

        if (inviter.getUniqueId().equals(target.getUniqueId())) {
            inviter.sendMessage(fullMsg("party_cannot_invite_self"));
            return;
        }

        UUID inviterId = inviter.getUniqueId();
        UUID targetId = target.getUniqueId();

        Party party = partyByPlayer.get(inviterId);

        // a party só é criada quando o convidado aceita (ver accept): criar aqui deixava quem
        // convidou preso numa party de 1 pessoa se o convite fosse recusado ou expirasse
        if (party != null && !party.isLeader(inviterId)) {
            inviter.sendMessage(fullMsg("party_only_leader_invite"));
            return;
        }

        if (party != null && party.size() >= maxSize) {
            inviter.sendMessage(fullMsg("party_full", Map.of("max", String.valueOf(maxSize))));
            return;
        }

        if (partyByPlayer.containsKey(targetId)) {
            inviter.sendMessage(fullMsg("party_target_already_in_party"));
            return;
        }

        clearInvite(targetId);

        int expireSeconds = plugin.getConfig().getInt("party.invite_expire_seconds", 20);
        if (expireSeconds < 20) expireSeconds = 20;

        long expiresAt = System.currentTimeMillis() + (expireSeconds * 1000L);

        final String inviterNameSnap = inviter.getName();
        final String targetNameSnap = target.getName();

        int taskId = Bukkit.getScheduler().runTaskLater(plugin, () -> {
            Invite current = invites.get(targetId);
            if (current == null) return;

            // só expira se ainda for o mesmo líder que convidou
            if (!current.inviterLeader.equals(inviterId)) return;

            invites.remove(targetId);

            Player inv = Bukkit.getPlayer(inviterId);
            Player tar = Bukkit.getPlayer(targetId);

            if (partyByPlayer.containsKey(targetId)) return;

            if (inv != null && inv.isOnline()) {
                inv.sendMessage(fullMsg("party_invite_expired_inviter", Map.of("player", current.targetNameSnapshot)));
            }
            if (tar != null && tar.isOnline()) {
                tar.sendMessage(fullMsg("party_invite_expired_target", Map.of("player", current.inviterNameSnapshot)));
            }

        }, expireSeconds * 20L).getTaskId();

        invites.put(targetId, new Invite(inviterId, inviterNameSnap, targetNameSnap, expiresAt, taskId));

        inviter.sendMessage(fullMsg("party_invite_sent", Map.of("player", target.getName())));
        target.sendMessage(fullMsg("party_invite_received", Map.of("player", inviter.getName())));
        target.sendMessage(buildInviteButtons());
    }

    // ✅ botões clicáveis (ícones com textura, mesmo padrão do Duels) mandados
    // pro convidado, rodando "/tower accept" ou "/tower deny" ao clicar.
    private Component buildInviteButtons() {
        Component lead = LegacyComponentSerializer.legacySection().deserialize(msg("party_invite_click_lead"));

        Component accept = LegacyComponentSerializer.legacySection()
                .deserialize(msg("party_invite_button_accept"))
                .clickEvent(ClickEvent.runCommand("/tower accept"))
                .hoverEvent(HoverEvent.showText(
                        LegacyComponentSerializer.legacySection().deserialize(msg("party_invite_hover_accept"))));

        Component decline = LegacyComponentSerializer.legacySection()
                .deserialize(msg("party_invite_button_decline"))
                .clickEvent(ClickEvent.runCommand("/tower deny"))
                .hoverEvent(HoverEvent.showText(
                        LegacyComponentSerializer.legacySection().deserialize(msg("party_invite_hover_decline"))));

        return lead.append(accept).append(decline);
    }

    public void accept(Player target) {
        if (target == null) return;

        UUID targetId = target.getUniqueId();
        Invite invite = invites.get(targetId);

        if (invite == null) {
            target.sendMessage(fullMsg("party_no_pending_invite"));
            return;
        }

        if (System.currentTimeMillis() > invite.expiresAtMillis) {
            clearInvite(targetId);
            target.sendMessage(fullMsg("party_invite_expired"));
            return;
        }

        Player inviter = Bukkit.getPlayer(invite.inviterLeader);
        if (inviter == null || !inviter.isOnline()) {
            clearInvite(targetId);
            target.sendMessage(fullMsg("party_leader_offline"));
            return;
        }

        UUID inviterId = inviter.getUniqueId();

        Party party = partyByPlayer.get(inviterId);
        if (party == null) {
            party = new Party(inviterId);
            partyByPlayer.put(inviterId, party);
        } else {
            // ✅ garante mapeamento do líder
            partyByPlayer.put(inviterId, party);
        }

        if (!party.isLeader(inviterId)) {
            clearInvite(targetId);
            target.sendMessage(fullMsg("party_not_party_leader"));
            return;
        }

        if (party.size() >= maxSize) {
            clearInvite(targetId);
            target.sendMessage(fullMsg("party_full", Map.of("max", String.valueOf(maxSize))));
            return;
        }

        if (partyByPlayer.containsKey(targetId)) {
            clearInvite(targetId);
            target.sendMessage(fullMsg("party_already_in_party"));
            return;
        }

        clearInvite(targetId);

        party.add(targetId);
        partyByPlayer.put(targetId, party);

        broadcastParty(party, "party_player_joined", Map.of(
                "player", target.getName(),
                "size", String.valueOf(party.size()),
                "max", String.valueOf(maxSize)
        ));
    }

    public void decline(Player target) {
        if (target == null) return;

        UUID targetId = target.getUniqueId();
        Invite invite = invites.get(targetId);

        if (invite == null) {
            target.sendMessage(fullMsg("party_no_pending_invite"));
            return;
        }

        clearInvite(targetId);
        target.sendMessage(fullMsg("party_invite_declined_target", Map.of("player", invite.inviterNameSnapshot)));

        Player inviter = Bukkit.getPlayer(invite.inviterLeader);
        if (inviter != null && inviter.isOnline()) {
            inviter.sendMessage(fullMsg("party_invite_declined_inviter", Map.of("player", invite.targetNameSnapshot)));
        }
    }

    // =========================
    // LEAVE / KICK / LEADER
    // =========================

    public void leave(Player player) {
        if (player == null) return;

        Party party = partyByPlayer.get(player.getUniqueId());
        if (party == null) {
            player.sendMessage(fullMsg("party_not_in_party"));
            return;
        }

        UUID id = player.getUniqueId();
        boolean wasLeader = party.isLeader(id);

        party.remove(id);
        partyByPlayer.remove(id);
        clearInvite(id);

        // ✅ confirma pro próprio jogador que ele saiu — sem isso, quem saía não recebia nenhuma mensagem
        player.sendMessage(fullMsg("party_you_left"));

        // ✅ sincroniza com uma dungeon em andamento: se ele era o líder da SESSÃO,
        // encerra a run pra todo mundo; se era só um membro, sai sozinho dela.
        // Sem isso, sair da party não tirava ninguém da run — o jogador continuava
        // "preso" na dungeon (e por tabela, indisponível pra ser convidado de novo).
        syncDungeonSessionLeave(player);

        if (party.size() <= 1) {
            dissolve(party);
            return;
        }

        if (wasLeader) {
            UUID newLeader = party.getMembers().iterator().next();
            party.setLeader(newLeader);

            String newLeaderName = Bukkit.getOfflinePlayer(newLeader).getName();
            if (newLeaderName == null) newLeaderName = "Desconhecido";

            broadcastParty(party, "party_leader_left_new_leader", Map.of("player", newLeaderName));
        }

        broadcastParty(party, "party_player_left", Map.of(
                "player", player.getName(),
                "size", String.valueOf(party.size()),
                "max", String.valueOf(maxSize)
        ));
    }

    public void kick(Player leader, String targetName) {
        if (leader == null) return;

        Party party = partyByPlayer.get(leader.getUniqueId());
        if (party == null) {
            leader.sendMessage(fullMsg("party_not_in_party"));
            return;
        }
        if (!party.isLeader(leader.getUniqueId())) {
            leader.sendMessage(fullMsg("party_only_leader_kick"));
            return;
        }

        Player target = Bukkit.getPlayerExact(targetName);
        if (target == null || !target.isOnline()) {
            leader.sendMessage(fullMsg("party_player_offline"));
            return;
        }

        if (!party.contains(target.getUniqueId())) {
            leader.sendMessage(fullMsg("party_player_not_in_party"));
            return;
        }

        if (party.isLeader(target.getUniqueId())) {
            leader.sendMessage(fullMsg("party_cannot_kick_leader"));
            return;
        }

        party.remove(target.getUniqueId());
        partyByPlayer.remove(target.getUniqueId());
        clearInvite(target.getUniqueId());

        target.sendMessage(fullMsg("party_kicked"));

        // ✅ mesma sincronização do leave(): expulso não pode continuar preso na run
        syncDungeonSessionLeave(target);

        if (party.size() <= 1) {
            dissolve(party);
            return;
        }

        broadcastParty(party, "party_player_kicked", Map.of(
                "player", target.getName(),
                "size", String.valueOf(party.size()),
                "max", String.valueOf(maxSize)
        ));
    }

    public void transferLeader(Player currentLeader, String newLeaderName) {
        if (currentLeader == null) return;

        Party party = partyByPlayer.get(currentLeader.getUniqueId());
        if (party == null) {
            currentLeader.sendMessage(fullMsg("party_not_in_party"));
            return;
        }
        if (!party.isLeader(currentLeader.getUniqueId())) {
            currentLeader.sendMessage(fullMsg("party_only_leader_transfer"));
            return;
        }

        Player target = Bukkit.getPlayerExact(newLeaderName);
        if (target == null || !target.isOnline()) {
            currentLeader.sendMessage(fullMsg("party_player_offline"));
            return;
        }
        if (!party.contains(target.getUniqueId())) {
            currentLeader.sendMessage(fullMsg("party_player_not_in_party"));
            return;
        }

        party.setLeader(target.getUniqueId());

        // o líder da run acompanha o da party
        var session = plugin.getInfinityTowerManager().getSessionManager().getSession(currentLeader);
        if (session != null && session.isPartyRun() && session.isPlayerInThisSession(target.getUniqueId())) {
            session.setPartyRun(true, target.getUniqueId());
        }

        broadcastParty(party, "party_leadership_transferred", Map.of("player", target.getName()));
    }

    // =========================
    // CLEAR / HELPERS
    // =========================

    public void clear() {
        for (Invite inv : new ArrayList<>(invites.values())) {
            try { Bukkit.getScheduler().cancelTask(inv.taskId); } catch (Throwable ignored) {}
        }
        invites.clear();
        partyByPlayer.clear();
    }

    private void clearInvite(UUID targetId) {
        if (targetId == null) return;
        Invite inv = invites.remove(targetId);
        if (inv != null) {
            try { Bukkit.getScheduler().cancelTask(inv.taskId); } catch (Throwable ignored) {}
        }
    }

    private void broadcastParty(Party party, String key) {
        broadcastParty(party, key, Map.of());
    }

    private void broadcastParty(Party party, String key, Map<String, String> placeholders) {
        if (party == null) return;
        String colored = fullMsg(key, placeholders);

        for (UUID id : new ArrayList<>(party.getMembers())) {
            Player p = Bukkit.getPlayer(id);
            if (p != null && p.isOnline()) p.sendMessage(colored);
        }
    }

    // =========================
    // LANG: party.<key>
    // =========================

    private String msg(String key) {
        return msg(key, Map.of());
    }

    private String msg(String key, Map<String, String> placeholders) {
        return TextUtil.color(rawMsg(key, placeholders));
    }

    // ✅ mensagem completa de chat (não usar pra fragmento de componente, tipo
    // botão/hover) - coloca o ícone (mesma cor da mensagem) na frente.
    private String fullMsg(String key) {
        return fullMsg(key, Map.of());
    }

    private String fullMsg(String key, Map<String, String> placeholders) {
        return TextUtil.color(TextUtil.withIcon(rawMsg(key, placeholders)));
    }

    private String rawMsg(String key, Map<String, String> placeholders) {
        String path = "party." + key;

        String raw = plugin.getLang().getString(path, "&c(lang) " + path + " não encontrado");
        if (raw == null) raw = "&c(lang) " + path + " não encontrado";

        for (var e : placeholders.entrySet()) {
            raw = raw.replace("{" + e.getKey() + "}", e.getValue() == null ? "" : e.getValue());
        }
        return raw;
    }
}