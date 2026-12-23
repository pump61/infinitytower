package com.eternity.infinitytower.key;

import com.eternity.infinitytower.InfinityTower;
import org.bukkit.Material;
import org.bukkit.block.Container;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.*;

/**
 * Bloqueia/limita itens no inventário do jogador antes de entrar numa
 * dungeon (evita abuso de packs de maçãs douradas encantadas, elytra,
 * chorus fruit, pérola do end, etc.). Configurado globalmente em
 * config.yml, não por dungeon.
 */
public final class ItemRestrictionManager {

    private final InfinityTower plugin;

    public ItemRestrictionManager(InfinityTower plugin) {
        this.plugin = plugin;
    }

    public boolean isEnabled() {
        return plugin.getConfig().getBoolean("dungeon.item_restrictions.enabled", false);
    }

    /**
     * Retorna null se o inventário está ok, ou a primeira violação
     * encontrada (bloqueado ou acima do limite permitido).
     */
    public Violation check(Player player) {
        if (!isEnabled()) return null;

        ConfigurationSection sec = plugin.getConfig().getConfigurationSection("dungeon.item_restrictions");
        if (sec == null) return null;

        Set<Material> blocked = new HashSet<>();
        for (String name : sec.getStringList("blocked")) {
            Material mat = parse(name);
            if (mat != null) blocked.add(mat);
        }

        Map<Material, Integer> limits = new EnumMap<>(Material.class);
        ConfigurationSection limitsSec = sec.getConfigurationSection("limits");
        if (limitsSec != null) {
            for (String key : limitsSec.getKeys(false)) {
                Material mat = parse(key);
                if (mat != null) limits.put(mat, limitsSec.getInt(key));
            }
        }

        if (blocked.isEmpty() && limits.isEmpty()) return null;

        Map<Material, Integer> counts = new EnumMap<>(Material.class);
        for (ItemStack item : allItems(player)) {
            if (item == null || item.getType().isAir()) continue;
            Material type = item.getType();

            if (blocked.contains(type)) {
                return new Violation(Violation.Kind.BLOCKED, type, item.getAmount(), 0);
            }
            if (limits.containsKey(type)) {
                counts.merge(type, item.getAmount(), Integer::sum);
            }
        }

        for (Map.Entry<Material, Integer> entry : limits.entrySet()) {
            int have = counts.getOrDefault(entry.getKey(), 0);
            if (have > entry.getValue()) {
                return new Violation(Violation.Kind.LIMIT_EXCEEDED, entry.getKey(), have, entry.getValue());
            }
        }

        return null;
    }

    /** Inventário inteiro (getContents() já inclui armadura e mão secundária) + o que está dentro de shulker/bundle. */
    private List<ItemStack> allItems(Player player) {
        List<ItemStack> items = new ArrayList<>();
        collect(player.getInventory().getContents(), items, 0);
        return items;
    }

    private void collect(ItemStack[] contents, List<ItemStack> out, int depth) {
        for (ItemStack item : contents) {
            if (item == null || item.getType().isAir()) continue;
            out.add(item);
            if (depth >= 4 || !item.hasItemMeta()) continue;

            ItemMeta meta = item.getItemMeta();
            if (meta instanceof BundleMeta bundle) {
                collect(bundle.getItems().toArray(new ItemStack[0]), out, depth + 1);
            } else if (meta instanceof BlockStateMeta bsm && bsm.hasBlockState()
                    && bsm.getBlockState() instanceof Container container) {
                collect(container.getInventory().getContents(), out, depth + 1);
            }
        }
    }

    private Material parse(String name) {
        try {
            return Material.valueOf(name.trim().toUpperCase(Locale.ROOT));
        } catch (Exception e) {
            plugin.getLogger().warning("[ItemRestrictions] Material inválido no config: " + name);
            return null;
        }
    }

    public static String friendlyName(Material material) {
        String[] parts = material.name().toLowerCase(Locale.ROOT).split("_");
        StringBuilder out = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) continue;
            if (out.length() > 0) out.append(' ');
            out.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
        }
        return out.toString();
    }

    public static final class Violation {
        public enum Kind { BLOCKED, LIMIT_EXCEEDED }

        public final Kind kind;
        public final Material material;
        public final int have;
        public final int max;

        public Violation(Kind kind, Material material, int have, int max) {
            this.kind = kind;
            this.material = material;
            this.have = have;
            this.max = max;
        }
    }
}
