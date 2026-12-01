package dev.worldcontrol;

import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

final class TraceLog {
    record Pos(int x,int y,int z) { }
    private record Hit(String world,Pos pos,String rule,String detail) { }
    private final ArrayDeque<Hit> recent = new ArrayDeque<>();
    private final WorldControl plugin;
    private volatile boolean enabled;
    private long second;
    private int emitted;
    TraceLog(WorldControl plugin) { this.plugin = plugin; }
    boolean enabled() { return enabled; }
    synchronized void record(String world,Pos pos,String rule,String detail) {
        if (!enabled) return;
        if (recent.size() == 1024) recent.removeFirst();
        recent.addLast(new Hit(world,pos,rule,detail));
        long now = System.currentTimeMillis()/1000;
        if (now != second) { emitted = 0; second = now; }
        if (emitted++ < 20) plugin.getLogger().info("[匹配] " + world + " " + (pos == null ? "" : pos) + " " + rule + " · " + detail);
    }
    synchronized void command(CommandSender sender,String[] args) {
        if (args.length == 1 || args.length == 2 && Set.of("on","off").contains(args[1])) {
            enabled = args.length == 1 ? !enabled : args[1].equals("on");
            if (!enabled) recent.clear();
            sender.sendMessage("规则命中日志 " + (enabled ? "已开启（控制台限 20 条/秒，保留最近 1024 条）" : "已关闭"));
            return;
        }
        try {
            String world;
            Pos pos;
            Entity inspected=null;
            if (args.length == 3 && args[1].equalsIgnoreCase("entity")) {
                Entity entity = Bukkit.getEntity(UUID.fromString(args[2]));
                if (entity == null) { sender.sendMessage("未找到已加载的实体。"); return; }
                inspected=entity;
                Location loc = entity.getLocation();
                world = loc.getWorld().getName();
                pos = new Pos(loc.getBlockX(),loc.getBlockY(),loc.getBlockZ());
            } else if (args.length == 5 || args.length == 4 && sender instanceof Player) {
                int i = args.length == 5 ? 2 : 1;
                world = args.length == 5 ? args[1] : ((Player)sender).getWorld().getName();
                pos = new Pos(Integer.parseInt(args[i]),Integer.parseInt(args[i+1]),Integer.parseInt(args[i+2]));
            } else { usage(sender); return; }
            if (!enabled) { enabled = true; sender.sendMessage("已开启命中日志。从现在起记录事件。"); }
            RuleInspection.at(plugin,sender,world,pos,inspected);
            sender.sendMessage("查询 " + world + " (" + pos.x + ", " + pos.y + ", " + pos.z + ") 最近的实际命中");
            var found = recent.stream().filter(h -> world.equals(h.world) && pos.equals(h.pos)).toList();
            if (found.isEmpty()) sender.sendMessage("暂无命中记录。请在该位置重现操作，再运行此命令。");
            else found.stream().skip(Math.max(0,found.size()-12)).forEach(h -> sender.sendMessage(h.rule + " → " + h.detail));
        } catch (IllegalArgumentException e) { usage(sender); }
    }
    private static void usage(CommandSender s) { s.sendMessage("/wc debug [on|off|世界 x y z|entity 实体UUID]"); }
}
