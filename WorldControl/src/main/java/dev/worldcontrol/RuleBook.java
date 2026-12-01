package dev.worldcontrol;

import java.util.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

final class RuleBook {
    static final List<String> GROUPS = List.of("blocks", "mobs", "structures");
    record Row(String group, Spec spec, boolean active, boolean switched) {
        String searchable() {
            return (spec.id() + " " + spec.data().getValues(true).values()).toLowerCase(Locale.ROOT);
        }
    }
    record View(Blocks.Rules blocks, Mobs.Rules mobs, Structures.Rules structures,
                Map<String, Object> gamerules, List<Row> rows) {
        String summary() {
            List<String> parts = new ArrayList<>();
            for (String group : GROUPS) {
                long enabled = rows.stream().filter(r -> r.group().equals(group) && r.active()).count();
                long total = rows.stream().filter(r -> r.group().equals(group)).count();
                parts.add(label(group) + " " + enabled + "/" + total);
            }
            return String.join("  ", parts) + "  世界游戏规则 " + gamerules.size();
        }
    }
    static String label(String group) {
        return switch(group) { case "blocks" -> "方块"; case "mobs" -> "生物"; default -> "遗迹"; };
    }
    private final Map<String, View> worlds;
    private final View defaults;
    RuleBook(Map<String, View> worlds, View defaults) {
        this.worlds = Map.copyOf(worlds);
        this.defaults = defaults;
    }
    View view(String name) { return worlds.getOrDefault(name, defaults); }
    View defaults() { return defaults; }
    Set<String> names() { return worlds.keySet(); }

    static RuleBook load(YamlConfiguration yaml, YamlConfiguration switches) {
        checkKeys(yaml, Set.of("version", "global", "worlds"), "rules.yml");
        if (!Objects.equals(yaml.get("version"), 1)) throw new IllegalArgumentException("rules.yml 需要 version: 1");
        ConfigurationSection global = section(yaml, "global");
        ConfigurationSection locals = section(yaml, "worlds");
        ConfigurationSection overrides = section(switches, "worlds");
        checkWorld(global);
        View base = compile(global, null, null);
        Set<String> names = new LinkedHashSet<>();
        if (locals != null) names.addAll(locals.getKeys(false));
        if (overrides != null) names.addAll(overrides.getKeys(false));
        Map<String, View> map = new HashMap<>();
        for (String name : names) {
            ConfigurationSection world = section(locals, name);
            checkWorld(world);
            try { map.put(name, compile(global, world, section(overrides, name))); }
            catch (RuntimeException e) { throw new IllegalArgumentException("世界 " + name + " · " + e.getMessage(), e); }
        }
        return new RuleBook(map, base);
    }
    private static void checkWorld(ConfigurationSection sec) {
        checkKeys(sec, Set.of("blocks","mobs","structures","gamerules"), sec == null ? "" : sec.getCurrentPath());
    }
    private static void checkKeys(ConfigurationSection sec, Set<String> keys, String where) {
        if (sec == null) return;
        for (String key : sec.getKeys(false)) if (!keys.contains(key)) throw new IllegalArgumentException(where + " 未识别的字段 " + key);
    }
    static ConfigurationSection section(ConfigurationSection parent, String name) {
        if (parent == null || !parent.contains(name)) return null;
        ConfigurationSection child = parent.getConfigurationSection(name);
        if (child == null) throw new IllegalArgumentException(parent.getCurrentPath() + "." + name + " 必须是 YAML 映射");
        return child;
    }
    private static void add(Map<String,Spec> merged, ConfigurationSection parent, String group, boolean global) {
        ConfigurationSection part = section(parent, group);
        if (part == null) return;
        for (String id : part.getKeys(false)) {
            ConfigurationSection rule = section(part, id);
            if (rule.contains("inherit") && !rule.isBoolean("inherit")) throw new IllegalArgumentException(id + ".inherit 应为布尔值");
            if (rule.getBoolean("inherit")) {
                if (global || !merged.containsKey(id)) throw new IllegalArgumentException(id + " 找不到可继承的全局规则");
                continue;
            }
            if (!global && group.equals("structures") && "placement".equals(rule.getString("kind"))
                    && "inherit".equalsIgnoreCase(rule.getString("enabled",""))) continue;
            if (!rule.isString("kind")) throw new IllegalArgumentException(rule.getCurrentPath() + " 缺少 kind");
            if (rule.contains("active") && !rule.isBoolean("active")) throw new IllegalArgumentException(id + ".active 应为布尔值");
            merged.remove(id);
            // Preserve literal dots in world names and rule IDs in the outer document.
            // Inside one rule the modules use Bukkit paths such as bonemeal.enabled.
            var local = new YamlConfiguration();
            merged.put(id, new Spec(id, local.createSection("rule",plain(rule)), global));
        }
    }
    private static List<Spec> resolve(ConfigurationSection global, ConfigurationSection world, ConfigurationSection gui,
                                      String group, List<Row> rows) {
        Map<String,Spec> map = new LinkedHashMap<>();
        add(map, global, group, true);
        add(map, world, group, false);
        ConfigurationSection overrides = section(gui, group);
        List<Spec> enabled = new ArrayList<>();
        for (Spec spec : map.values()) {
            boolean switched = overrides != null && overrides.contains(spec.id());
            if (switched && !overrides.isBoolean(spec.id())) throw new IllegalArgumentException("switches.yml 布尔值无效 " + spec.id());
            boolean active = switched ? overrides.getBoolean(spec.id()) : spec.data().getBoolean("active", true);
            rows.add(new Row(group, spec, active, switched));
            if (active) { PlayerContexts.Filter.from(spec.data()); enabled.add(spec); }
        }
        return compact(enabled, group);
    }
    private record Signature(boolean global,Map<String,Object> data) { }
    private static List<Spec> compact(List<Spec> enabled,String group) {
        if (enabled.size()<2) return List.copyOf(enabled);
        // Preserve IDs on independent work items (each vein pass and each retro marker has its own lifecycle).
        LinkedHashMap<Object,Spec> compacted=new LinkedHashMap<>();
        for (Spec s:enabled) {
            String kind=s.data().getString("kind","");
            if (group.equals("blocks") && (kind.equalsIgnoreCase("retro") || kind.equalsIgnoreCase("vein"))) {
                compacted.put(s.id(),s);
                continue;
            }
            Map<String,Object> values=plain(s.data());
            values.remove("active");
            Signature sig=new Signature(s.global(),values);
            if (s.data().getBoolean("exclusive") && compacted.containsKey(sig)) continue;
            compacted.remove(sig);
            compacted.put(sig,s);
        }
        return List.copyOf(compacted.values());
    }
    private static Map<String,Object> plain(ConfigurationSection s) {
        Map<String,Object> result=new HashMap<>();
        s.getValues(false).forEach((k,v)->result.put(k,v instanceof ConfigurationSection nested?plain(nested):v));
        return result;
    }
    private static View compile(ConfigurationSection global, ConfigurationSection local, ConfigurationSection gui) {
        List<Row> rows = new ArrayList<>();
        var blocks = Blocks.compile(resolve(global,local,gui,"blocks",rows));
        var mobs = Mobs.compile(resolve(global,local,gui,"mobs",rows));
        var structures = Structures.compile(resolve(global,local,gui,"structures",rows));
        Map<String,Object> values = new LinkedHashMap<>();
        for (ConfigurationSection parent : Arrays.asList(global, local)) {
            ConfigurationSection games = section(parent, "gamerules");
            if (games != null) for (String key : games.getKeys(false)) GameSettings.parse(values, key, games.get(key));
        }
        return new View(blocks, mobs, structures, Map.copyOf(values), List.copyOf(rows));
    }
}
