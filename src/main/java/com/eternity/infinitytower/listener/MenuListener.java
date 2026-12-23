package com.eternity.infinitytower.listener;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.key.ItemRestrictionManager;
import com.eternity.infinitytower.menu.MenuManager;
import com.eternity.infinitytower.party.Party;
import com.eternity.infinitytower.tower.session.DungeonSession;
import com.eternity.infinitytower.util.TextUtil;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class MenuListener implements Listener {

    private final InfinityTower plugin;

    public MenuListener(InfinityTower plugin) {
        this.plugin = plugin;
    }

    /** Sem isso dava pra arrastar um item pra um espaço vazio do menu e perder ele ao fechar. */
    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (plugin.getMenuManager().isTowerMenu(event.getInventory())) event.setCancelled(true);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {

        if (!(event.getWhoClicked() instanceof Player player)) return;

        // Só nosso menu
        if (!plugin.getMenuManager().isTowerMenu(event.getInventory())) return;

        event.setCancelled(true);

        MenuManager.TowerMenuHolder holder = plugin.getMenuManager().getHolder(event.getInventory());
        if (holder == null) return;

        int slot = event.getRawSlot();
        if (slot < 0 || slot >= event.getInventory().getSize()) return;

        // Botão sair
        if (holder.isLeaveSlot(slot)) {
            player.closeInventory();
            plugin.getInfinityTowerManager().leave(player);
            return;
        }

        String dungeonId = holder.getDungeonIdAt(slot);
        if (dungeonId == null) return;

        FileConfiguration dungeon = plugin.getDungeonRegistry().getDungeon(dungeonId);
        if (dungeon == null) {
            player.sendMessage(apply(
                    lang("messages.dungeon_not_found", "&cDungeon não encontrada: &f{dungeon}"),
                    Map.of("{dungeon}", dungeonId)
            ));
            player.closeInventory();
            return;
        }

        String mode = dungeon.getString("mode", "SOLO").toUpperCase(Locale.ROOT);

        // Se já está em sessão, não deixa
        if (plugin.getInfinityTowerManager().getSessionManager().isInSession(player)) {
            player.sendMessage(lang("messages.already_in_dungeon", "&cVocê já está em uma dungeon."));
            player.closeInventory();
            return;
        }

        Party party = plugin.getPartyManager().getParty(player.getUniqueId());
        boolean hasParty = (party != null && party.size() > 1);

        // =========================
        // MENU BOSS ARENA
        // =========================
        // o MenuManager já só mostra, dentro do menu boss, a variante PARTY se
        // o player tiver party de verdade e a variante SOLO caso contrário -
        // então aqui é só rotear pro fluxo certo de acordo com o "mode" real
        // dessa entrada específica, igual os menus solo/party já fazem.
        if (holder.getType() == MenuManager.MenuType.BOSS) {

            if (mode.equals("PARTY") && hasParty) {

                if (!party.isLeader(player.getUniqueId())) {
                    player.sendMessage(lang("messages.party_only_leader_start_menu",
                            "&cApenas o líder da party pode iniciar pelo menu."));
                    player.closeInventory();
                    return;
                }

                if (!checkAccessOnly(player, dungeonId)) {
                    player.closeInventory();
                    return;
                }

                if (!checkPartyMembersItems(player, party) || !checkPartyMembersFree(player, party, dungeonId)) {
                    player.closeInventory();
                    return;
                }

                player.closeInventory();
                enter(player, party, dungeonId);
                return;
            }

            // sem party (ou dungeon marcada como SOLO): entra sozinho
            player.closeInventory();
            if (checkAccessOnly(player, dungeonId)) enter(player, null, dungeonId);
            return;
        }

        // =========================
        // MENU SOLO
        // =========================
        if (holder.getType() == MenuManager.MenuType.SOLO) {

            // party só é bloqueada de dungeons SOLO se allow_solo_in_party=false (padrão: true, permite)
            if (hasParty && !dungeon.getBoolean("allow_solo_in_party", true)) {
                player.sendMessage(lang("messages.solo_requires_no_party",
                        "&cVocê está em uma party. Saia da party para entrar em torres SOLO."));
                player.closeInventory();
                return;
            }

            // blindagem: menu solo só inicia dungeon SOLO
            if (!mode.equals("SOLO")) {
                player.sendMessage(lang("messages.dungeon_not_solo", "&cEssa dungeon não é SOLO."));
                player.closeInventory();
                return;
            }

            // ACCESS: key + limiter + consume
            player.closeInventory();
            if (checkAccessOnly(player, dungeonId)) enter(player, null, dungeonId);
            return;
        }

        // =========================
        // MENU PARTY
        // =========================

        // menu party só deve abrir dungeon PARTY
        if (!mode.equals("PARTY")) {
            player.sendMessage(lang("messages.dungeon_not_party", "&cEssa dungeon não é PARTY."));
            player.closeInventory();
            return;
        }

        // Se estiver em party:
        // - só líder inicia
        if (hasParty) {

            if (!party.isLeader(player.getUniqueId())) {
                player.sendMessage(lang("messages.party_only_leader_start_menu",
                        "&cApenas o líder da party pode iniciar pelo menu."));
                player.closeInventory();
                return;
            }

            // ACCESS (do líder) - só a checagem, sem consumir chave/cooldown ainda
            if (!checkAccessOnly(player, dungeonId)) {
                player.closeInventory();
                return;
            }

            // ACCESS: item restrictions de TODOS os membros da party (não só o líder)
            if (!checkPartyMembersItems(player, party) || !checkPartyMembersFree(player, party, dungeonId)) {
                player.closeInventory();
                return;
            }

            // só consome chave/cooldown depois de confirmar que TODO MUNDO passou
            player.closeInventory();
            enter(player, party, dungeonId);
            return;
        }

        // ✅ Sem party: entra SOLO numa dungeon PARTY
        player.closeInventory();
        if (checkAccessOnly(player, dungeonId)) enter(player, null, dungeonId);
    }

    /**
     * Único caminho de entrada (solo ou party), depois de todas as checagens que não gastam nada.
     * Ordem importa: arena livre -> limite -> chave -> sessão. A chave só sai quando já dá pra
     * entrar, e volta se a run não começar ou acabar por falha do servidor.
     */
    private void enter(Player player, Party party, String dungeonId) {
        var sessions = plugin.getInfinityTowerManager().getSessionManager();
        var limiter = plugin.getAccessLimiter();
        var keys = plugin.getKeyManager();

        if (!sessions.hasFreeArena(dungeonId)) {
            player.sendMessage(lang("messages.no_free_arena",
                    "&cTodas as arenas dessa dungeon estão em uso. Sua chave não foi gasta, tente de novo em instantes."));
            return;
        }

        boolean keyTaken = keys.requiresKey(dungeonId) && keys.consumeKeyOnEnter(dungeonId);
        if (keyTaken && !keys.consumeOneKey(player, dungeonId)) {
            player.sendMessage(lang("messages.need_key_to_enter",
                    "&cVocê precisa da chave para entrar nessa torre."));
            return;
        }

        List<UUID> entrants = new ArrayList<>();
        if (party == null) entrants.add(player.getUniqueId());
        else for (UUID id : party.getMembers()) if (plugin.getServer().getPlayer(id) != null) entrants.add(id);
        entrants.forEach(id -> limiter.mark(id, dungeonId));

        final UUID payer = player.getUniqueId();
        Runnable refund = () -> {
            entrants.forEach(id -> limiter.unmark(id, dungeonId));
            if (!keyTaken) return;

            Player online = plugin.getServer().getPlayer(payer);
            ItemStack key = keys.buildKeyItem(dungeonId, 1);
            if (online == null || key == null) {
                plugin.getLogger().warning("Chave de " + dungeonId + " não pôde ser devolvida para " + payer);
                return;
            }
            online.getInventory().addItem(key).values()
                    .forEach(left -> online.getWorld().dropItemNaturally(online.getLocation(), left));
            online.sendMessage(lang("messages.key_refunded", "&aA dungeon foi interrompida e sua chave foi devolvida."));
            plugin.getLogger().info("Chave de " + dungeonId + " devolvida para " + online.getName());
        };

        DungeonSession session = null;
        try {
            session = party == null
                    ? plugin.getInfinityTowerManager().startSolo(player, dungeonId)
                    : sessions.createPartySession(party, dungeonId);
        } catch (Throwable t) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Falha ao iniciar " + dungeonId, t);
            session = sessions.getSession(player);
            if (session != null) session.end(DungeonSession.EndReason.ERROR);
        }

        if (session == null || session.isEnded()) {
            refund.run();
            if (party != null) player.sendMessage(lang("messages.party_start_failed",
                    "&cNão foi possível iniciar a dungeon em party."));
            return;
        }
        session.setRefund(refund);
    }

    /** Ninguém da party pode estar em outra run (seria arrancado dela) nem estourar o limite de entradas. */
    private boolean checkPartyMembersFree(Player leader, Party party, String dungeonId) {
        for (UUID id : party.getMembers()) {
            if (id.equals(leader.getUniqueId())) continue;
            Player member = plugin.getServer().getPlayer(id);
            if (member == null) continue;

            if (plugin.getInfinityTowerManager().getSessionManager().isInSession(member)) {
                leader.sendMessage(apply(lang("messages.party_member_in_dungeon",
                        "&c{player} já está em uma dungeon."), Map.of("{player}", member.getName())));
                return false;
            }
            if (plugin.getAccessLimiter().check(id, dungeonId) != null) {
                leader.sendMessage(apply(lang("messages.party_member_limited",
                        "&c{player} ainda não pode entrar nessa torre de novo (espera ou limite diário)."),
                        Map.of("{player}", member.getName())));
                return false;
            }
        }
        return true;
    }

    private boolean checkAccessOnly(Player player, String dungeonId) {
        ItemRestrictionManager.Violation violation = plugin.getItemRestrictionManager().check(player);
        if (violation != null) {
            sendItemViolation(player, violation);
            return false;
        }

        boolean requireKey = plugin.getKeyManager().requiresKey(dungeonId);

        if (requireKey && !plugin.getKeyManager().hasKey(player, dungeonId)) {
            player.sendMessage(lang("messages.need_key_to_enter",
                    "&cVocê precisa da chave para entrar nessa torre."));
            return false;
        }

        String limited = plugin.getAccessLimiter().check(player.getUniqueId(), dungeonId);
        if (limited == null) return true;

        if (limited.startsWith("cooldown:")) {
            player.sendMessage(apply(
                    lang("messages.enter_cooldown", "&cAguarde &f{seconds}s &cpara entrar novamente."),
                    Map.of("{seconds}", limited.substring("cooldown:".length()))));
        } else {
            player.sendMessage(lang("messages.enter_daily_limit", "&cVocê atingiu o limite diário dessa torre."));
        }
        return false;
    }

    /**
     * Checa o item-restriction de TODOS os membros online da party (não só
     * o líder, que já foi checado em checkAccessOnly). Se
     * algum membro estiver com item bloqueado/acima do limite, avisa o
     * líder (quem clicou pra iniciar) com o nome de quem está com problema,
     * avisa o próprio membro também, e bloqueia a entrada de todo mundo.
     */
    private boolean checkPartyMembersItems(Player leader, Party party) {
        for (UUID memberId : party.getMembers()) {
            if (memberId.equals(leader.getUniqueId())) continue;

            Player member = plugin.getServer().getPlayer(memberId);
            if (member == null || !member.isOnline()) continue;

            ItemRestrictionManager.Violation violation = plugin.getItemRestrictionManager().check(member);
            if (violation == null) continue;

            String itemName = ItemRestrictionManager.friendlyName(violation.material);

            if (violation.kind == ItemRestrictionManager.Violation.Kind.BLOCKED) {
                leader.sendMessage(apply(
                        lang("messages.party_member_item_blocked",
                                "&c{player} não pode entrar: está com &f{item} &c(bloqueado nessa dungeon)."),
                        Map.of("{player}", member.getName(), "{item}", itemName)
                ));
            } else {
                leader.sendMessage(apply(
                        lang("messages.party_member_item_limit_exceeded",
                                "&c{player} não pode entrar: tem &f{have}x {item} &c(máximo permitido: &f{max}x&c)."),
                        Map.of(
                                "{player}", member.getName(),
                                "{item}", itemName,
                                "{max}", String.valueOf(violation.max),
                                "{have}", String.valueOf(violation.have)
                        )
                ));
            }

            sendItemViolation(member, violation);
            return false;
        }

        return true;
    }

    private void sendItemViolation(Player player, ItemRestrictionManager.Violation violation) {
        String itemName = ItemRestrictionManager.friendlyName(violation.material);

        if (violation.kind == ItemRestrictionManager.Violation.Kind.BLOCKED) {
            player.sendMessage(apply(
                    lang("messages.item_blocked", "&cVocê não pode entrar com &f{item} &cnessa dungeon."),
                    Map.of("{item}", itemName)
            ));
        } else {
            player.sendMessage(apply(
                    lang("messages.item_limit_exceeded",
                            "&cVocê só pode entrar com até &f{max}x {item} &c(você tem &f{have}x&c)."),
                    Map.of(
                            "{item}", itemName,
                            "{max}", String.valueOf(violation.max),
                            "{have}", String.valueOf(violation.have)
                    )
            ));
        }
    }

    private String lang(String path, String def) {
        return TextUtil.color(TextUtil.withIcon(plugin.getLang().getString(path, def)));
    }

    private String apply(String msg, Map<String, String> vars) {
        if (msg == null) return "";
        String out = msg;
        for (var e : vars.entrySet()) out = out.replace(e.getKey(), e.getValue());
        return TextUtil.color(TextUtil.withIcon(out));
    }
}