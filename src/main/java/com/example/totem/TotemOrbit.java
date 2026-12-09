package com.example.totem;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.entity.Display;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

/** The ring of glowing totems that circles the holder for 10 seconds after a pop. */
public final class TotemOrbit {
    public static final int COUNT = 9;
    public static final double RADIUS = 6.0;
    public static final double HEIGHT = 1.3;
    public static final double DEGREES_PER_TICK = 10.0;
    public static final int DURATION_TICKS = 200;
    public static final List<Color> COLORS = List.of(
            Color.fromRGB(255, 50, 50), Color.fromRGB(255, 150, 30), Color.fromRGB(255, 235, 60),
            Color.fromRGB(150, 255, 50), Color.fromRGB(40, 220, 100), Color.fromRGB(50, 230, 235),
            Color.fromRGB(60, 110, 255), Color.fromRGB(165, 70, 255), Color.fromRGB(255, 90, 200));

    private final JavaPlugin plugin;
    private final ArrayList<Orbit> active = new ArrayList<>();

    public TotemOrbit(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    public void start(Player holder) {
        Orbit orbit = new Orbit(holder);
        active.add(orbit);
        orbit.task = plugin.getServer().getScheduler().runTaskTimer(plugin, orbit, 1L, 1L);
    }

    public void shutdown() {
        for (Orbit orbit : new ArrayList<>(active)) {
            orbit.finish();
        }
    }

    private final class Orbit implements Runnable {
        private final Player holder;
        private BukkitTask task;
        private final ArrayList<ItemDisplay> totems = new ArrayList<>();
        private int ticks;
        private boolean finished;

        Orbit(Player holder) {
            this.holder = holder;
            World world = holder.getWorld();
            for (int i = 0; i < COUNT; i++) {
                ItemDisplay totem = world.spawn(spot(i), ItemDisplay.class);
                totem.setItemStack(new ItemStack(Material.TOTEM_OF_UNDYING));
                totem.setGlowing(true);
                totem.setGlowColorOverride(COLORS.get(i % COLORS.size()));
                totem.setBillboard(Display.Billboard.CENTER);
                totem.setTeleportDuration(2);
                totem.setPersistent(false);
                totems.add(totem);
            }
        }

        @Override
        public void run() {
            if (finished) {
                return;
            }
            if (!holder.isOnline() || holder.isDead() || ticks >= DURATION_TICKS) {
                finish();
                return;
            }
            ticks++;
            for (int i = 0; i < totems.size(); i++) {
                if (totems.get(i).isValid()) {
                    totems.get(i).teleport(spot(i));
                }
            }
        }

        void finish() {
            finished = true;
            if (task != null) {
                task.cancel();
            }
            for (ItemDisplay totem : totems) {
                if (totem.isValid()) {
                    totem.remove();
                }
            }
            active.remove(this);
        }

        private Location spot(int i) {
            Location centre = holder.getLocation();
            double angle = Math.toRadians(ticks * DEGREES_PER_TICK + i * 40.0);
            return new Location(holder.getWorld(),
                    centre.getX() + Math.sin(angle) * RADIUS,
                    centre.getY() + HEIGHT,
                    centre.getZ() - Math.cos(angle) * RADIUS,
                    0.0f, 0.0f);
        }
    }
}
