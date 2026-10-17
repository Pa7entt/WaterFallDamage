package dev.mvndicraft.waterfalldamage;

import java.util.Locale;

import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * WaterFallDamage - realistic fall damage when landing in water.
 *
 * <p>Vanilla Minecraft lets water completely negate fall distance, so no
 * {@code EntityDamageEvent} with cause FALL ever fires for water landings.
 * This plugin therefore tracks every player's fall itself (see
 * {@link WaterEntryListener}) and applies damage the moment a long fall
 * ends in water.</p>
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

    private double fallThreshold;
    private DamageFormula formula;
    private double maxDamage;
    private boolean impactEffects;
    private boolean debug;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadSettings();
        getServer().getPluginManager().registerEvents(new WaterEntryListener(this), this);
        getLogger().info("WaterFallDamage enabled: threshold=" + fallThreshold
                + " blocks, formula=" + formula
                + ", maxDamage=" + (maxDamage > 0.0 ? maxDamage : "uncapped")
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
    }

    /**
     * Damage dealt for entering water after falling {@code fallen} blocks.
     * Returns 0 when no damage should be applied.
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
                    + ", maxDamage=" + (maxDamage > 0.0 ? maxDamage : "uncapped"));
        } else {
            sender.sendMessage("§6[WaterFallDamage] §7Usage: /" + label + " reload");
        }
        return true;
    }

    public double getFallThreshold() {
        return fallThreshold;
    }

    public boolean isImpactEffects() {
        return impactEffects;
    }

    public boolean isDebug() {
        return debug;
    }
}
