package com.example.totem;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Vex;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityTargetEvent;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;

/** Two vexes that fight for the holder after a pop: invulnerable for 3 seconds, gone after 10. */
public final class PopVexes implements Listener {
    public static final int COUNT = 2;
    public static final int LIFETIME_TICKS = 200;        // 10 seconds
    public static final int INVULNERABLE_TICKS = 60;     // 3 seconds
    public static final double TARGET_RANGE = 40.0;
    public static final int RETARGET_EVERY_TICKS = 5;

    private final JavaPlugin plugin;
    private final NamespacedKey ownerKey;

    public PopVexes(JavaPlugin plugin) {
        this.plugin = plugin;
        this.ownerKey = new NamespacedKey(plugin, "pop_vex_owner");
    }

    public void spawn(Player holder) {
        World world = holder.getWorld();
        Location base = holder.getLocation().add(0.0, 2.0, 0.0);
        List<Vex> vexes = new ArrayList<>();
        for (int i = 0; i < COUNT; i++) {
            double side = i % 2 == 0 ? -1.5 : 1.5;
            Location at = base.clone().add(side, 0.0, 0.0);
            Vex vex = world.spawn(at, Vex.class, v -> {
                v.setInvulnerable(true);
                v.setPersistent(false);
                v.setCanPickupItems(false);
                v.getPersistentDataContainer().set(ownerKey, PersistentDataType.STRING, holder.getUniqueId().toString());
                EntityEquipment equipment = v.getEquipment();
                if (equipment != null) {
                    equipment.setItemInMainHand(new ItemStack(Material.IRON_SWORD));
                    equipment.setItemInMainHandDropChance(0.0f);
                }
            });
            vexes.add(vex);
        }
        new BukkitRunnable() {
            private int ticks;

            @Override
            public void run() {
                if (ticks >= LIFETIME_TICKS) {
                    for (Vex vex : vexes) {
                        if (vex.isValid()) {
                            vex.remove();
                        }
                    }
                    cancel();
                    return;
                }
                for (Vex vex : vexes) {
                    if (!vex.isValid()) {
                        continue;
                    }
                    if (ticks >= INVULNERABLE_TICKS && vex.isInvulnerable()) {
                        vex.setInvulnerable(false);
                    }
                    vex.setTarget(nearestTarget(holder, vex));
                }
                ticks += RETARGET_EVERY_TICKS;
            }
        }.runTaskTimer(plugin, 0L, RETARGET_EVERY_TICKS);
    }

    private Player nearestTarget(Player holder, Vex vex) {
        Player best = null;
        double bestDistance = TARGET_RANGE * TARGET_RANGE;
        Location at = vex.getLocation();
        for (Player player : vex.getWorld().getPlayers()) {
            if (player.getUniqueId().equals(holder.getUniqueId()) || player.isDead()) {
                continue;
            }
            GameMode mode = player.getGameMode();
            if (mode != GameMode.SURVIVAL && mode != GameMode.ADVENTURE) {
                continue;
            }
            double distance = player.getLocation().distanceSquared(at);
            if (distance < bestDistance) {
                best = player;
                bestDistance = distance;
            }
        }
        return best;
    }

    @EventHandler(ignoreCancelled = true)
    public void onTarget(EntityTargetEvent event) {
        String owner = ownerOf(event.getEntity());
        Entity target = event.getTarget();
        if (owner != null && target != null && target.getUniqueId().toString().equals(owner)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        String owner = ownerOf(event.getDamager());
        if (owner != null && event.getEntity().getUniqueId().toString().equals(owner)) {
            event.setCancelled(true);
        }
    }

    @EventHandler
    public void onDeath(EntityDeathEvent event) {
        if (ownerOf(event.getEntity()) != null) {
            event.getDrops().clear();
            event.setDroppedExp(0);
        }
    }

    private String ownerOf(Entity entity) {
        return entity.getPersistentDataContainer().get(ownerKey, PersistentDataType.STRING);
    }
}
