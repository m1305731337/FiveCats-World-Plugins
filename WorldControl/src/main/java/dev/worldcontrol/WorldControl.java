package dev.worldcontrol;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class WorldControl extends JavaPlugin implements Listener {
    private record Loaded(RuleBook book, String yaml, String switches) { }
    private record Change(String world, String group, String id, Boolean value) { }
    private final AtomicReference<Loaded> active = new AtomicReference<>();
    private boolean loading;
    private Blocks blockModule;
    private Mobs mobModule;
    private Structures structureModule;
    private GameSettings games;
    private PlayerContexts contexts;
    private RuleMenu menus;
    private TraceLog trace;
    private Path rulesFile, switchesFile;

    @Override public void onEnable() {
        saveResourceIfMissing("rules.yml");
        for (String group : RuleBook.GROUPS) {
            String example = "examples/" + group + ".yml";
            saveResourceIfMissing(example);
        }
        rulesFile = getDataFolder().toPath().resolve("rules.yml");
        switchesFile = getDataFolder().toPath().resolve("switches.yml");
        trace = new TraceLog(this);
        games = new GameSettings(this);
        // A bad operator edit must still leave /wc reload available on cold start.
        try { active.set(read(null)); }
        catch (Exception error) {
            getLogger().severe("规则加载失败，修复后执行 /wc reload。 " + error);
            try {
                var empty = parse("version: 1\n");
                active.set(new Loaded(RuleBook.load(empty, new YamlConfiguration()), "", ""));
            } catch (Exception fatal) { throw new IllegalStateException(fatal); }
        }
        contexts = new PlayerContexts(this);
        contexts.update(book());
        contexts.start();
        menus = new RuleMenu(this);
        blockModule = new Blocks(this);
        mobModule = new Mobs(this);
        structureModule = new Structures(this);
        for (Listener listener : List.of(this, menus, contexts, blockModule, mobModule, structureModule)) {
            getServer().getPluginManager().registerEvents(listener, this);
        }
        blockModule.start();
        mobModule.start();
        structureModule.start();
        Bukkit.getWorlds().forEach(this::applyWorld);
        getLogger().info("WorldControl 已就绪。/wc status <世界> 可检查当前规则。");
    }
    private void saveResourceIfMissing(String name) {
        if (!new File(getDataFolder(),name).isFile()) saveResource(name,false);
    }
    @Override public void onDisable() {
        if (contexts != null) contexts.stop();
        if (menus != null) menus.stop();
        if (blockModule != null) blockModule.stop();
        if (mobModule != null) mobModule.stop();
        if (structureModule != null) structureModule.stop();
        if (games != null) for (World world : Bukkit.getWorlds()) games.apply(world, Map.of());
    }
    @EventHandler public void worldLoad(WorldLoadEvent e) { applyWorld(e.getWorld()); }
    private void applyWorld(World world) { games.apply(world, view(world.getName()).gamerules()); }
    RuleBook.View view(String world) { return active.get().book().view(world); }
    RuleBook book() { return active.get().book(); }
    public boolean debugging() { return trace.enabled(); }
    public void hit(String world,String rule,String detail) { trace.record(world,null,rule,detail); }
    public void hit(Location loc,String rule,String detail) {
        if (debugging() && loc.getWorld() != null) hit(loc.getWorld().getName(),loc.getBlockX(),loc.getBlockY(),loc.getBlockZ(),rule,detail);
    }
    public void hit(String world,int x,int y,int z,String rule,String detail) {
        if (debugging()) trace.record(world,new TraceLog.Pos(x,y,z),rule,detail);
    }

    private static YamlConfiguration parse(String input) throws Exception {
        var doc = new YamlConfiguration();
        doc.options().pathSeparator((char)31);
        doc.loadFromString(input);
        return doc;
    }
    private static String readOptional(Path file) throws IOException {
        return Files.exists(file) ? Files.readString(file,StandardCharsets.UTF_8) : "";
    }
    private Loaded read(Change change) throws Exception {
        String text = Files.readString(rulesFile,StandardCharsets.UTF_8);
        String previous = readOptional(switchesFile);
        YamlConfiguration switches = parse(previous);
        if (change != null) {
            Loaded seen = active.get();
            if (!seen.yaml().equals(text) || !seen.switches().equals(previous))
                throw new IllegalStateException("磁盘配置已修改，请先执行 /wc reload");
            String key = String.join(String.valueOf((char)31),"worlds",change.world(),change.group(),change.id());
            switches.set(key,change.value());
            if (change.value()==null) {
                String sep=String.valueOf((char)31);
                String worldKey="worlds"+sep+change.world();
                for(String part:List.of(worldKey+sep+change.group(),worldKey,"worlds")) {
                    var node=switches.getConfigurationSection(part);
                    if(node!=null && node.getKeys(false).isEmpty()) switches.set(part,null);
                }
            }
        }
        RuleBook result = RuleBook.load(parse(text), switches);
        if (change == null) return new Loaded(result,text,previous);
        String out = switches.saveToString();
        saveSwitches(out);
        return new Loaded(result,text,out);
    }
    private void saveSwitches(String out) throws IOException {
        Path tmp = Files.createTempFile(switchesFile.getParent(),"gui-switches-",".tmp");
        try {
            Files.writeString(tmp,out,StandardCharsets.UTF_8);
            try { Files.move(tmp,switchesFile,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING); }
            catch (AtomicMoveNotSupportedException ignored) { Files.move(tmp,switchesFile,StandardCopyOption.REPLACE_EXISTING); }
        } finally { Files.deleteIfExists(tmp); }
    }
    void toggle(Player player,String world,RuleBook.Row row,boolean reset) {
        if (row != null) load(player, new Change(world,row.group(),row.spec().id(), reset ? null : !row.active()));
    }
    void reload(CommandSender sender) { load(sender,null); }
    private void load(CommandSender sender, Change change) {
        if (loading) { sender.sendMessage("上一次规则更新仍在处理，请稍后再试。"); return; }
        loading = true;
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            try {
                Loaded next = read(change);
                Bukkit.getScheduler().runTask(this, () -> {
                    Loaded previous = active.get();
                    try {
                        structureModule.prepare(next.book());
                        contexts.update(next.book());
                        active.set(next);

                        Bukkit.getWorlds().forEach(this::applyWorld);
                        blockModule.afterReload();
                        mobModule.refresh();
                        menus.refresh();
                        sender.sendMessage("§aWorldControl 规则已生效。");
                    } catch (RuntimeException error) {
                        active.set(previous);
                        getLogger().log(java.util.logging.Level.WARNING,"重载提交失败，恢复原规则",error);
                        sender.sendMessage("§c规则提交失败，已恢复旧版本。 " + error.getMessage());
                        try {
                            structureModule.prepare(previous.book());
                            contexts.update(previous.book());
                            Bukkit.getWorlds().forEach(this::applyWorld);
                            blockModule.afterReload();
                            mobModule.refresh();
                        } catch (RuntimeException rollback) {
                            getLogger().log(java.util.logging.Level.SEVERE,"恢复世界参数时遇到错误",rollback);
                        }
                        if(change!=null && !previous.switches().equals(next.switches())) {
                            Bukkit.getScheduler().runTaskAsynchronously(this,()->{
                                try {
                                    if (readOptional(switchesFile).equals(next.switches())) saveSwitches(previous.switches());
                                } catch(IOException ex){getLogger().warning("恢复 switches.yml 失败 " + ex);}
                                finally { if(isEnabled()) Bukkit.getScheduler().runTask(this,()->loading=false); }
                            });
                            return;
                        }
                    }
                    loading=false;
                });
            } catch (Exception failure) {
                if (isEnabled()) Bukkit.getScheduler().runTask(this, () -> {
                    loading = false;
                    sender.sendMessage("§c配置未生效，沿用原规则。 " + failure.getMessage());
                    getLogger().warning("配置未生效：" + failure);
                });
            }
        });
    }
    @Override public boolean onCommand(CommandSender sender,Command cmd,String label,String[] args) {
        if (!sender.hasPermission("worldcontrol.admin")) { sender.sendMessage("缺少 worldcontrol.admin 权限。"); return true; }
        String action = args.length == 0 ? "help" : args[0].toLowerCase(Locale.ROOT);
        String world = args.length > 1 ? args[1] : sender instanceof Player p ? p.getWorld().getName() : null;
        if ((action.equals("gui") || action.equals("status")) && args.length>2) world=String.join(" ",Arrays.copyOfRange(args,1,args.length));
        switch(action) {
            case "reload" -> reload(sender);
            case "status" -> {
                if (world == null) { sender.sendMessage("/wc status <世界>"); break; }
                if (Bukkit.getWorld(world) == null && !book().names().contains(world)) { sender.sendMessage("未知世界 " + world); break; }
                sender.sendMessage("WorldControl · " + world + " · 已启用/已配置 · " + view(world).summary());
            }
            case "gui" -> {
                if (!(sender instanceof Player p)) { sender.sendMessage("GUI 需要玩家。"); break; }
                if(args.length == 1) menus.worlds(p,0);
                else if (Bukkit.getWorld(world) != null || book().names().contains(world)) menus.panel(p,world,"blocks",0,"");
                else sender.sendMessage("未知世界 " + world);
            }
            case "wand" -> { if (sender instanceof Player p) menus.giveWand(p); else sender.sendMessage("法杖需要玩家。"); }
            case "debug" -> trace.command(sender,args);
            case "retro" -> blockModule.retro(sender, Arrays.copyOfRange(args,1,args.length));
            case "structure" -> structureModule.command(sender,args);
            default -> sender.sendMessage("/wc gui [世界]  |  /wc status <世界>  |  /wc reload\n/wc wand  |  /wc debug [on|off|世界 x y z|entity UUID]\n/wc retro <世界> [规则|all|status|cancel]  |  /wc structure");
        }
        return true;
    }
    @Override public List<String> onTabComplete(CommandSender sender,Command cmd,String alias,String[] args) {
        if (!sender.hasPermission("worldcontrol.admin") || args.length == 0) return List.of();
        Collection<String> items = List.of();
        if (args.length == 1) items = List.of("reload","status","gui","wand","debug","retro","structure","help");
        else if (args.length == 2) {
            var names = new TreeSet<>(book().names());
            Bukkit.getWorlds().forEach(w -> names.add(w.getName()));
            switch(args[0].toLowerCase(Locale.ROOT)) {
                case "status","gui","retro" -> items = names;
                case "debug" -> { names.addAll(List.of("entity","on","off")); items = names; }
            }
        }
        String prefix = args[args.length-1].toLowerCase(Locale.ROOT);
        return items.stream().filter(s -> s.toLowerCase(Locale.ROOT).startsWith(prefix)).toList();
    }
}
