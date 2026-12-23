package com.eternity.infinitytower.listener;

import com.eternity.infinitytower.InfinityTower;
import com.eternity.infinitytower.key.ItemRestrictionManager;
import com.eternity.infinitytower.menu.MenuManager;
import com.eternity.infinitytower.party.Party;
import com.eternity.infinitytower.util.TextUtil;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

public final class MenuListener implements Listener {

    private final InfinityTower plugin;

    public MenuListener(InfinityTower plugin) {
        this.plugin = plugin;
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

                if (!checkPartyMembersItems(player, party)) {
                    player.closeInventory();
                    return;
                }

                if (!consumeAccess(player, dungeonId)) {
                    player.closeInventory();
                    return;
                }

                player.closeInventory();

                var session = plugin.getInfinityTowerManager()
                        .getSessionManager()
                        .createPartySession(party, dungeonId);

                if (session == null) {
                    player.sendMessage(lang("messages.party_start_failed",
                            "&cNão foi possível iniciar a dungeon em party."));
                }

                return;
            }

            // sem party (ou dungeon marcada como SOLO): entra sozinho
            if (!checkAccessAndConsumeIfNeeded(player, dungeonId)) {
                player.closeInventory();
                return;
            }

            player.closeInventory();
            plugin.getInfinityTowerManager().startSolo(player, dungeonId);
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
            if (!checkAccessAndConsumeIfNeeded(player, dungeonId)) {
                player.closeInventory();
                return;
            }

            player.closeInventory();
            plugin.getInfinityTowerManager().startSolo(player, dungeonId);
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
            if (!checkPartyMembersItems(player, party)) {
                player.closeInventory();
                return;
            }

            // só consome chave/cooldown depois de confirmar que TODO MUNDO passou
            if (!consumeAccess(player, dungeonId)) {
                player.closeInventory();
                return;
            }

            player.closeInventory();

            var session = plugin.getInfinityTowerManager()
                    .getSessionManager()
                    .createPartySession(party, dungeonId);

            if (session == null) {
                player.sendMessage(lang("messages.party_start_failed",
                        "&cNão foi possível iniciar a dungeon em party."));
            }

            return;
        }

        // ✅ Sem party: entra SOLO numa dungeon PARTY
        if (!checkAccessAndConsumeIfNeeded(player, dungeonId)) {
            player.closeInventory();
            return;
        }

        player.closeInventory();
        plugin.getInfinityTowerManager().startSolo(player, dungeonId);
    }

    // ✅ ATENÇÃO: NÃO combinar checkAccessOnly() e consumeAccess() num só passo pra
    // fluxos de PARTY - se o líder passar mas outro membro tiver item bloqueado
    // (ver checkPartyMembersItems), a chave/cooldown já teria sido consumida antes
    // de descobrir isso. Bug real reportado 2026-09-11: líder tentou iniciar,
    // membro da party tinha maçã encantada (bloqueada), a dungeon não iniciou mas
    // a chave do líder já tinha sido consumida por checkAccessAndConsumeIfNeeded()
    // rodar tudo de uma vez só ANTES do checkPartyMembersItems(). Por isso agora
    // esses dois fluxos chamam checkAccessOnly() -> checkPartyMembersItems() ->
    // consumeAccess(), nessa ordem - só a versão SOLO (sem outros membros pra
    // checar) ainda usa o combinado checkAccessAndConsumeIfNeeded().
    private boolean checkAccessAndConsumeIfNeeded(Player player, String dungeonId) {
        return checkAccessOnly(player, dungeonId) && consumeAccess(player, dungeonId);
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

        return true;
    }

    private boolean consumeAccess(Player player, String dungeonId) {
        if (plugin.getAccessLimiter().isEnabled(dungeonId)) {
            String result = plugin.getAccessLimiter().checkAndMark(player.getUniqueId(), dungeonId);
            if (result != null) {
                if (result.startsWith("cooldown:")) {
                    String left = result.substring("cooldown:".length());
                    player.sendMessage(apply(
                            lang("messages.enter_cooldown", "&cAguarde &f{seconds}s &cpara entrar novamente."),
                            Map.of("{seconds}", left)
                    ));
                } else {
                    player.sendMessage(lang("messages.enter_daily_limit",
                            "&cVocê atingiu o limite diário dessa torre."));
                }
                return false;
            }
        }

        boolean requireKey = plugin.getKeyManager().requiresKey(dungeonId);
        if (requireKey && plugin.getKeyManager().consumeKeyOnEnter(dungeonId)) {
            if (!plugin.getKeyManager().consumeOneKey(player, dungeonId)) {
                player.sendMessage(lang("messages.need_key_to_enter",
                        "&cVocê precisa da chave para entrar nessa torre."));
                return false;
            }
        }

        return true;
    }

    /**
     * Checa o item-restriction de TODOS os membros online da party (não só
     * o líder, que já foi checado em checkAccessAndConsumeIfNeeded). Se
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