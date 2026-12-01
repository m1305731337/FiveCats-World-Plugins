package dev.worldcontrol;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;

/** Built only on demand for /wc debug; no inspection work runs in hot event handlers. */
final class RuleInspection {
    private RuleInspection() { }
    static void at(WorldControl plugin, CommandSender sender, String name,TraceLog.Pos pos, Entity entity) {
        World world=Bukkit.getWorld(name);
        if(world==null || pos.y()<world.getMinHeight() || pos.y()>=world.getMaxHeight()
            || !world.isChunkLoaded(pos.x()>>4,pos.z()>>4)) {
            sender.sendMessage("坐标在未加载区块或世界高度范围外，仅查询已记录的事件。");
            return;
        }
        Block b=world.getBlockAt(pos.x(),pos.y(),pos.z());
        var view=plugin.view(name);
        sender.sendMessage("目标 " + b.getType().getKey() + " · " + b.getBiome().getKey() + " · 光照 " + b.getLightLevel());
        List<String> details=new ArrayList<>();
        Player actor=sender instanceof Player p?p:null;
        for(var entry:view.blocks().kinds.entrySet()) {
            if (entry.getKey()==BlocksRule.Kind.UPDATE || entry.getKey()==BlocksRule.Kind.RETRO || entry.getKey()==BlocksRule.Kind.VEIN) continue;
            explain(entry.getKey().name(),entry.getValue(),b,actor,details);
        }
        for(var entry:view.blocks().updates.entrySet()) explain(entry.getKey().name(),entry.getValue(),b,actor,details);
        for(var structure:world.getStructures(pos.x()>>4,pos.z()>>4)) {
            if(!structure.getBoundingBox().contains(pos.x(),pos.y(),pos.z())) continue;
            String id=structure.getStructure().getKey().toString();
            for(var entry:view.structures().chain(id,"placement"))
                details.add(id + " · " + entry.id() + "（遗迹起点生成时判定）");
        }
        if(entity!=null) {
            var type=entity.getType().getKey().toString();
            String reason=Structures.source(entity)!=null?"STRUCTURE":entity.getEntitySpawnReason()==null?"DEFAULT":entity.getEntitySpawnReason().name();
            reason=entity.getPersistentDataContainer().getOrDefault(MobsProfile.tag("generated"),org.bukkit.persistence.PersistentDataType.STRING,reason);
            sender.sendMessage("实体 " + type + " · " + reason + " · " + entity.getUniqueId());
            describeMob(view,entity,reason,details);
        }
        if(details.isEmpty()) sender.sendMessage("当前目标没有匹配的配置候选。");
        else {
            details.stream().limit(20).forEach(sender::sendMessage);
            if(details.size()>20) sender.sendMessage("另有 " + (details.size()-20) + " 条候选，请用 GUI 搜索规则 ID。");
        }
    }
    private static void explain(String action,Blocks.Index index,Block b,Player actor,List<String> out) {
        for(BlocksRule r:index.get(b.getType())) {
            String match;
            if(!r.context(b.getY(),b.getWorld().getEnvironment())) match="跳过：高度或维度";
            else if(r.needsBiome()&&!r.biome(b.getBiome())) match="跳过：群系";
            else if(r.needPlayer && actor==null) match="需要玩家权限、队伍或模式";
            else if(!r.permitsPlayer(actor)) match="跳过：操作者条件";
            else if(r.direction!=BlocksRule.Direction.ANY) match="仅 "+r.direction;
            else match="位置条件相符";
            out.add(action + " · " + r.id + " · " + match);
        }
    }
    private static void describeMob(RuleBook.View view,Entity entity,String reason,List<String> details) {
        for(MobsRules.Kind kind:MobsRules.Kind.values()) for(MobsRules.Rule r:view.mobs().chain(kind,entity.getType())) {
            boolean match=r.filter().matches(entity.getLocation(),reason,Structures.source(entity));
            details.add(kind + " · " + r.id() + (match?" · 位置与来源条件相符":" · 跳过：区域、来源、群系或光照等条件"));
        }
    }
}