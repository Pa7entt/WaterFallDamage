# WaterFallDamage

Lightweight **Paper/Folia plugin (Minecraft 1.21.1)** that applies realistic fall
damage when players land in **water** after a long fall.

Vanilla Minecraft lets water fully negate fall distance - dropping 100 blocks
into an ocean costs you nothing. WaterFallDamage changes exactly that, with one
simple rule:

> Fall **15 blocks or more** into water and you take fall damage as if you had
> hit the ground. Falls under 15 blocks are negated by the water exactly like
> vanilla.

Works on **Paper, Purpur and Folia** (built against `paper-api 1.21.1`,
`folia-supported: true`).

---

## Why it needs custom fall tracking

Vanilla never fires an `EntityDamageEvent` (cause `FALL`) for a water landing,
because the server zeroes the player's `fallDistance` the instant their feet
touch water - that *is* the vanilla negation. Listening for the damage event or
reading `player.getFallDistance()` at the moment of entry is a race against
that reset.

So the plugin tracks every fall itself, inside `PlayerMoveEvent`:

1. While a player is airborne, it remembers the **highest Y reached** (the apex
   of the fall).
2. The moment the feet enter a water block, it computes
   `fallen = apex - entryY` - a deterministic fall distance that vanilla can
   no longer erase.
3. If `fallen >= 15.0`, damage is applied via
   `player.damage(amount, DamageCause.FALL)`.

Because the damage uses `DamageCause.FALL`, everything vanilla keeps working:
**Feather Falling, Protection and Resistance reduce it, totems can save the
player, and other plugins (WorldGuard, etc.) can see or cancel it.**

## Folia compliance

Folia runs each world region on its own thread; touching entities or blocks
from the wrong thread throws. This plugin follows the rules strictly:

| Concern | Solution |
|---|---|
| Movement detection | `PlayerMoveEvent` is fired by Folia **on the region thread that owns the player**; the handler only touches that player and blocks at its own move coordinates |
| Shared tracker state | `ConcurrentHashMap` (a roaming player's events arrive from different region threads over time) |
| Applying the damage | `player.getScheduler().runDelayed(...)` - Folia's **entity-bound scheduler** (region scheduler family), 1 tick after water entry so vanilla water physics settle first |
| Splash particles + sound | `Bukkit.getRegionScheduler().run(plugin, location, ...)` - Folia's **location-bound region scheduler** at the water block |
| Global schedulers | **None used anywhere** - no `Bukkit.getScheduler()`, no `BukkitRunnable` |

The scheduler calls are Paper APIs, so the same jar also runs fine on regular
Paper/Purpur (they simply execute on the main thread there).

## Behavior details

- **Threshold**: `fall-threshold: 15.0` blocks (inclusive) before damage kicks in.
- **Two damage formulas** (see config):
  - `VANILLA` - `ceil(distance - 3.0)`, the standard vanilla ground formula
    applied to the full fall (20 blocks -> 17 damage).
  - `EXCESS` - only the distance beyond the threshold counts
    (20 blocks -> 5 damage) for a gentler feel.
- Optional hard cap per landing (`max-damage`).
- Ignored states (no damage, tracker reset): Creative/Spectator, flying,
  elytra gliding, riding vehicles, climbing, Slow Falling effect, teleports,
  respawns, quit.
- Kelp, seagrass and bubble columns count as water contact, matching vanilla
  fluid physics.
- Lava is untouched (vanilla lava rules apply).
- Depth of the water does **not** soften the hit - the damage lands at surface
  entry, like hitting water at speed in reality.
- Impact splash particles + sound (toggle: `impact-effects`).

## Install

1. Grab `WaterFallDamage-1.0.0.jar` from [Releases](../../releases) (or build from source below).
2. Drop it into your server's `plugins/` folder.
3. Restart (or use a plugin manager). No other setup needed.
4. Tune `plugins/WaterFallDamage/config.yml` to taste, then
   `/waterfalldamage reload` (alias `/wfd`).

## Build from source

Requires **JDK 21** and **Maven**:

```
mvn package
```

The jar lands in `target/WaterFallDamage-1.0.0.jar`.

## Config reference (`plugins/WaterFallDamage/config.yml`)

```yaml
fall-threshold: 15.0      # blocks before water deals damage (inclusive)
damage-formula: VANILLA   # VANILLA = ceil(distance - 3.0) | EXCESS = ceil(distance - threshold)
max-damage: 0.0           # cap per landing, 0 = uncapped
impact-effects: true      # splash particles + sound at water entry
debug: false              # console log of every impact
```

## Command & permission

| Command | Permission | Default | Effect |
|---|---|---|---|
| `/waterfalldamage reload` (`/wfd reload`) | `waterfalldamage.reload` | op | Reload `config.yml` |

## Notes & known trade-offs

- The threshold comparison is inclusive (`>= 15.0`), matching the spec.
- The apex is captured from move packets, so the measured distance can differ
  from vanilla's internal counter by well under one block in edge cases
  (e.g. walking off a ledge). Irlevant at a 15-block threshold.
- Waterfalls mid-fall: clipping any water (including a waterfall on the way
  down) counts as water entry - falling 30 blocks through a waterfall's edge
  will hurt at first contact. This is intentional and realistic.
- Plugin is intentionally tiny: 2 classes, ~0 dependencies, no database.
