package dev.worldcontrol;

import java.util.*;
import org.bukkit.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.persistence.PersistentDataContainer;

final class GameSettings {
    private static final Map<String,String> ALIASES = Map.of(
        "doMobSpawning","spawn_mobs", "doPatrolSpawning","spawn_patrols",
        "doTraderSpawning","spawn_wandering_traders","randomTickSpeed","random_tick_speed",
        "mobGriefing","mob_griefing","doVinesSpread","spread_vines","doFireTick","fire_spread_radius_around_player");
    private static final Set<String> ALLOWED = Set.copyOf(ALIASES.values());
    static void parse(Map<String,Object> target, String key, Object value) {
        String name = ALIASES.getOrDefault(key, key.startsWith("minecraft:") ? key.substring(10) : key);
        if (!ALLOWED.contains(name)) throw new IllegalArgumentException("未知 gamerule " + key);
        if ("inherit".equals(value)) return;
        if (key.equals("doFireTick") && value instanceof Boolean v) value = v ? 128 : 0;
        boolean numeric = name.equals("random_tick_speed") || name.equals("fire_spread_radius_around_player");
        if (numeric) {
            int min = name.equals("random_tick_speed") ? 0 : -1;
            if (!(value instanceof Integer number) || number < min) throw new IllegalArgumentException(key + " 需要整数 >= " + min);
        } else if (!(value instanceof Boolean)) throw new IllegalArgumentException(key + " 需要 true/false");
        target.put(name,value);
    }
    private final WorldControl plugin;
    GameSettings(WorldControl plugin) { this.plugin = plugin; }

    // World PDC persists ownership across reloads and unexpected shutdowns.
    // When the admin removes an override, restore the value seen before taking ownership.
    void apply(World world, Map<String,Object> settings) {
        for (String name : ALLOWED) {
            Object desired = settings.get(name);
            NamespacedKey original = new NamespacedKey(plugin, "original_" + name);
            NamespacedKey last = new NamespacedKey(plugin, "applied_" + name);
            PersistentDataContainer data = world.getPersistentDataContainer();
            String saved = data.get(original, PersistentDataType.STRING);
            if (desired == null && saved == null) continue;
            GameRule<?> rule = Registry.GAME_RULE.get(NamespacedKey.minecraft(name));
            if (rule == null) continue;
            Object current = world.getGameRuleValue(rule);
            if (current == null) continue;
            if (desired != null) {
                if (saved == null) data.set(original, PersistentDataType.STRING, current.toString());
                if (!current.equals(desired)) set(world, rule, desired);
                data.set(last, PersistentDataType.STRING, desired.toString());
            } else {
                if (current.toString().equals(data.get(last, PersistentDataType.STRING))) {
                    Object restore = rule.getType().equals(Integer.class) ? Integer.valueOf(saved) : Boolean.valueOf(saved);
                    set(world, rule, restore);
                }
                data.remove(last);
                data.remove(original);
            }
        }
    }
    private static <T> void set(World world, GameRule<T> rule, Object value) {
        world.setGameRule(rule, rule.getType().cast(value));
    }
}
