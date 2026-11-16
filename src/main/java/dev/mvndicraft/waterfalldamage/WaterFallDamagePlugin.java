package dev.mvndicraft.waterfalldamage;

import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * WaterFallDamage - realistic fall damage when a long fall ends in something
 * that would normally save you.
 *
 * <p>Vanilla Minecraft lets water, cobwebs, scaffolding, hay bales, honey
 * blocks, slime blocks, powder snow and sweet berry bushes negate fall
 * distance, so no {@code EntityDamageEvent} with cause FALL ever fires for
 * such a landing. This plugin therefore tracks every player's fall itself (see
 * {@link WaterEntryListener}) and applies damage the moment a long fall ends
 * on one of those surfaces - water is simply one entry in the configured
 * list.</p>
 *
 * <p>Folia-safe by design: all detection happens inside {@code PlayerMoveEvent}
 * (fired on the region thread that owns the player) and all follow-up work is
 * scheduled with Folia's {@code EntityScheduler} / {@code RegionScheduler}.
 * No Bukkit global scheduler is used anywhere.</p>
 */
public final class WaterFallDamagePlugin extends JavaPlugin {

    /** Damage formulas available once the fall threshold is met. */
    public enum DamageFormula {
        /** Standard vanilla ground-landing rules: ceil(fallDistance - 3.0). */
        VANILLA,
        /** Only the distance beyond the configured threshold counts (min 1): ceil(fallDistance - threshold). */
        EXCESS
    }

    /** Surfaces whose contact negates fall damage in vanilla; used when the config has no list. */
    private static final List<String> DEFAULT_NEGATING_BLOCKS = List.of(
            "WATER",
            "BUBBLE_COLUMN",
            "KELP",
            "KELP_PLANT",
            "SEAGRASS",
            "TALL_SEAGRASS",
            "COBWEB",
            "SCAFFOLDING",
            "HAY_BLOCK",
            "HONEY_BLOCK",
            "SLIME_BLOCK",
            "POWDER_SNOW",
            "SWEET_BERRY_BUSH");

    // Written on enable/reload (one thread), read from many region threads on
    // Folia - volatile so a reload is visible to every region immediately.
    private volatile double fallThreshold;
    private volatile DamageFormula formula;
    private volatile double maxDamage;
    private volatile boolean impactEffects;
    private volatile boolean debug;
    private volatile boolean riderDamage;
    private volatile Set<Material> negatingBlocks = EnumSet.noneOf(Material.class);

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        getServer().getPluginManager().registerEvents(new WaterEntryListener(this), this);
        getLogger().info("WaterFallDamage enabled: threshold=" + fallThreshold
                + " blocks, formula=" + formula
                + ", maxDamage=" + (maxDamage > 0.0 ? maxDamage : "uncapped")
                + ", surfaces=" + negatingBlocks.size()
                + ", riderDamage=" + riderDamage
                + " (Folia region-thread safe)");
    }

    /** (Re)loads settings from config.yml. Cheap and thread-safe enough to call from the reload command. */
    public void loadSettings() {
        FileConfiguration cfg = getConfig();

        fallThreshold = Math.max(0.0, Math.min(1024.0, cfg.getDouble("fall-threshold", 15.0)));

        String rawFormula = cfg.getString("damage-formula", "VANILLA");
        try {
            formula = DamageFormula.valueOf(rawFormula.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ex) {
            formula = DamageFormula.VANILLA;
            getLogger().warning("Unknown damage-formula '" + rawFormula + "', falling back to VANILLA");
        }

        maxDamage = Math.max(0.0, cfg.getDouble("max-damage", 0.0));
        impactEffects = cfg.getBoolean("impact-effects", true);
        debug = cfg.getBoolean("debug", false);
        riderDamage = cfg.getBoolean("rider-damage", true);

        negatingBlocks = parseNegatingBlocks(cfg);
    }

    private Set<Material> parseNegatingBlocks(FileConfiguration cfg) {
        Set<Material> blocks = EnumSet.noneOf(Material.class);

        List<String> configured = cfg.isSet("negating-blocks")
                ? cfg.getStringList("negating-blocks")
                : DEFAULT_NEGATING_BLOCKS;
        if (!cfg.isSet("negating-blocks")) {
            getLogger().info("No 'negating-blocks' in config.yml, using the built-in default surface list");
        }

        for (String raw : configured) {
            Material material = Material.matchMaterial(raw.trim());
            if (material == null) {
                getLogger().warning("Unknown material '" + raw + "' in negating-blocks, ignoring it");
                continue;
            }
            blocks.add(material);
        }
        return blocks;
    }

    /**
     * Damage dealt for entering a fall-negating surface after falling
     * {@code fallen} blocks. Returns 0 when no damage should be applied.
     */
    public double computeDamage(double fallen) {
        double damage;
        switch (formula) {
            case EXCESS -> damage = Math.max(1.0, Math.ceil(fallen - fallThreshold));
            default -> damage = Math.ceil(fallen - 3.0); // VANILLA rules
        }
        if (maxDamage > 0.0) {
            damage = Math.min(damage, maxDamage);
        }
        return Math.max(0.0, damage);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 1 && "reload".equalsIgnoreCase(args[0])) {
            reloadConfig();
            loadSettings();
            sender.sendMessage("§6[WaterFallDamage] §7Configuration reloaded: threshold="
                    + fallThreshold + ", formula=" + formula
                    + ", maxDamage=" + (maxDamage > 0.0 ? maxDamage : "uncapped")
                    + ", surfaces=" + negatingBlocks.size()
                    + ", riderDamage=" + riderDamage);
        } else {
            sender.sendMessage("§6[WaterFallDamage] §7Usage: /" + label + " reload");
        }
        return true;
    }

    public double getFallThreshold() {
        return fallThreshold;
    }

    /** True when the block is one of the configured fall-negating surfaces. */
    public boolean isNegatingBlock(Material material) {
        return negatingBlocks.contains(material);
    }

    public boolean isRiderDamage() {
        return riderDamage;
    }

    public boolean isImpactEffects() {
        return impactEffects;
    }

    public boolean isDebug() {
        return debug;
    }
}
