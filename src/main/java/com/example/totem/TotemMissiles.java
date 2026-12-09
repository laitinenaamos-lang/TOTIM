package com.example.totem;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Display;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

/**
 * The nine glowing totems that burst out of the holder on a pop.
 *
 * Each one flies straight out (through walls) up to 60 blocks, spins for 2 seconds, then homes back
 * to the holder and disappears on arrival. On the way out it knocks targets back 3 blocks, deals
 * 1 heart of true damage and applies Slowness II for 3 seconds. On the way back it pulls targets
 * 5 blocks toward the holder and deals 1.5 hearts of true damage.
 *
 * Within one volley a target can only be hit once per direction, so standing next to the holder
 * does not let all nine totems hit at once.
 */
public final class TotemMissiles {
    public static final int COUNT = 9;
    public static final double HEIGHT = 1.3;
    public static final double SPEED = 1.5;                 // blocks per tick
    public static final double MAX_DISTANCE = 60.0;
    public static final int SPIN_TICKS = 40;                // 2 seconds
    public static final double SPIN_DEGREES_PER_TICK = 36.0;
    public static final double HIT_RADIUS = 1.2;
    public static final double ARRIVE_DISTANCE = 1.0;
    public static final int MAX_RETURN_TICKS = 400;         // safety net

    public static final double OUT_DAMAGE = 2.0;            // 1 heart, true
    public static final double OUT_KNOCKBACK = 3.0;
    public static final int SLOW_TICKS = 60;                // 3 seconds
    public static final int SLOW_AMPLIFIER = 1;             // Slowness II

    public static final double BACK_DAMAGE = 3.0;           // 1.5 hearts, true
    public static final double PULL = 5.0;

    public static final List<Color> COLORS = List.of(
            Color.fromRGB(255, 50, 50), Color.fromRGB(255, 150, 30), Color.fromRGB(255, 235, 60),
            Color.fromRGB(150, 255, 50), Color.fromRGB(40, 220, 100), Color.fromRGB(50, 230, 235),
            Color.fromRGB(60, 110, 255), Color.fromRGB(165, 70, 255), Color.fromRGB(255, 90, 200));

    private enum Phase { OUT, SPIN, BACK }

    private final JavaPlugin plugin;
    private final NamespacedKey vindicatorKey;
    private final NamespacedKey creeperKey;
    private final ArrayList<Volley> active = new ArrayList<>();

    public TotemMissiles(JavaPlugin plugin) {
        this.plugin = plugin;
        this.vindicatorKey = new NamespacedKey(plugin, "vindicator_owner");
        this.creeperKey = new NamespacedKey(plugin, "popblast_creeper");
    }

    public void start(Player holder) {
        Volley volley = new Volley(holder);
        active.add(volley);
        volley.task = plugin.getServer().getScheduler().runTaskTimer(plugin, volley, 1L, 1L);
    }

    public void shutdown() {
        for (Volley volley : new ArrayList<>(active)) {
            volley.finish();
        }
    }

    private final class Missile {
        final ItemDisplay display;
        final Vector direction;
        final Location position;
        Phase phase = Phase.OUT;
        double travelled;
        int phaseTicks;
        float yaw;
        boolean done;

        Missile(ItemDisplay display, Vector direction, Location position) {
            this.display = display;
            this.direction = direction;
            this.position = position;
            this.yaw = (float) Math.toDegrees(Math.atan2(-direction.getX(), direction.getZ()));
        }

        void sync() {
            if (display.isValid()) {
                Location at = position.clone();
                at.setYaw(yaw);
                at.setPitch(0.0f);
                display.teleport(at);
            }
        }

        void remove() {
            done = true;
            if (display.isValid()) {
                display.remove();
            }
        }
    }

    private final class Volley implements Runnable {
        private final Player holder;
        private final List<Missile> missiles = new ArrayList<>();
        private final Set<UUID> hitGoing = new HashSet<>();
        private final Set<UUID> hitReturning = new HashSet<>();
        private BukkitTask task;
        private boolean finished;

        Volley(Player holder) {
            this.holder = holder;
            World world = holder.getWorld();
            Location origin = holder.getLocation().add(0.0, HEIGHT, 0.0);
            double baseYaw = Math.toRadians(holder.getLocation().getYaw());
            for (int i = 0; i < COUNT; i++) {
                double angle = baseYaw + Math.toRadians(i * (360.0 / COUNT));
                Vector direction = new Vector(-Math.sin(angle), 0.0, Math.cos(angle));
                ItemDisplay display = world.spawn(origin, ItemDisplay.class);
                display.setItemStack(new ItemStack(Material.TOTEM_OF_UNDYING));
                display.setGlowing(true);
                display.setGlowColorOverride(COLORS.get(i % COLORS.size()));
                display.setBillboard(Display.Billboard.CENTER);
                display.setTeleportDuration(2);
                display.setPersistent(false);
                missiles.add(new Missile(display, direction, origin.clone()));
            }
        }

        @Override
        public void run() {
            if (finished) {
                return;
            }
            if (!holder.isOnline() || holder.isDead()) {
                finish();
                return;
            }
            boolean any = false;
            for (Missile missile : missiles) {
                if (missile.done) {
                    continue;
                }
                if (!missile.display.isValid()) {
                    missile.done = true;
                    continue;
                }
                any = true;
                step(missile);
            }
            if (!any) {
                finish();
            }
        }

        private void step(Missile m) {
            switch (m.phase) {
                case OUT -> {
                    Location from = m.position.clone();
                    double move = Math.min(SPEED, MAX_DISTANCE - m.travelled);
                    m.position.add(m.direction.clone().multiply(move));
                    m.travelled += move;
                    sweep(from, m.position, m, true);
                    m.sync();
                    if (m.travelled >= MAX_DISTANCE - 1.0E-6) {
                        m.phase = Phase.SPIN;
                        m.phaseTicks = 0;
                        m.display.setBillboard(Display.Billboard.FIXED);
                    }
                }
                case SPIN -> {
                    m.phaseTicks++;
                    m.yaw += (float) SPIN_DEGREES_PER_TICK;
                    m.sync();
                    if (m.phaseTicks >= SPIN_TICKS) {
                        m.phase = Phase.BACK;
                        m.phaseTicks = 0;
                        m.display.setBillboard(Display.Billboard.CENTER);
                    }
                }
                case BACK -> {
                    if (m.position.getWorld() != holder.getWorld()) {
                        m.remove();
                        return;
                    }
                    Location from = m.position.clone();
                    Location target = holder.getLocation().add(0.0, HEIGHT, 0.0);
                    Vector toward = target.toVector().subtract(m.position.toVector());
                    double distance = toward.length();
                    boolean arriving = distance <= Math.max(SPEED, ARRIVE_DISTANCE);
                    if (arriving) {
                        m.position.setX(target.getX());
                        m.position.setY(target.getY());
                        m.position.setZ(target.getZ());
                    } else {
                        m.position.add(toward.multiply(SPEED / distance));
                    }
                    sweep(from, m.position, m, false);
                    m.phaseTicks++;
                    if (arriving || m.phaseTicks > MAX_RETURN_TICKS) {
                        m.remove();
                    } else {
                        m.sync();
                    }
                }
            }
        }

        private void sweep(Location from, Location to, Missile m, boolean going) {
            World world = from.getWorld();
            BoundingBox box = BoundingBox.of(from, to).expand(HIT_RADIUS);
            Collection<Entity> found = world.getNearbyEntities(box, e -> e instanceof LivingEntity living && eligible(living));
            Set<UUID> already = going ? hitGoing : hitReturning;
            for (Entity entity : found) {
                LivingEntity target = (LivingEntity) entity;
                if (!already.add(target.getUniqueId())) {
                    continue; // only one totem can hit a target per direction
                }
                if (going) {
                    hitGoing(target, m);
                } else {
                    hitReturning(target);
                }
            }
        }

        private boolean eligible(LivingEntity e) {
            if (e.isDead() || e instanceof ArmorStand || e.getUniqueId().equals(holder.getUniqueId())) {
                return false;
            }
            if (e instanceof Player p) {
                GameMode mode = p.getGameMode();
                if (mode != GameMode.SURVIVAL && mode != GameMode.ADVENTURE) {
                    return false;
                }
            }
            var pdc = e.getPersistentDataContainer();
            String owner = pdc.get(vindicatorKey, PersistentDataType.STRING);
            if (owner != null && owner.equals(holder.getUniqueId().toString())) {
                return false; // the holder's own vindicators
            }
            return !pdc.has(creeperKey, PersistentDataType.STRING);
        }

        private void hitGoing(LivingEntity target, Missile m) {
            if (!TrueDamage.deal(target, OUT_DAMAGE, holder) || target.isDead()) {
                return;
            }
            target.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, SLOW_TICKS, SLOW_AMPLIFIER, false, true, true));
            shove(target, m.direction, OUT_KNOCKBACK);
        }

        private void hitReturning(LivingEntity target) {
            if (!TrueDamage.deal(target, BACK_DAMAGE, holder) || target.isDead()) {
                return;
            }
            Vector toHolder = holder.getLocation().toVector().subtract(target.getLocation().toVector());
            double distance = toHolder.length();
            double pull = Math.min(PULL, distance - 1.5);
            if (pull > 0.0) {
                shove(target, toHolder, pull);
            }
        }

        void finish() {
            finished = true;
            if (task != null) {
                task.cancel();
            }
            for (Missile missile : missiles) {
                missile.remove();
            }
            active.remove(this);
        }
    }

    /** Moves an entity up to {@code distance} blocks along {@code direction}, stopping short of solid blocks. */
    private static void shove(LivingEntity entity, Vector direction, double distance) {
        if (distance <= 0.0 || direction.lengthSquared() < 1.0E-9) {
            return;
        }
        Vector dir = direction.clone().normalize();
        Location base = entity.getLocation();
        World world = base.getWorld();
        Location center = base.clone().add(0.0, entity.getHeight() / 2.0, 0.0);
        double allowed = distance;
        RayTraceResult hit = world.rayTraceBlocks(center, dir, distance + 0.6, FluidCollisionMode.NEVER, true);
        if (hit != null) {
            allowed = Math.max(0.0, Math.min(distance, hit.getHitPosition().distance(center.toVector()) - 0.6));
        }
        int blocksHigh = (int) Math.ceil(entity.getHeight());
        for (double step = allowed; step > 0.1; step -= 0.5) {
            Location dest = base.clone().add(dir.clone().multiply(step));
            if (fits(dest, blocksHigh)) {
                if (entity.isInsideVehicle()) {
                    entity.leaveVehicle();
                }
                entity.teleport(dest);
                return;
            }
        }
    }

    private static boolean fits(Location dest, int blocksHigh) {
        for (int i = 0; i < blocksHigh; i++) {
            if (!dest.clone().add(0.0, i, 0.0).getBlock().isPassable()) {
                return false;
            }
        }
        return true;
    }
}
