package dev.mvndicraft.waterfalldamage;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.potion.PotionEffectType;

/**
 * Detects "long fall ends in something that would have saved you" and applies
 * realistic fall damage.
 *
 * <p>Vanilla negates fall damage for a set of landing surfaces: water, cobwebs,
 * scaffolding, hay bales, honey blocks, slime blocks, powder snow and sweet
 * berry bushes. The server zeroes a player's fall distance the moment they
 * touch one of them, and no {@code EntityDamageEvent} with cause FALL is ever
 * fired. Reading {@code getFallDistance()} during the landing move is
 * therefore a race against the vanilla reset.</p>
 *
 * <p>Instead we track each fall ourselves: while a player is airborne we
 * remember the highest Y they reached (the apex of the fall), and the moment
 * they touch a fall-negating surface we compute {@code apex - contactY} - a
 * deterministic fall distance. Falls of at least the configured threshold then
 * hurt exactly like a ground impact.</p>
 *
 * <h2>Riding an entity</h2>
 * Vanilla gives a fall to the mount, not the rider: a boat breaks and a horse
 * takes damage while the player walks away unhurt. The apex is therefore also
 * tracked while riding, and when the mount takes FALL damage the rider is
 * charged too (config: {@code rider-damage}).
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
 *       vanilla landing physics settle first and the player is always
 *       modified by its owning thread.</li>
 *   <li>The impact effects run on the {@code RegionScheduler} bound to the
 *       contact location - a location-bound region task.</li>
 *   <li>Rider damage is applied from the mount's own FALL damage event, which
 *       Folia fires on the region thread that owns the mount; a passenger
 *       always shares its vehicle's region.</li>
 *   <li>No {@code Bukkit.getScheduler()} / global scheduler anywhere.</li>
 * </ul>
 */
public final class WaterEntryListener implements Listener {

    /**
     * Surfaces whose contact reads as a water impact (splash particles +
     * splash sound instead of block debris).
     */
    private static final Set<Material> WATER_SURFACES = Set.of(
            Material.WATER,
            Material.BUBBLE_COLUMN,
            Material.KELP,
            Material.KELP_PLANT,
            Material.SEAGRASS,
            Material.TALL_SEAGRASS);

    private final WaterFallDamagePlugin plugin;

    /**
     * Highest Y the player reached since last touching a fall-negating surface
     * or solid ground (the apex of the current fall), keyed by player UUID.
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
                || player.isClimbing()
                || player.hasPotionEffect(PotionEffectType.SLOW_FALLING)) {
            fallApex.remove(id);
            return;
        }

        final Location to = event.getTo();
        if (to == null) {
            return;
        }

        // Riding: vanilla charges the mount, not the rider, so keep tracking
        // the apex and let onMountFallDamage bill the rider on landing.
        if (player.isInsideVehicle()) {
            final Entity mount = player.getVehicle();
            final Location mountLocation = mount == null ? null : mount.getLocation();
            if (mountLocation == null
                    || isGrounded(mountLocation)
                    || softSurfaceAt(mountLocation) != null) {
                // The mount is supported (riding along the ground, floating on
                // water): the next fall starts fresh from here, otherwise
                // riding up a hill would accumulate height as "fall distance".
                fallApex.remove(id);
                return;
            }
            fallApex.merge(id, to.getY(), Math::max);
            return;
        }

        // Landing in/on a surface that would otherwise save the player.
        final Material contact = softSurfaceAt(to);
        if (contact != null) {
            final Double apex = fallApex.remove(id);
            // Touching the same surface continuously (swimming, walking along
            // a row of hay bales) is not a new impact.
            if (apex != null && softSurfaceAt(event.getFrom()) == null && !player.isInWater()) {
                final double fallen = apex - to.getY();
                if (fallen >= plugin.getFallThreshold()) {
                    applyImpact(player, to.clone(), fallen, contact);
                }
            }
            return;
        }

        if (isGrounded(to)) {
            // Fall ended on solid ground: vanilla handles it, the next fall
            // starts fresh from here.
            fallApex.remove(id);
            return;
        }

        // Airborne: remember the highest point of this fall so far.
        fallApex.merge(id, to.getY(), Math::max);
    }

    /**
     * Charges the rider when the entity carrying them lands hard. Vanilla hands
     * the whole fall to the mount (boats break, horses take damage) and leaves
     * the passenger untouched; with {@code rider-damage} enabled the rider is
     * hurt as well, using the fall tracked in {@link #onMove(PlayerMoveEvent)}.
     */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMountFallDamage(EntityDamageEvent event) {
        if (!plugin.isRiderDamage() || event.getCause() != EntityDamageEvent.DamageCause.FALL) {
            return;
        }
        final Entity mount = event.getEntity();
        if (mount instanceof Player) {
            return; // a player's own fall - already handled in onMove
        }
        for (Entity passenger : mount.getPassengers()) {
            if (!(passenger instanceof Player player)) {
                continue;
            }
            final Double apex = fallApex.remove(player.getUniqueId());
            if (apex == null) {
                continue;
            }
            final double fallen = apex - player.getLocation().getY();
            if (fallen < plugin.getFallThreshold()) {
                continue;
            }
            final double damage = plugin.computeDamage(fallen);
            if (damage <= 0.0) {
                continue;
            }
            // The mount's region thread owns the mount, and a passenger always
            // shares its vehicle's region, so the rider may be modified here.
            player.setFallDistance(0.0f);
            player.damage(damage, DamageSource.builder(DamageType.FALL).build());
            if (plugin.isDebug()) {
                plugin.getLogger().info(player.getName() + " fell " + blocks(fallen)
                        + " on " + mount.getType() + " -> " + damage + " damage");
            }
        }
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
     * {@code contact}. On Folia an entity may only be modified by the thread
     * that owns its region, so the damage runs one tick later on the player's
     * entity scheduler, and the impact effects run on the region scheduler
     * bound to the contact location.
     */
    private void applyImpact(Player player, Location contact, double fallen, Material surface) {
        final double damage = plugin.computeDamage(fallen);
        if (damage <= 0.0) {
            return;
        }

        // Folia: entity-bound region task, 1 tick after contact, so vanilla
        // landing physics settle before we act on the player.
        player.getScheduler().runDelayed(plugin, task -> {
            if (!player.isOnline() || player.isDead()) {
                return; // logged off or died in the meantime
            }
            if (!player.isInWater() && softSurfaceAt(player.getLocation()) == null) {
                return; // bounced/fell out of the surface in the meantime
            }
            player.setFallDistance(0.0f);
            // A FALL DamageSource keeps full vanilla semantics: Feather Falling,
            // Protection and Resistance reduce it, totems can save the player,
            // and other plugins can see/cancel the EntityDamageEvent.
            player.damage(damage, DamageSource.builder(DamageType.FALL).build());
        }, null, 1L);

        if (plugin.isImpactEffects()) {
            // Folia: location-bound region task for the effect at the exact
            // point of contact.
            Bukkit.getRegionScheduler().run(plugin, contact, task -> {
                World world = contact.getWorld();
                if (world == null) {
                    return;
                }
                Location effect = contact.clone().add(0.0, 0.15, 0.0);
                if (WATER_SURFACES.contains(surface)) {
                    world.spawnParticle(Particle.SPLASH, effect, 40, 0.3, 0.15, 0.3, 0.15);
                    world.playSound(contact, Sound.ENTITY_PLAYER_SPLASH, 1.0f, 1.0f);
                } else {
                    world.spawnParticle(Particle.BLOCK, effect, 40,
                            0.3, 0.2, 0.3, 0.0, surface.createBlockData());
                    world.playSound(contact, Sound.ENTITY_PLAYER_SMALL_FALL, 1.0f, 0.8f);
                }
            });
        }

        if (plugin.isDebug()) {
            plugin.getLogger().info(player.getName() + " hit " + surface + " after "
                    + blocks(fallen) + " blocks -> " + damage + " damage");
        }
    }

    private static String blocks(double fallen) {
        return String.format(Locale.ROOT, "%.1f", fallen);
    }

    /**
     * The fall-negating block the player is touching at {@code loc}: either the
     * block their feet are inside (water, cobweb, powder snow, ...) or, for
     * surfaces you stand on top of (scaffolding, hay bale, honey block, ...),
     * the block directly underneath. Returns {@code null} when nothing
     * fall-negating is in contact.
     */
    private Material softSurfaceAt(Location loc) {
        Block feet = loc.getBlock();
        if (plugin.isNegatingBlock(feet.getType())) {
            return feet.getType();
        }
        Block below = feet.getRelative(BlockFace.DOWN);
        if (plugin.isNegatingBlock(below.getType())) {
            return below.getType();
        }
        return null;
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
}
