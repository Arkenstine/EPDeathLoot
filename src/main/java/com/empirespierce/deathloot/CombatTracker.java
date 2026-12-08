package com.empirespierce.deathloot;

import org.bukkit.damage.DamageSource;
import org.bukkit.entity.AnimalTamer;
import org.bukkit.entity.AreaEffectCloud;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EvokerFangs;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.entity.Tameable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.projectiles.ProjectileSource;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Remembers the last player who hurt each player, so deaths that happen a few
 * seconds after a hit still count as PvP. Vanilla only gives kill credit for 5
 * seconds, which misses things like "fell from a high place while trying to
 * escape X" when the fall comes later, lava escapes, the void, burning, etc.
 */
final class CombatTracker implements Listener {

    private record Hit(UUID attacker, long time) { }

    private final Map<UUID, Hit> lastHit = new HashMap<>();
    private long windowMillis;

    CombatTracker(long windowMillis) {
        this.windowMillis = windowMillis;
    }

    void setWindowMillis(long windowMillis) {
        this.windowMillis = windowMillis;
    }

    /** Only successful (not cancelled) hits count, so Civilian protection etc. is respected. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            return;
        }
        UUID attacker = playerBehind(event.getDamageSource(), event.getDamager());
        if (attacker != null && !attacker.equals(victim.getUniqueId())) {
            lastHit.put(victim.getUniqueId(), new Hit(attacker, System.currentTimeMillis()));
        }
    }

    /** The last player who hurt this player within the combat window, or null. */
    UUID recentAttacker(UUID victim) {
        Hit hit = lastHit.get(victim);
        if (hit == null || System.currentTimeMillis() - hit.time() > windowMillis) {
            return null;
        }
        return hit.attacker();
    }

    void clear(UUID victim) {
        lastHit.remove(victim);
    }

    void prune() {
        long cutoff = System.currentTimeMillis() - windowMillis;
        lastHit.values().removeIf(hit -> hit.time() < cutoff);
    }

    /**
     * Works out which player is ultimately responsible for some damage:
     * the player themselves, the shooter of an arrow/trident/firework,
     * the owner of a tamed wolf, whoever lit the TNT, threw the lingering potion, etc.
     */
    static UUID playerBehind(DamageSource source, Entity directEntity) {
        if (source != null) {
            UUID fromSource = playerBehind(source.getCausingEntity());
            if (fromSource != null) {
                return fromSource;
            }
            fromSource = playerBehind(source.getDirectEntity());
            if (fromSource != null) {
                return fromSource;
            }
        }
        return playerBehind(directEntity);
    }

    private static UUID playerBehind(Entity entity) {
        if (entity == null) {
            return null;
        }
        if (entity instanceof Player player) {
            return player.getUniqueId();
        }
        if (entity instanceof Projectile projectile) {
            return fromProjectileSource(projectile.getShooter());
        }
        if (entity instanceof Tameable tameable && tameable.isTamed()) {
            AnimalTamer owner = tameable.getOwner();
            return owner == null ? null : owner.getUniqueId();
        }
        if (entity instanceof TNTPrimed tnt) {
            return playerBehind(tnt.getSource());
        }
        if (entity instanceof AreaEffectCloud cloud) {
            return fromProjectileSource(cloud.getSource());
        }
        if (entity instanceof EvokerFangs fangs) {
            return playerBehind(fangs.getOwner());
        }
        return null;
    }

    private static UUID fromProjectileSource(ProjectileSource source) {
        return source instanceof Entity entity ? playerBehind(entity) : null;
    }
}
