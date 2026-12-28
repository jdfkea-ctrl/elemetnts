package me.elements;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.util.*;

public class ElementsPlugin extends JavaPlugin implements TabExecutor {

    static final List<String> ELEMENTS = List.of("fire", "water", "earth", "wind", "shadow",
            "ice", "nature", "light", "blood", "metal", "time");

    private File dataFile;
    private YamlConfiguration data;
    Abilities abilities;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        abilities = new Abilities(this);
        getServer().getPluginManager().registerEvents(new Listeners(this), this);
        Objects.requireNonNull(getCommand("element")).setExecutor(this);
        getCommand("element").setTabCompleter(this);
        getServer().getScheduler().runTaskTimer(this, abilities::tick, 1L, 1L);
    }

    @Override
    public void onDisable() {
        if (abilities != null) abilities.shutdown();
    }

    double num(String path) { return getConfig().getDouble("elements." + path); }
    int ticks(String path) { return (int) Math.round(num(path) * 20); }

    String element(Player p) { return data.getString(p.getUniqueId() + ".element", "none"); }

    int energy(Player p) {
        return data.getInt(p.getUniqueId() + ".energy", getConfig().getInt("energy.start", 1));
    }

    void setEnergy(Player p, int value) {
        data.set(p.getUniqueId() + ".energy", Math.max(1, Math.min(5, value)));
        save();
    }

    void setElement(Player p, String element) {
        abilities.clear(p);
        data.set(p.getUniqueId() + ".element", element);
        save();
        msg(p, "Your element is now " + element.toUpperCase());
    }

    boolean trusts(Player owner, Player other) {
        return data.getStringList(owner.getUniqueId() + ".trusted").contains(other.getUniqueId().toString());
    }

    private void save() {
        try { data.save(dataFile); }
        catch (IOException e) { getLogger().warning("Could not save data.yml: " + e.getMessage()); }
    }

    static void msg(CommandSender to, String text) {
        to.sendMessage(Component.text(text, NamedTextColor.AQUA));
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        String sub = a.length == 0 ? "info" : a[0].toLowerCase();
        if (sub.equals("info") && s instanceof Player p) {
            msg(p, "Element: " + element(p) + " | Energy: " + energy(p) + "/5");
            msg(p, "/element trust <player> | untrust <player>");
            return true;
        }
        if ((sub.equals("trust") || sub.equals("untrust")) && s instanceof Player p && a.length == 2) {
            Player other = Bukkit.getPlayerExact(a[1]);
            if (other == null) { msg(s, "That player is not online."); return true; }
            String path = p.getUniqueId() + ".trusted";
            List<String> list = new ArrayList<>(data.getStringList(path));
            list.remove(other.getUniqueId().toString());
            if (sub.equals("trust")) list.add(other.getUniqueId().toString());
            data.set(path, list);
            save();
            msg(s, sub + "ed " + other.getName());
            return true;
        }
        if (!s.hasPermission("elements.admin")) { msg(s, "You don't have permission."); return true; }

        if (sub.equals("set") && a.length == 3) {
            Player t = Bukkit.getPlayerExact(a[1]);
            String el = a[2].toLowerCase();
            if (t == null || !ELEMENTS.contains(el)) msg(s, "Unknown player or element.");
            else setElement(t, el);
        } else if (sub.equals("energy") && a.length == 3) {
            Player t = Bukkit.getPlayerExact(a[1]);
            try {
                if (t == null) msg(s, "That player is not online.");
                else { setEnergy(t, Integer.parseInt(a[2])); msg(s, "Energy set to " + energy(t)); }
            } catch (NumberFormatException e) { msg(s, "Energy must be 1-5."); }
        } else if (sub.equals("config") && a.length >= 2) {
            String path = a[1];
            if (!getConfig().contains(path) || getConfig().isConfigurationSection(path)) {
                msg(s, "Unknown setting. Press tab to see them.");
            } else if (a.length == 2) {
                msg(s, path + " = " + getConfig().get(path));
            } else if (!(getConfig().get(path) instanceof Number)) {
                msg(s, "Edit that one in config.yml, then /element reload.");
            } else {
                try {
                    double v = Double.parseDouble(a[2]);
                    if (!Double.isFinite(v) || v < 0) throw new NumberFormatException();
                    getConfig().set(path, v);
                    saveConfig();
                    msg(s, path + " set to " + v);
                } catch (NumberFormatException e) { msg(s, "Use a number, 0 or higher."); }
            }
        } else if (sub.equals("reload")) {
            reloadConfig();
            msg(s, "Config reloaded.");
        } else {
            msg(s, "/element set <player> <element> | energy <player> <1-5> | config <setting> [value] | reload");
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) out.addAll(List.of("info", "set", "energy", "trust", "untrust", "config", "reload"));
        else if (a.length == 2 && a[0].equalsIgnoreCase("config")) {
            for (String k : getConfig().getKeys(true))
                if (!getConfig().isConfigurationSection(k)) out.add(k);
        } else if (a.length == 3 && a[0].equalsIgnoreCase("set")) out.addAll(ELEMENTS);
        else if (a.length == 2) return null; // player names
        String typed = a[a.length - 1].toLowerCase();
        out.removeIf(x -> !x.toLowerCase().contains(typed));
        return out;
    }
}
