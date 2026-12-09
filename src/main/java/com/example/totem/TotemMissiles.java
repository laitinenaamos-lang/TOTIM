package com.example.totem;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.bukkit.Color;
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
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

/**
 * The nine glowing totems of a pop.
 *
 * 1. ORBIT  - they burst out of the holder into a ring (radius 6) and circle him for 6 seconds.
 * 2. OUT    - they shoot straight out from the holder, through walls, until they are 60 blocks away.
 *             Targets they pass are launched 2 blocks up and then 6 blocks away, take 2 hearts of true damage
 *             and get Slowness II (3s).
 * 3. SPREAD - each totem splits in two, both halves shrink to 1/1.5 size and slide along the big ring
 *             until all 18 are evenly spaced, then wait there for 2 more seconds.
 * 4. BACK   - they home in on the holder, launching targets 2 blocks up and then up to 10 blocks toward him
 *             (stopping when they reach him) and dealing 3 hearts of true damage, and disappear when they reach him.
 *
 * Within one volley a target can only be hit once per direction (going / returning), so standing
 * next to the holder does not let several totems hit at once.
 */
public final class TotemMissiles {
    public static final int COUNT = 9;
    public static final double HEIGHT = 1.3;

    public static final int ORBIT_TICKS = 120;              // 6 seconds
    public static final double ORBIT_RADIUS = 6.0;
    public static final double ORBIT_DEGREES_PER_TICK = 10.0;
    public static final int EXPAND_TICKS = 10;              // the burst from the holder out to the ring

    public static final double SPEED = 1.5;                 // blocks per tick
    public static final double MAX_DISTANCE = 60.0;
    public static final int SPREAD_TICKS = 20;
    public static final int FAR_HOLD_TICKS = 40;            // 2 more seconds out on the big ring before returning
    public static final double SPLIT_SCALE = 1.0 / 1.5;
    public static final double HIT_RADIUS = 1.2;
    public static final double ARRIVE_DISTANCE = 1.0;
    public static final int MAX_RETURN_TICKS = 400;         // safety net

    public static final double OUT_DAMAGE = 4.0;            // 2 hearts, true
    public static final double OUT_KNOCKBACK = 6.0;
    public static final int SLOW_TICKS = 60;                // 3 seconds
    public static final int SLOW_AMPLIFIER = 1;             // Slowness II

    public static final double BACK_DAMAGE = 6.0;           // 3 hearts, true
    public static final double PULL = 10.0;
    public static final double PULL_STOP_DISTANCE = 1.5;    // the pull stops this close to the holder

    // Launch (both the knockback and the pull): lift 2 blocks, then drive sideways, Slow Falling for 2 seconds
    public static final double LIFT_HEIGHT = 2.0;
    public static final double LIFT_SPEED = 0.6;
    public static final int LIFT_MAX_TICKS = 10;
    public static final double DRIVE_SPEED = 1.0;           // blocks per tick
    public static final int LAUNCH_MAX_TICKS = 60;
    public static final int SLOW_FALL_TICKS = 40;

    public static final List<Color> COLORS = List.of(
            Color.fromRGB(255, 50, 50), Color.fromRGB(255, 150, 30), Color.fromRGB(255, 235, 60),
            Color.fromRGB(150, 255, 50), Color.fromRGB(40, 220, 100), Color.fromRGB(50, 230, 235),
            Color.fromRGB(60, 110, 255), Color.fromRGB(165, 70, 255), Color.fromRGB(255, 90, 200));

    private enum Phase { ORBIT, OUT, SPREAD, BACK }

    private final JavaPlugin plugin;
    private final NamespacedKey vindicatorKey;
    private final NamespacedKey creeperKey;
    private final ArrayList<Volley> active = new ArrayList<>();
    private final Map<UUID, BukkitTask> launches = new HashMap<>();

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
        for (BukkitTask launch : launches.values()) {
            launch.cancel();
        }
        launches.clear();
    }

    private static ItemDisplay spawnDisplay(Location at, Color color) {
        ItemDisplay display = at.getWorld().spawn(at, ItemDisplay.class);
        display.setItemStack(new ItemStack(Material.TOTEM_OF_UNDYING));
        display.setGlowing(true);
        display.setGlowColorOverride(color);
        display.setBillboard(Display.Billboard.CENTER);
        display.setTeleportDuration(2);
        display.setPersistent(false);
        return display;
    }

    private static void shrink(ItemDisplay display) {
        float s = (float) SPLIT_SCALE;
        display.setInterpolationDelay(0);
        display.setInterpolationDuration(10);
        display.setTransformation(new Transformation(
                new Vector3f(), new AxisAngle4f(), new Vector3f(s, s, s), new AxisAngle4f()));
    }

    private final class Missile {
        final int index;
        final Color color;
        final ItemDisplay display;
        final Location position;
        Phase phase = Phase.ORBIT;
        Vector direction = new Vector(1, 0, 0);
        double ringAngle;      // radians around the release point
        double startAngle;
        double targetAngle;
        int phaseTicks;
        boolean done;

        Missile(int index, Color color, ItemDisplay display, Location position) {
            this.index = index;
            this.color = color;
            this.display = display;
            this.position = position;
        }

        void sync() {
            if (display.isValid()) {
                display.teleport(position);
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
        private final World world;
        private final List<Missile> missiles = new ArrayList<>();
        private final Set<UUID> hitGoing = new HashSet<>();
        private final Set<UUID> hitReturning = new HashSet<>();
        private BukkitTask task;
        private Location origin;     // where the holder stood when the totems were released
        private int tick;
        private boolean finished;

        Volley(Player holder) {
            this.holder = holder;
            this.world = holder.getWorld();
            Location start = holder.getLocation().add(0.0, HEIGHT, 0.0);
            for (int i = 0; i < COUNT; i++) {
                Color color = COLORS.get(i % COLORS.size());
                missiles.add(new Missile(i, color, spawnDisplay(start, color), start.clone()));
            }
        }

        @Override
        public void run() {
            if (finished) {
                return;
            }
            if (!holder.isOnline() || holder.isDead() || holder.getWorld() != world) {
                finish();
                return;
            }
            if (origin == null) {
                orbit();
                if (tick >= ORBIT_TICKS) {
                    release();
                }
                return;
            }
            boolean any = false;
            List<Missile> born = new ArrayList<>();
            for (Missile missile : missiles) {
                if (missile.done) {
                    continue;
                }
                if (!missile.display.isValid()) {
                    missile.done = true;
                    continue;
                }
                any = true;
                step(missile, born);
            }
            missiles.addAll(born);
            if (!any && born.isEmpty()) {
                finish();
            }
        }

        /** Phase 1: the ring that bursts out of the holder and circles him. */
        private void orbit() {
            tick++;
            Location centre = holder.getLocation();
            double radius = ORBIT_RADIUS * Math.min(1.0, (double) tick / EXPAND_TICKS);
            for (Missile m : missiles) {
                double angle = Math.toRadians(tick * ORBIT_DEGREES_PER_TICK + m.index * (360.0 / COUNT));
                m.position.setX(centre.getX() + Math.sin(angle) * radius);
                m.position.setY(centre.getY() + HEIGHT);
                m.position.setZ(centre.getZ() - Math.cos(angle) * radius);
                m.sync();
            }
        }

        /** Orbit is over: every totem now flies straight away from the holder. */
        private void release() {
            origin = holder.getLocation().add(0.0, HEIGHT, 0.0);
            for (Missile m : missiles) {
                Vector radial = new Vector(m.position.getX() - origin.getX(), 0.0, m.position.getZ() - origin.getZ());
                if (radial.lengthSquared() < 1.0E-6) {
                    double a = Math.toRadians(m.index * (360.0 / COUNT));
                    radial = new Vector(Math.cos(a), 0.0, Math.sin(a));
                }
                m.direction = radial.normalize();
                m.ringAngle = Math.atan2(m.direction.getZ(), m.direction.getX());
                m.phase = Phase.OUT;
            }
        }

        private Location ringPoint(double angle) {
            return new Location(world,
                    origin.getX() + Math.cos(angle) * MAX_DISTANCE,
                    origin.getY(),
                    origin.getZ() + Math.sin(angle) * MAX_DISTANCE);
        }

        private void step(Missile m, List<Missile> born) {
            switch (m.phase) {
                case OUT -> {
                    Location from = m.position.clone();
                    double dx = m.position.getX() - origin.getX();
                    double dz = m.position.getZ() - origin.getZ();
                    double distance = Math.sqrt(dx * dx + dz * dz);
                    double move = Math.min(SPEED, MAX_DISTANCE - distance);
                    m.position.add(m.direction.clone().multiply(move));
                    sweep(from, m.position, m, true);
                    m.sync();
                    if (distance + move >= MAX_DISTANCE - 1.0E-6) {
                        split(m, born);
                    }
                }
                case SPREAD -> {
                    m.phaseTicks++;
                    double t = Math.min(1.0, (double) m.phaseTicks / SPREAD_TICKS);
                    Location p = ringPoint(m.startAngle + (m.targetAngle - m.startAngle) * t);
                    m.position.setX(p.getX());
                    m.position.setY(p.getY());
                    m.position.setZ(p.getZ());
                    m.sync();
                    if (m.phaseTicks >= SPREAD_TICKS + FAR_HOLD_TICKS) {
                        m.phase = Phase.BACK;
                        m.phaseTicks = 0;
                    }
                }
                case BACK -> {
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
                default -> { }
            }
        }

        /** Phase 3: the totem splits in two, both halves shrink and slide apart along the ring. */
        private void split(Missile m, List<Missile> born) {
            double half = Math.toRadians(360.0 / COUNT / 4.0); // quarter of the spacing: gaps end up equal
            m.phase = Phase.SPREAD;
            m.phaseTicks = 0;
            m.startAngle = m.ringAngle;
            m.targetAngle = m.ringAngle - half;
            shrink(m.display);

            Missile twin = new Missile(m.index, m.color, spawnDisplay(m.position, m.color), m.position.clone());
            twin.phase = Phase.SPREAD;
            twin.startAngle = m.ringAngle;
            twin.targetAngle = m.ringAngle + half;
            twin.ringAngle = m.ringAngle;
            shrink(twin.display);
            born.add(twin);
        }

        private void sweep(Location from, Location to, Missile m, boolean going) {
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
            Vector away = m.direction.clone();
            launch(target, () -> away, OUT_KNOCKBACK);
        }

        private void hitReturning(LivingEntity target) {
            if (!TrueDamage.deal(target, BACK_DAMAGE, holder) || target.isDead()) {
                return;
            }
            launch(target, () -> towardHolder(target), PULL);
        }

        /** Horizontal direction from the target to the holder, or null once the target is close enough. */
        private Vector towardHolder(LivingEntity target) {
            Location a = target.getLocation();
            Location b = holder.getLocation();
            double dx = b.getX() - a.getX();
            double dz = b.getZ() - a.getZ();
            double length = Math.sqrt(dx * dx + dz * dz);
            if (length <= PULL_STOP_DISTANCE) {
                return null;
            }
            return new Vector(dx / length, 0.0, dz / length);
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

    /**
     * Launches an entity: Slow Falling, a 2 block lift, then a sideways drive of up to {@code distance}
     * blocks (stops early at walls, or when the direction supplier returns null).
     */
    private void launch(LivingEntity entity, Supplier<Vector> direction, double distance) {
        BukkitTask previous = launches.remove(entity.getUniqueId());
        if (previous != null) {
            previous.cancel();
        }
        if (entity.isInsideVehicle()) {
            entity.leaveVehicle();
        }
        entity.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, SLOW_FALL_TICKS, 0, false, true, true));
        Launch launch = new Launch(entity, direction, distance);
        launch.task = plugin.getServer().getScheduler().runTaskTimer(plugin, launch, 0L, 1L);
        launches.put(entity.getUniqueId(), launch.task);
    }

    private final class Launch implements Runnable {
        private final LivingEntity entity;
        private final Supplier<Vector> direction;
        private final double distance;
        private final double startY;
        private BukkitTask task;
        private boolean lifted;
        private double travelled;
        private double lastX;
        private double lastZ;
        private int ticks;
        private int stuck;

        Launch(LivingEntity entity, Supplier<Vector> direction, double distance) {
            this.entity = entity;
            this.direction = direction;
            this.distance = distance;
            this.startY = entity.getLocation().getY();
        }

        @Override
        public void run() {
            if (!entity.isValid() || entity.isDead() || ++ticks > LAUNCH_MAX_TICKS) {
                stop();
                return;
            }
            Location at = entity.getLocation();
            if (!lifted) {
                if (at.getY() - startY >= LIFT_HEIGHT - 0.05 || ticks > LIFT_MAX_TICKS) {
                    lifted = true;
                    lastX = at.getX();
                    lastZ = at.getZ();
                } else {
                    entity.setVelocity(new Vector(0.0, LIFT_SPEED, 0.0));
                    return;
                }
            }
            double dx = at.getX() - lastX;
            double dz = at.getZ() - lastZ;
            double moved = Math.sqrt(dx * dx + dz * dz);
            travelled += moved;
            lastX = at.getX();
            lastZ = at.getZ();
            stuck = moved < 0.02 ? stuck + 1 : 0;
            if (travelled >= distance - 0.05 || stuck >= 4) {
                stop();
                return;
            }
            Vector dir = direction.get();
            if (dir == null) {
                stop();
                return;
            }
            double step = Math.min(DRIVE_SPEED, distance - travelled);
            entity.setVelocity(new Vector(dir.getX() * step, -0.03, dir.getZ() * step));
        }

        private void stop() {
            if (task != null) {
                task.cancel();
            }
            launches.remove(entity.getUniqueId(), task);
        }
    }
}
