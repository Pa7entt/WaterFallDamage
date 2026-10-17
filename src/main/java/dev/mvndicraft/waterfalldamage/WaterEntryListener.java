package dev.mvndicraft.waterfalldamage;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.entity.Player;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.potion.PotionEffectType;

/**
 * Detects "long fall ends in water" and applies realistic fall damage.
 *
 * <h2>Why custom tracking instead of {@code player.getFallDistance()}?</h2>
 * The server zeroes a player's fall distance the moment their feet touch
 * water (that is exactly how vanilla negates water fall damage), and no
 * {@code EntityDamageEvent} with cause FALL is ever fired for a water
 * landing. Reading {@code getFallDistance()} during the water-entry move is
 * therefore a race against the vanilla reset. Instead we track each fall
 * ourselves: while a player is airborne we remember the highest Y they
 * reached (the apex of the fall), and the moment their feet enter a water
 * block we compute {@code apex - entryY} - a deterministic fall distance.
 *
 * <h2>Folia compliance</h2>
 * <ul>
 *   <li>{@code PlayerMoveEvent} is fired by Folia on the region thread that
 *       owns the player; we only touch that player and blocks at the
 *       player's own move coordinates - never cross-region data.</li>
 *   <li>State is a {@link ConcurrentHashMap} because a roaming player's
 *       events arrive from different region threads over time.</li>
 *   <li>The damage itself runs one tick later on the player's
 *       {@code EntityScheduler} (Folia's entity-bound region scheduler), so
 *       vanilla water-entry physics settle first and the player is always
 *       modified by its owning thread.</li>
 *   <li>The splash effects run on the {@code RegionScheduler} bound to the
 *       water block's location - a location-bound region task.</li>
 *   <li>No {@code Bukkit.getScheduler()} / global scheduler anywhere.</li>
 * </ul>
 */
public final class WaterEntryListener implements Listener {

    private final WaterFallDamagePlugin plugin;

    /**
     * Highest Y the player reached since last touching ground or water
     * (the apex of the current fall), keyed by player UUID.
     */
    private final Map<UUID, Double> fallApex = new ConcurrentHashMap<>();

    WaterEntryListener(WaterFallDamagePlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        // Teleports are not falls (PlayerTeleportEvent extends PlayerMoveEvent).
        if (event instanceof PlayerTeleportEvent) {
            fallApex.remove(event.getPlayer().getUniqueId());
            return;
        }
        // Pure look/rotation packets do not move the player between blocks.
        if (!event.hasChangedBlock()) {
            return;
        }

        final Player player = event.getPlayer();
        final UUID id = player.getUniqueId();

        // States in which fall damage never happens - keep the tracker clean.
        if (player.getGameMode() == GameMode.CREATIVE
                || player.getGameMode() == GameMode.SPECTATOR
                || player.isFlying()
                || player.isGliding()
                || player.isInsideVehicle()
                || player.isClimbing()
                || player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) {
            fallApex.remove(id);
            return;
        }

        final Location to = event.getTo();
        if (to == null) {
            return;
        }

        final boolean toWater = isWaterish(to.getBlock());
        final boolean fromWater = isWaterish(event.getFrom().getBlock()) || player.isInWater();

        if (toWater) {
            Double apex = fallApex.remove(id);
            if (!fromWater && apex != null) {
                double fallen = apex - to.getY();
                if (fallen >= plugin.getFallThreshold()) {
                    applyWaterImpact(player, to.clone(), fallen);
                }
            }
            return; // swimming/moving inside water - nothing left to track
        }

        if (fromWater || isGrounded(to)) {
            // Was already in water, or this fall ended on solid ground:
            // the next fall starts fresh from here.
            fallApex.remove(id);
            return;
        }

        // Airborne: remember the highest point of this fall so far.
        fallApex.merge(id, to.getY(), Math::max);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        fallApex.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent event) {
        fallApex.remove(event.getPlayer().getUniqueId());
    }

    /**
     * Applies impact damage for a fall of {@code fallen} blocks that ended at
     * {@code waterEntry}. On Folia an entity may only be modified by the
     * thread that owns its region, so the damage runs one tick later on the
     * player's entity scheduler, and the splash effects run on the region
     * scheduler bound to the water block's location.
     */
    private void applyWaterImpact(Player player, Location waterEntry, double fallen) {
        final double damage = plugin.computeDamage(fallen);
        if (damage <= 0.0) {
            return;
        }

        // Folia: entity-bound region task, 1 tick after entry, so vanilla
        // water physics settle before we act on the player.
        player.getScheduler().runDelayed(plugin, task -> {
            if (!player.isOnline() || player.isDead() || !player.isInWater()) {
                return; // logged off, died, or bounced out in the meantime
            }
            player.setFallDistance(0.0f);
            // A FALL DamageSource keeps full vanilla semantics: Feather Falling,
            // Protection and Resistance reduce it, totems can save the player,
            // and other plugins can see/cancel the EntityDamageEvent.
            player.damage(damage, DamageSource.builder(DamageType.FALL).build());
        }, null, 1L);

        if (plugin.isImpactEffects()) {
            // Folia: location-bound region task for the splash at the exact
            // point of water entry.
            Bukkit.getRegionScheduler().run(plugin, waterEntry, task -> {
                World world = waterEntry.getWorld();
                if (world == null) {
                    return;
                }
                world.spawnParticle(Particle.SPLASH,
                        waterEntry.clone().add(0.0, 0.15, 0.0), 40, 0.3, 0.15, 0.3, 0.15);
                world.playSound(waterEntry, Sound.ENTITY_PLAYER_SPLASH, 1.0f, 1.0f);
            });
        }

        if (plugin.isDebug()) {
            plugin.getLogger().info(player.getName() + " hit water after "
                    + String.format(Locale.ROOT, "%.1f", fallen) + " blocks -> " + damage + " damage");
        }
    }

    /**
     * True when the destination position is supported by a solid block, i.e.
     * the fall ended on solid ground. Uses server-side block data only -
     * {@code Player.isOnGround()} is client-controlled (spoofable) and
     * deprecated on Paper 1.21+.
     */
    private static boolean isGrounded(Location to) {
        return to.getBlock().getRelative(BlockFace.DOWN).getType().isSolid();
    }

    /**
     * Water-like blocks whose surface counts as "entering water".
     * Kelp, seagrass and bubble columns are waterlogged/suspended fluids -
     * vanilla treats contact with them as water contact, so we do too.
     */
    private static boolean isWaterish(Block block) {
        Material type = block.getType();
        return type == Material.WATER
                || type == Material.BUBBLE_COLUMN
                || type == Material.KELP
                || type == Material.KELP_PLANT
                || type == Material.SEAGRASS
                || type == Material.TALL_SEAGRASS;
    }
}
