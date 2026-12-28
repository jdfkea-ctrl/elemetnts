package me.elements;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.block.Block;
import org.bukkit.block.data.BlockData;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.*;
import org.bukkit.inventory.EquipmentSlotGroup;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Vector;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

class Abilities {

    enum Trap { STOP, VINES, ICE }
    record Frozen(Trap type, long until, boolean gravity) {}
    record Zone(Location center, double radius, long until) {
        boolean contains(Location l) {
            return l.getWorld().equals(center.getWorld()) && l.distanceSquared(center) <= radius * radius;
        }
    }
    record Cage(Zone zone, Set<UUID> trapped) {}
    record Bomb(String key, long until) {}
    record State(boolean ai, boolean gravity) {}

    private final ElementsPlugin plugin;
    private final NamespacedKey metalKey, heartsKey;
    private long now;

    private final Map<String, Long> cooldowns = new HashMap<>();
    final Map<UUID, Frozen> frozen = new HashMap<>();
    final Map<UUID, Bomb> bombs = new HashMap<>();
    final List<Zone> timeZones = new ArrayList<>();
    final List<Cage> cages = new ArrayList<>();
    private final Map<Entity, State> stopped = new HashMap<>();
    final Map<Location, BlockData> tempBlocks = new HashMap<>();
    final Map<UUID, Long> immune = new HashMap<>(), fireStrike = new HashMap<>(), noRegen = new HashMap<>();
    private final Map<UUID, Set<PotionEffectType>> passives = new HashMap<>();
    private final Set<UUID> flightGiven = new HashSet<>(), hidden = new HashSet<>();
    private final Set<Entity> swords = new HashSet<>();

    Abilities(ElementsPlugin plugin) {
        this.plugin = plugin;
        metalKey = new NamespacedKey(plugin, "metal_original");
        heartsKey = new NamespacedKey(plugin, "blood_curse");
    }

    private double v(String path) { return plugin.num(path); }
    private int t(String path) { return plugin.ticks(path); }
    boolean active(Map<UUID, Long> map, UUID id) { return map.getOrDefault(id, 0L) > now; }

    private void later(int delay, Runnable r) { Bukkit.getScheduler().runTaskLater(plugin, r, delay); }

    /** Runs every `period` ticks, `times` times. */
    private void repeat(int period, int times, Runnable r) {
        new org.bukkit.scheduler.BukkitRunnable() {
            int left = times;
            public void run() {
                if (left-- <= 0) { cancel(); return; }
                r.run();
            }
        }.runTaskTimer(plugin, 0L, period);
    }

    // ---------- helpers ----------

    boolean enemy(Player user, Entity e) {
        if (!(e instanceof LivingEntity l) || e.equals(user) || e instanceof ArmorStand || l.isDead()) return false;
        if (e instanceof Player p)
            return (p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE)
                    && !plugin.trusts(user, p);
        return true;
    }

    private List<LivingEntity> enemiesNear(Player user, Location at, double r) {
        List<LivingEntity> out = new ArrayList<>();
        for (Entity e : at.getWorld().getNearbyEntities(at, r, r, r))
            if (enemy(user, e) && e.getLocation().distanceSquared(at) <= r * r) out.add((LivingEntity) e);
        return out;
    }

    private LivingEntity target(Player p, double range) {
        Entity e = p.getTargetEntity((int) range);
        if (e != null && enemy(p, e)) return (LivingEntity) e;
        ElementsPlugin.msg(p, "No target in range.");
        return null;
    }

    /** Ignores armour; protection enchants, resistance and totems still work. */
    void hurt(Player user, LivingEntity target, double hearts) {
        if (target.isDead()) return;
        target.setNoDamageTicks(0);
        target.damage(hearts * 2, DamageSource.builder(DamageType.MAGIC)
                .withCausingEntity(user).withDirectEntity(user).build());
    }

    private void effect(LivingEntity e, PotionEffectType type, int ticks, int level) {
        e.addPotionEffect(new PotionEffect(type, ticks, level - 1));
    }

    void freeze(LivingEntity e, Trap type, int ticks) {
        Frozen old = frozen.get(e.getUniqueId());
        boolean gravity = old != null ? old.gravity() : e.hasGravity();
        Frozen f = new Frozen(type, now + ticks, gravity);
        frozen.put(e.getUniqueId(), f);
        e.setVelocity(new Vector());
        if (type == Trap.STOP) e.setGravity(false);
        if (e instanceof Mob m) stopEntity(m);
        later(ticks, () -> {
            if (frozen.get(e.getUniqueId()) == f) unfreeze(e);
        });
    }

    void unfreeze(LivingEntity e) {
        Frozen f = frozen.remove(e.getUniqueId());
        if (f == null) return;
        e.setGravity(f.gravity());
        State s = stopped.remove(e);
        if (s != null && e instanceof Mob m) { m.setAI(s.ai()); m.setGravity(s.gravity()); }
    }

    private void stopEntity(Entity e) {
        stopped.putIfAbsent(e, new State(!(e instanceof Mob m) || m.hasAI(), e.hasGravity()));
        if (e instanceof Mob m) m.setAI(false);
        e.setGravity(false);
        e.setVelocity(new Vector());
    }

    private void restore(Entity e, State s) {
        if (e instanceof Mob m) m.setAI(s.ai());
        e.setGravity(s.gravity());
    }

    private void tempBlock(Block b, Material m, int ticks) {
        if (!b.isReplaceable() || tempBlocks.containsKey(b.getLocation())) return;
        Location l = b.getLocation();
        tempBlocks.put(l, b.getBlockData());
        b.setType(m, false);
        later(ticks, () -> {
            BlockData old = tempBlocks.remove(l);
            if (old != null) l.getBlock().setBlockData(old, false);
        });
    }

    private void ring(Location c, double r, Particle particle) {
        for (int i = 0; i < 48; i++) {
            double a = Math.PI * 2 * i / 48;
            c.getWorld().spawnParticle(particle, c.clone().add(Math.cos(a) * r, 0.2, Math.sin(a) * r), 1, 0, 0, 0, 0);
        }
    }

    // ---------- casting ----------

    void cast(Player p, int slot) {
        String el = plugin.element(p);
        if (!ElementsPlugin.ELEMENTS.contains(el) || p.getGameMode() == GameMode.SPECTATOR) return;
        if (frozen.containsKey(p.getUniqueId())) return;
        String key = p.getUniqueId() + el + slot;
        long wait = cooldowns.getOrDefault(key, 0L) - now;
        if (wait > 0) {
            p.sendActionBar(Component.text("Cooldown: " + (wait / 20 + 1) + "s", NamedTextColor.RED));
            return;
        }
        String base = el + ".ability" + slot + ".";
        boolean used = slot == 1 ? first(p, el, base) : second(p, el, base);
        if (!used) return;
        double multiplier = plugin.getConfig().getDouble("energy.multiplier." + plugin.energy(p), 1);
        cooldowns.put(key, now + (long) (t(base + "cooldown") * multiplier));
        p.sendActionBar(Component.text(el.toUpperCase() + " ability " + slot, NamedTextColor.GREEN));
    }

    private boolean first(Player p, String el, String b) {
        switch (el) {
            case "fire" -> {
                LivingEntity e = target(p, v(b + "range"));
                if (e == null) return false;
                int hits = (int) Math.round(v(b + "damage") * 2); // half a heart each
                repeat(10, hits, () -> {
                    hurt(p, e, 0.5);
                    e.getWorld().spawnParticle(Particle.FLAME, e.getLocation().add(0, 1, 0), 15, .3, .5, .3, .02);
                });
            }
            case "water" -> {
                immune.put(p.getUniqueId(), now + t(b + "duration"));
                repeat(4, t(b + "duration") / 4, () ->
                        p.getWorld().spawnParticle(Particle.BUBBLE_POP, p.getLocation().add(0, 1, 0), 60, .8, .9, .8, 0));
            }
            case "earth" -> {
                Vector forward = p.getLocation().getDirection().setY(0).normalize();
                Vector side = new Vector(-forward.getZ(), 0, forward.getX());
                Location base = p.getLocation().add(forward.multiply(3));
                int half = (int) v(b + "width") / 2;
                for (int x = -half; x <= half; x++)
                    for (int y = 0; y < v(b + "height"); y++)
                        tempBlock(base.clone().add(side.clone().multiply(x)).add(0, y, 0).getBlock(),
                                Material.STONE, t(b + "duration"));
            }
            case "wind" -> {
                p.setVelocity(p.getLocation().getDirection().multiply(v(b + "power")));
                Set<UUID> hit = new HashSet<>();
                double damage = v(b + "damage");
                repeat(1, 12, () -> {
                    p.setFallDistance(0);
                    p.getWorld().spawnParticle(Particle.CLOUD, p.getLocation(), 8, .2, .2, .2, .01);
                    for (LivingEntity e : enemiesNear(p, p.getLocation(), 1.8))
                        if (hit.add(e.getUniqueId())) hurt(p, e, damage);
                });
            }
            case "shadow" -> {
                for (LivingEntity e : enemiesNear(p, p.getLocation(), v(b + "radius")))
                    effect(e, PotionEffectType.GLOWING, t(b + "glow-duration"), 1);
                hidden.add(p.getUniqueId());
                Bukkit.getOnlinePlayers().forEach(o -> o.hidePlayer(plugin, p));
                later(t(b + "duration"), () -> reveal(p));
            }
            case "ice" -> {
                LivingEntity e = target(p, v(b + "range"));
                if (e == null) return false;
                freeze(e, Trap.ICE, t(b + "duration"));
                e.getWorld().spawnParticle(Particle.SNOWFLAKE, e.getLocation().add(0, 1, 0), 80, .5, 1, .5, 0);
            }
            case "nature" -> {
                List<Player> friends = new ArrayList<>(p.getWorld().getPlayers());
                friends.removeIf(o -> !(o.equals(p) || plugin.trusts(p, o))
                        || o.getLocation().distance(p.getLocation()) > v(b + "radius"));
                for (Player o : friends) {
                    if (o.isDead()) continue;
                    double max = o.getAttribute(Attribute.MAX_HEALTH).getValue();
                    o.setHealth(Math.min(max, o.getHealth() + v(b + "heal") * 2));
                    o.getWorld().spawnParticle(Particle.HAPPY_VILLAGER, o.getLocation().add(0, 1, 0), 30, .5, .8, .5);
                }
            }
            case "light" -> {
                double damage = v(b + "damage"), range = v(b + "range");
                int[] shard = {0};
                repeat(5, (int) v(b + "shards"), () -> {
                    Location eye = p.getEyeLocation();
                    Vector dir = eye.getDirection();
                    RayTraceResult r = p.getWorld().rayTrace(eye, dir, range, FluidCollisionMode.NEVER,
                            true, .4, e -> enemy(p, e));
                    double length = r == null ? range : r.getHitPosition().distance(eye.toVector());
                    for (double d = 1; d < length; d += .5)
                        p.getWorld().spawnParticle(Particle.END_ROD, eye.clone().add(dir.clone().multiply(d)), 1, 0, 0, 0, 0);
                    if (r != null && r.getHitEntity() instanceof LivingEntity e) hurt(p, e, damage);
                    shard[0]++;
                });
            }
            case "blood" -> {
                LivingEntity e = target(p, v(b + "range"));
                if (e == null) return false;
                noRegen.put(e.getUniqueId(), now + t(b + "duration"));
                e.sendMessage(Component.text("Your saturation healing is blocked!", NamedTextColor.DARK_RED));
            }
            case "metal" -> {
                double damage = v(b + "damage"), radius = v(b + "radius");
                int duration = t(b + "duration");
                p.setVelocity(new Vector(0, .9, 0));
                later(8, () -> p.setVelocity(new Vector(0, -1.8, 0)));
                later(16, () -> {
                    p.setFallDistance(0);
                    p.getWorld().spawnParticle(Particle.EXPLOSION, p.getLocation(), 8, 2, .2, 2);
                    p.getWorld().playSound(p.getLocation(), Sound.BLOCK_ANVIL_LAND, 1, .6f);
                    for (LivingEntity e : enemiesNear(p, p.getLocation(), radius)) {
                        hurt(p, e, damage);
                        effect(e, PotionEffectType.SLOWNESS, duration, 2);
                    }
                    effect(p, PotionEffectType.RESISTANCE, duration, 2);
                });
            }
            case "time" -> {
                LivingEntity e = target(p, v(b + "range"));
                if (e == null) return false;
                plantBomb(p, e, v(b + "damage"), t(b + "defuse-time"));
            }
            default -> { return false; }
        }
        return true;
    }

    private void plantBomb(Player p, LivingEntity e, double damage, int fuse) {
        // Servers can't see arbitrary keyboard keys, only game actions.
        List<String> keys = new ArrayList<>(List.of("F", "Q", "JUMP", "SNEAK", "LEFT CLICK"));
        String key = keys.get(ThreadLocalRandom.current().nextInt(keys.size()));
        if (e instanceof Player victim && ThreadLocalRandom.current().nextBoolean()) {
            int slot = (victim.getInventory().getHeldItemSlot() + 1 + ThreadLocalRandom.current().nextInt(8)) % 9;
            key = String.valueOf(slot + 1);
        }
        Bomb bomb = new Bomb(key, now + fuse);
        bombs.put(e.getUniqueId(), bomb);
        if (e instanceof Player victim)
            victim.showTitle(Title.title(Component.text("PRESS " + key, NamedTextColor.RED),
                    Component.text("to defuse the bomb!"),
                    Title.Times.times(Duration.ZERO, Duration.ofMillis(fuse * 50L), Duration.ZERO)));
        later(fuse, () -> {
            if (!bombs.remove(e.getUniqueId(), bomb) || e.isDead()) return;
            e.getWorld().spawnParticle(Particle.EXPLOSION, e.getLocation().add(0, 1, 0), 3);
            e.getWorld().playSound(e.getLocation(), Sound.ENTITY_GENERIC_EXPLODE, 1, 1);
            hurt(p, e, damage);
        });
    }

    boolean defuse(Player p, String pressed) {
        Bomb b = bombs.get(p.getUniqueId());
        if (b == null || !b.key().equals(pressed)) return false;
        bombs.remove(p.getUniqueId());
        p.clearTitle();
        p.sendActionBar(Component.text("Bomb defused!", NamedTextColor.GREEN));
        return true;
    }

    private boolean second(Player p, String el, String b) {
        Location here = p.getLocation();
        switch (el) {
            case "fire" -> {
                effect(p, PotionEffectType.STRENGTH, t(b + "duration"), 2);
                fireStrike.put(p.getUniqueId(), now + t(b + "duration"));
            }
            case "water" -> {
                Vector dir = here.getDirection().setY(0).normalize();
                double damage = v(b + "damage"), knock = v(b + "knockback");
                Set<UUID> hit = new HashSet<>();
                int[] step = {1};
                repeat(2, (int) v(b + "range"), () -> {
                    Location at = here.clone().add(dir.clone().multiply(step[0]++));
                    at.getWorld().spawnParticle(Particle.SPLASH, at.clone().add(0, .8, 0), 120, 1.2, .8, 1.2);
                    for (LivingEntity e : enemiesNear(p, at, 2.2))
                        if (hit.add(e.getUniqueId())) {
                            hurt(p, e, damage);
                            e.setVelocity(dir.clone().multiply(knock).setY(.5));
                        }
                });
            }
            case "earth" -> {
                ring(here, v(b + "radius"), Particle.CRIT);
                for (LivingEntity e : enemiesNear(p, here, v(b + "radius"))) {
                    effect(e, PotionEffectType.SLOWNESS, t(b + "duration"), 2);
                    effect(e, PotionEffectType.WEAKNESS, t(b + "duration"), 1);
                }
            }
            case "wind" -> { // invented: you had no idea yet
                ring(here, v(b + "radius"), Particle.CLOUD);
                for (LivingEntity e : enemiesNear(p, here, v(b + "radius")))
                    e.setVelocity(new Vector(0, v(b + "power"), 0));
            }
            case "shadow" -> {
                int r = (int) v(b + "radius"), duration = t(b + "duration");
                Block c = here.getBlock();
                for (int x = -r; x <= r; x++)
                    for (int y = -1; y <= r; y++)
                        for (int z = -r; z <= r; z++) {
                            double d = Math.sqrt(x * x + y * y + z * z);
                            if (d <= r + .5 && d > r - .7) tempBlock(c.getRelative(x, y, z), Material.OBSIDIAN, duration);
                        }
                effect(p, PotionEffectType.STRENGTH, duration, 2);
                effect(p, PotionEffectType.SPEED, duration, 2);
            }
            case "ice" -> { // invented: frost nova
                ring(here, v(b + "radius"), Particle.SNOWFLAKE);
                for (LivingEntity e : enemiesNear(p, here, v(b + "radius"))) {
                    hurt(p, e, v(b + "damage"));
                    effect(e, PotionEffectType.SLOWNESS, t(b + "slow-duration"), 3);
                    e.setFreezeTicks(200);
                }
            }
            case "nature" -> {
                LivingEntity e = target(p, v(b + "range"));
                if (e == null) return false;
                freeze(e, Trap.VINES, t(b + "duration"));
                repeat(5, t(b + "duration") / 5, () -> e.getWorld().spawnParticle(Particle.HAPPY_VILLAGER,
                        e.getLocation().add(0, 1, 0), 25, .4, .9, .4));
            }
            case "light" -> {
                Block look = p.getTargetBlockExact((int) v(b + "range"));
                Entity aimed = p.getTargetEntity((int) v(b + "range"));
                if (look == null && aimed == null) return false;
                Location spot = aimed != null ? aimed.getLocation() : look.getLocation().add(.5, 1, .5);
                double damage = v(b + "damage"), radius = v(b + "radius");
                int delay = Math.max(1, t(b + "delay"));
                repeat(5, delay / 5, () -> ring(spot, radius, Particle.END_ROD));
                later(delay, () -> {
                    for (int y = 0; y < 25; y++)
                        spot.getWorld().spawnParticle(Particle.END_ROD, spot.clone().add(0, y, 0), 15, radius / 2, .5, radius / 2, 0);
                    for (Entity e : spot.getWorld().getNearbyEntities(spot, radius, 4, radius))
                        if (enemy(p, e) && !covered((LivingEntity) e)) hurt(p, (LivingEntity) e, damage);
                });
            }
            case "blood" -> {
                LivingEntity e = target(p, v(b + "range"));
                if (e == null) return false;
                double cost = v(b + "cost") * 2;
                if (p.getHealth() <= cost) {
                    ElementsPlugin.msg(p, "Not enough health.");
                    return false;
                }
                p.setHealth(p.getHealth() - cost);
                if (ThreadLocalRandom.current().nextDouble() >= v(b + "chance")) {
                    ElementsPlugin.msg(p, "The blood god ignored you...");
                    return true;
                }
                curse(e, v(b + "victim-hearts") * 2, t(b + "duration"));
                ElementsPlugin.msg(p, "The blood god accepts!");
            }
            case "metal" -> swordRain(p, here, v(b + "radius"), v(b + "damage"), t(b + "duration"),
                    v(b + "swords-per-second"));
            case "time" -> {
                Zone z = new Zone(here, v(b + "radius"), now + t(b + "duration"));
                timeZones.add(z);
                for (LivingEntity e : z.center().getWorld().getNearbyLivingEntities(here, z.radius()))
                    if (!e.equals(p) && !(e instanceof ArmorStand) && z.contains(e.getLocation())
                            && !(e instanceof Player o && o.getGameMode() == GameMode.SPECTATOR))
                        freeze(e, Trap.STOP, t(b + "duration"));
                ring(here, z.radius(), Particle.END_ROD);
                here.getWorld().playSound(here, Sound.BLOCK_BELL_RESONATE, 2, .5f);
            }
            default -> { return false; }
        }
        return true;
    }

    private boolean covered(LivingEntity e) {
        Block head = e.getEyeLocation().getBlock();
        for (int y = 1; y <= 8; y++)
            if (head.getRelative(0, y, 0).getType().isSolid()) return true;
        return false;
    }

    private void curse(LivingEntity e, double health, int ticks) {
        AttributeInstance max = e.getAttribute(Attribute.MAX_HEALTH);
        if (max == null) return;
        max.removeModifier(heartsKey);
        double change = health - max.getValue();
        if (change >= 0) return;
        max.addTransientModifier(new AttributeModifier(heartsKey, change,
                AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.ANY));
        e.setHealth(Math.min(e.getHealth(), max.getValue()));
        later(ticks, () -> max.removeModifier(heartsKey));
    }

    private void swordRain(Player p, Location c, double r, double damage, int duration, double perSecond) {
        Set<UUID> trapped = new HashSet<>();
        enemiesNear(p, c, r).forEach(e -> trapped.add(e.getUniqueId()));
        cages.add(new Cage(new Zone(c, r, now + duration), trapped));
        int count = (int) (duration / 20.0 * perSecond);
        if (count < 1) return;
        repeat(Math.max(1, duration / count), count, () -> {
            ring(c, r, Particle.CRIT);
            ThreadLocalRandom random = ThreadLocalRandom.current();
            List<LivingEntity> targets = enemiesNear(p, c, r);
            Location at;
            if (!targets.isEmpty() && random.nextBoolean())
                at = targets.get(random.nextInt(targets.size())).getLocation();
            else at = c.clone().add(random.nextDouble(-r, r) * .7, 0, random.nextDouble(-r, r) * .7);
            at.setY(c.getY() + 10);
            at.setYaw(0);
            at.setPitch(0);
            ItemDisplay sword = c.getWorld().spawn(at, ItemDisplay.class, d -> {
                d.setItemStack(new ItemStack(Material.IRON_SWORD));
                d.setPersistent(false);
                d.setTeleportDuration(1);
                org.bukkit.util.Transformation tr = d.getTransformation();
                tr.getLeftRotation().rotateZ((float) Math.toRadians(-135)); // point down
                d.setTransformation(tr);
            });
            swords.add(sword);
            new org.bukkit.scheduler.BukkitRunnable() {
                int age;
                public void run() {
                    Location next = sword.getLocation().subtract(0, .5, 0);
                    sword.teleport(next);
                    for (Entity e : next.getWorld().getNearbyEntities(next, .6, .6, .6))
                        if (enemy(p, e)) {
                            hurt(p, (LivingEntity) e, damage);
                            done();
                            return;
                        }
                    if (++age > 40 || next.getBlock().getType().isSolid()) done();
                }
                void done() { swords.remove(sword); sword.remove(); cancel(); }
            }.runTaskTimer(plugin, 1L, 1L);
        });
    }

    // ---------- passives and upkeep ----------

    void tick() {
        now++;
        timeZones.removeIf(z -> z.until() <= now);
        cages.removeIf(c -> c.zone().until() <= now);

        for (Zone z : timeZones)
            for (Entity e : z.center().getWorld().getNearbyEntities(z.center(), z.radius(), z.radius(), z.radius())) {
                if (e instanceof Player || e instanceof ArmorStand || e instanceof Display || !z.contains(e.getLocation())) continue;
                stopEntity(e);
                e.setVelocity(new Vector());
            }
        // restore anything stopped that is no longer in a time stop or frozen
        stopped.entrySet().removeIf(s -> {
            Entity e = s.getKey();
            if (frozen.containsKey(e.getUniqueId()) || timeZones.stream().anyMatch(z -> z.contains(e.getLocation())))
                return false;
            restore(e, s.getValue());
            return true;
        });
        // mobs can't walk out of a sword domain
        for (Cage c : cages)
            for (UUID id : c.trapped()) {
                Entity e = Bukkit.getEntity(id);
                if (e instanceof Mob && !c.zone().contains(e.getLocation())) e.teleport(c.zone().center());
            }
        if (now % 10 == 0) Bukkit.getOnlinePlayers().forEach(this::passive);
    }

    private void keep(Player p, PotionEffectType type, int level, boolean wanted) {
        Set<PotionEffectType> mine = passives.computeIfAbsent(p.getUniqueId(), k -> new HashSet<>());
        if (wanted) {
            PotionEffect current = p.getPotionEffect(type);
            if (current == null) p.addPotionEffect(new PotionEffect(type, PotionEffect.INFINITE_DURATION, level - 1, true, false));
            mine.add(type);
        } else if (mine.remove(type)) {
            p.removePotionEffect(type);
        }
    }

    private void passive(Player p) {
        String el = plugin.element(p);
        boolean low = el.equals("wind") && p.getHealth() < v("wind.passive.health-below") * 2;
        switch (el) {
            case "fire" -> keep(p, PotionEffectType.FIRE_RESISTANCE, 1, true);
            case "water" -> {
                keep(p, PotionEffectType.WATER_BREATHING, 1, true);
                keep(p, PotionEffectType.REGENERATION, 1, p.isInWater());
            }
            case "earth" -> keep(p, PotionEffectType.RESISTANCE, 1, true);
            case "wind" -> keep(p, PotionEffectType.SPEED, 2, low);
            case "shadow" -> keep(p, PotionEffectType.INVISIBILITY, 1, true);
            case "ice" -> keep(p, PotionEffectType.SPEED, 1, true);
            case "nature" -> keep(p, PotionEffectType.REGENERATION, 1, true);
            case "light" -> keep(p, PotionEffectType.STRENGTH, 1, true);
            case "metal" -> upgradeArmor(p);
            default -> { }
        }
        boolean survival = p.getGameMode() == GameMode.SURVIVAL || p.getGameMode() == GameMode.ADVENTURE;
        boolean jump = el.equals("wind") && survival && (low || v("wind.passive.double-jump-always") > 0);
        if (jump && p.isOnGround()) { p.setAllowFlight(true); flightGiven.add(p.getUniqueId()); }
        else if (!jump && flightGiven.remove(p.getUniqueId()) && survival) p.setAllowFlight(false);
    }

    boolean doubleJump(Player p) {
        if (!flightGiven.contains(p.getUniqueId())) return false;
        p.setAllowFlight(false);
        p.setVelocity(p.getLocation().getDirection().multiply(.6).setY(.8));
        p.setFallDistance(0);
        return true;
    }

    private void upgradeArmor(Player p) {
        ItemStack[] items = p.getInventory().getContents();
        for (int i = 0; i < items.length; i++) {
            ItemStack item = items[i];
            if (item == null) continue;
            boolean worn = i >= 36 && i <= 39;
            if (!worn) { ItemStack back = revert(item); if (back != item) p.getInventory().setItem(i, back); continue; }
            String name = item.getType().name();
            if (!name.matches("(LEATHER|CHAINMAIL|IRON|GOLDEN|DIAMOND)_(HELMET|CHESTPLATE|LEGGINGS|BOOTS)")) continue;
            ItemStack up = item.withType(Material.valueOf("NETHERITE_" + name.substring(name.indexOf('_') + 1)));
            ItemMeta meta = up.getItemMeta();
            meta.getPersistentDataContainer().set(metalKey, PersistentDataType.STRING, name);
            up.setItemMeta(meta);
            p.getInventory().setItem(i, up);
        }
    }

    boolean isMetal(ItemStack item) {
        return item != null && item.hasItemMeta()
                && item.getItemMeta().getPersistentDataContainer().has(metalKey);
    }

    ItemStack revert(ItemStack item) {
        if (!isMetal(item)) return item;
        ItemMeta meta = item.getItemMeta();
        Material old = Material.valueOf(meta.getPersistentDataContainer().get(metalKey, PersistentDataType.STRING));
        meta.getPersistentDataContainer().remove(metalKey);
        if (meta instanceof Damageable d) d.setDamage(Math.min(d.getDamage(), old.getMaxDurability() - 1));
        ItemStack back = item.withType(old);
        back.setItemMeta(meta);
        return back;
    }

    private void reveal(Player p) {
        if (hidden.remove(p.getUniqueId())) Bukkit.getOnlinePlayers().forEach(o -> o.showPlayer(plugin, p));
    }

    void hideFrom(Player joined) {
        for (UUID id : hidden) {
            Player h = Bukkit.getPlayer(id);
            if (h != null) joined.hidePlayer(plugin, h);
        }
    }

    /** Removes everything this plugin put on a player. */
    void clear(Player p) {
        reveal(p);
        unfreeze(p);
        bombs.remove(p.getUniqueId());
        immune.remove(p.getUniqueId());
        fireStrike.remove(p.getUniqueId());
        noRegen.remove(p.getUniqueId());
        Set<PotionEffectType> mine = passives.remove(p.getUniqueId());
        if (mine != null) mine.forEach(p::removePotionEffect);
        if (flightGiven.remove(p.getUniqueId())) p.setAllowFlight(false);
        AttributeInstance max = p.getAttribute(Attribute.MAX_HEALTH);
        if (max != null) max.removeModifier(heartsKey);
        ItemStack[] items = p.getInventory().getContents();
        for (int i = 0; i < items.length; i++) items[i] = revert(items[i]);
        p.getInventory().setContents(items);
    }

    void shutdown() {
        Bukkit.getOnlinePlayers().forEach(this::clear);
        stopped.forEach(this::restore);
        swords.forEach(Entity::remove);
        tempBlocks.forEach((l, d) -> l.getBlock().setBlockData(d, false));
        tempBlocks.clear();
    }
}
