package me.elements;

import com.destroystokyo.paper.event.player.PlayerJumpEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.WorldBorder;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.EquipmentSlot;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

class Listeners implements Listener {

    private final ElementsPlugin plugin;
    private final Abilities a;

    Listeners(ElementsPlugin plugin) {
        this.plugin = plugin;
        this.a = plugin.abilities;
    }

    private boolean frozen(Player p) { return a.frozen.containsKey(p.getUniqueId()); }

    private void bind(Player p, String bind) {
        switch (plugin.getConfig().getString("keybinds." + bind, "none")) {
            case "ability1" -> a.cast(p, 1);
            case "ability2" -> a.cast(p, 2);
            case "info" -> p.performCommand("element info");
            default -> { }
        }
    }

    // ---------- keys ----------

    @EventHandler(priority = EventPriority.LOW)
    public void swap(PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        if (a.defuse(p, "F")) { e.setCancelled(true); return; }
        if (plugin.element(p).equals("none")) return;
        e.setCancelled(true);
        if (!frozen(p)) bind(p, p.isSneaking() ? "shift-f" : "f");
    }

    @EventHandler
    public void interact(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        boolean right = e.getAction() == Action.RIGHT_CLICK_AIR || e.getAction() == Action.RIGHT_CLICK_BLOCK;
        Abilities.Frozen f = a.frozen.get(p.getUniqueId());
        if (f != null && f.type() != Abilities.Trap.ICE) {
            Material item = e.getItem() == null ? Material.AIR : e.getItem().getType();
            boolean gapple = item == Material.GOLDEN_APPLE || item == Material.ENCHANTED_GOLDEN_APPLE;
            boolean potion = f.type() == Abilities.Trap.VINES
                    && (item == Material.SPLASH_POTION || item == Material.LINGERING_POTION);
            if (right && (gapple || potion)) e.setUseInteractedBlock(Event.Result.DENY);
            else e.setCancelled(true);
            return;
        }
        if (right && p.isSneaking() && e.getHand() == EquipmentSlot.HAND) bind(p, "shift-right-click");
    }

    @EventHandler
    public void swing(PlayerAnimationEvent e) { a.defuse(e.getPlayer(), "LEFT CLICK"); }

    @EventHandler
    public void sneak(PlayerToggleSneakEvent e) { if (e.isSneaking()) a.defuse(e.getPlayer(), "SNEAK"); }

    @EventHandler
    public void jump(PlayerJumpEvent e) { a.defuse(e.getPlayer(), "JUMP"); }

    @EventHandler
    public void held(PlayerItemHeldEvent e) { a.defuse(e.getPlayer(), String.valueOf(e.getNewSlot() + 1)); }

    @EventHandler(priority = EventPriority.LOW)
    public void drop(PlayerDropItemEvent e) {
        if (a.defuse(e.getPlayer(), "Q") || frozen(e.getPlayer())) { e.setCancelled(true); return; }
        e.getItemDrop().setItemStack(a.revert(e.getItemDrop().getItemStack()));
    }

    @EventHandler
    public void flight(PlayerToggleFlightEvent e) {
        if (e.isFlying() && a.doubleJump(e.getPlayer())) e.setCancelled(true);
    }

    // ---------- traps and domains ----------

    @EventHandler(ignoreCancelled = true)
    public void move(PlayerMoveEvent e) {
        Player p = e.getPlayer();
        Location from = e.getFrom(), to = e.getTo();
        if (frozen(p) && from.toVector().distanceSquared(to.toVector()) > 0) {
            Location stay = from.clone();
            stay.setYaw(to.getYaw());
            stay.setPitch(to.getPitch());
            e.setTo(stay);
            return;
        }
        for (Abilities.Cage c : a.cages)
            if (c.trapped().contains(p.getUniqueId()) && c.zone().contains(from) && !c.zone().contains(to))
                e.setTo(c.zone().center().clone().setDirection(to.getDirection()));
    }

    @EventHandler(ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent e) {
        var cause = e.getCause();
        if (cause != PlayerTeleportEvent.TeleportCause.ENDER_PEARL
                && cause != PlayerTeleportEvent.TeleportCause.CONSUMABLE_EFFECT) return;
        Player p = e.getPlayer();
        if (frozen(p) || a.cages.stream().anyMatch(c -> c.trapped().contains(p.getUniqueId()))) e.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void place(BlockPlaceEvent e) { if (frozen(e.getPlayer())) e.setCancelled(true); }

    @EventHandler(ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent e) {
        if (frozen(e.getPlayer()) || a.tempBlocks.containsKey(e.getBlock().getLocation())) e.setCancelled(true);
    }

    @EventHandler
    public void explode(EntityExplodeEvent e) {
        e.blockList().removeIf(b -> a.tempBlocks.containsKey(b.getLocation()));
    }

    @EventHandler
    public void blockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> a.tempBlocks.containsKey(b.getLocation()));
    }

    @EventHandler
    public void flow(BlockFromToEvent e) {
        if (a.timeZones.stream().anyMatch(z -> z.contains(e.getBlock().getLocation()))) e.setCancelled(true);
    }

    // ---------- damage and passives ----------

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p)) return;
        if (a.active(a.immune, p.getUniqueId()) || (plugin.element(p).equals("time")
                && ThreadLocalRandom.current().nextDouble() < plugin.num("time.passive.chance")))
            e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void melee(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p)) return;
        Abilities.Frozen f = a.frozen.get(p.getUniqueId());
        if (f != null && f.type() != Abilities.Trap.ICE) { e.setCancelled(true); return; }
        if (e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK
                || !(e.getEntity() instanceof LivingEntity victim) || !a.enemy(p, victim)) return;
        if (a.active(a.fireStrike, p.getUniqueId()))
            victim.setFireTicks(plugin.ticks("fire.ability2.fire-duration"));
        if (plugin.element(p).equals("blood")
                && ThreadLocalRandom.current().nextDouble() < plugin.num("blood.passive.chance"))
            bleed(p, victim);
    }

    private final Set<UUID> bleeding = new HashSet<>();

    private void bleed(Player source, LivingEntity victim) {
        if (!bleeding.add(victim.getUniqueId())) return;
        int seconds = Math.max(1, (int) plugin.num("blood.passive.duration"));
        double perHit = plugin.num("blood.passive.damage") / seconds;
        if (victim instanceof Player p) {
            // a huge warning distance tints the edges of the screen red
            WorldBorder border = Bukkit.createWorldBorder();
            border.setCenter(p.getLocation());
            border.setSize(1_000_000);
            border.setWarningDistance(2_000_000);
            p.setWorldBorder(border);
        }
        new org.bukkit.scheduler.BukkitRunnable() {
            int left = seconds;
            public void run() {
                if (left-- <= 0 || victim.isDead() || !victim.isValid()) {
                    bleeding.remove(victim.getUniqueId());
                    if (victim instanceof Player p) p.setWorldBorder(null);
                    cancel();
                    return;
                }
                a.hurt(source, victim, perHit);
            }
        }.runTaskTimer(plugin, 20L, 20L);
    }

    @EventHandler(ignoreCancelled = true)
    public void regain(EntityRegainHealthEvent e) {
        if (e.getRegainReason() == EntityRegainHealthEvent.RegainReason.SATIATED
                && a.active(a.noRegen, e.getEntity().getUniqueId())) e.setCancelled(true);
    }

    // ---------- join, death, items ----------

    @EventHandler
    public void join(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        a.hideFrom(p);
        if (!plugin.element(p).equals("none") || !plugin.getConfig().getBoolean("random-element-on-join")) return;
        List<String> pool = new ArrayList<>(ElementsPlugin.ELEMENTS);
        pool.removeAll(plugin.getConfig().getStringList("mythics"));
        if (!pool.isEmpty()) plugin.setElement(p, pool.get(ThreadLocalRandom.current().nextInt(pool.size())));
    }

    @EventHandler
    public void quit(PlayerQuitEvent e) { a.clear(e.getPlayer()); }

    @EventHandler(priority = EventPriority.HIGH)
    public void death(PlayerDeathEvent e) {
        Player dead = e.getPlayer(), killer = dead.getKiller();
        e.getDrops().replaceAll(a::revert);
        a.clear(dead);
        if (killer != null && !killer.equals(dead)) {
            plugin.setEnergy(killer, plugin.energy(killer) + 1);
            ElementsPlugin.msg(killer, "Energy: " + plugin.energy(killer) + "/5");
        }
        if (plugin.getConfig().getBoolean("energy.lose-on-death"))
            plugin.setEnergy(dead, plugin.energy(dead) - 1);
    }

    @EventHandler(ignoreCancelled = true)
    public void click(InventoryClickEvent e) {
        // stops upgraded Metal armour being moved into chests
        if (a.isMetal(e.getCurrentItem())) e.setCancelled(true);
    }
}
