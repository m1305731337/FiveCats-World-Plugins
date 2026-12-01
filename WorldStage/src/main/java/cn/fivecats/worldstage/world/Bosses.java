package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.boss.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.*;
import org.bukkit.persistence.PersistentDataType;
import java.time.*;
import java.util.*;

final class Bosses {
    record Boss(EntityType type,int stage,String name,double health,int life,List<String> rewards,List<String> ranking,
                String world,List<Integer> coords,List<Set<Integer>> schedule){}
    final Map<String,Boss> specs=new HashMap<>();
    final NamespacedKey tag,expiry;
    final WorldStagePlugin host;
    final Map<UUID,BossBar> bars=new HashMap<>();
    final Map<UUID,Map<UUID,Double>> damage=new HashMap<>();
    final Set<UUID> tracked=new HashSet<>();
    long lastMinute=-1;
    Bosses(WorldStagePlugin h,ConfigurationSection sec) {
        host=h;tag=new NamespacedKey(h,"boss");expiry=new NamespacedKey(h,"boss_expiry");
        for(String id:sec.getKeys(false)){
            var s=Rules.section(sec,id);var coords=s.getIntegerList("position");var cron=s.getString("cron","");
            if(!cron.isBlank()&&(coords.size()!=3||s.getString("world","").isBlank()))throw Rules.error(s,"position","定时刷新需要 world 与 position");
            specs.put(id,new Boss(Rules.entity(s.getString("type","")),Rules.integer(s,"stage",1,1,Integer.MAX_VALUE),
            s.getString("name",id),Rules.number(s,"health",100,1,1024),Rules.integer(s,"lifetime-seconds",900,1,604800),
            Rules.strings(s,"rewards"),Rules.strings(s,"rank-rewards"),s.getString("world",""),coords,cron.isBlank()?List.of():schedule(cron)));
        }
    }
    private static List<Set<Integer>> schedule(String expr){
        int[][] ranges={{0,59},{0,23},{1,31},{1,12},{0,6}};String[] fields=expr.trim().split("\\s+");
        if(fields.length!=5)throw new IllegalArgumentException("BOSS cron 需要五段，星期日为 0");
        List<Set<Integer>> all=new ArrayList<>();
        for(int i=0;i<5;i++){
            Set<Integer> field=new HashSet<>();
            for(String part:fields[i].split(",")){
                String[] step=part.split("/",-1);int by=step.length==2?Integer.parseInt(step[1]):1;if(by<1||step.length>2)throw new IllegalArgumentException("非法 cron "+expr);
                String[] ends=step[0].split("-",-1);boolean star=step[0].equals("*");int lo=star?ranges[i][0]:Integer.parseInt(ends[0]);
                int hi=star?ranges[i][1]:ends.length==2?Integer.parseInt(ends[1]):lo;
                if(ends.length>2||lo<ranges[i][0]||hi>ranges[i][1]||lo>hi)throw new IllegalArgumentException("非法 cron "+expr);
                for(int n=lo;n<=hi;n+=by)field.add(n);
            }
            all.add(Set.copyOf(field));
        }return List.copyOf(all);
    }
    void spawn(String id,Location location){
        Boss b=specs.get(id);if(b==null||host.stage()<b.stage||!host.controls(location.getWorld()))throw new IllegalArgumentException("未解锁或未定义的 BOSS "+id);
        if(!location.getWorld().getWorldBorder().isInside(location))throw new IllegalArgumentException("BOSS 坐标越界");
        var e=(LivingEntity)location.getWorld().spawnEntity(location,b.type);
        var attr=e.getAttribute(Attribute.MAX_HEALTH);if(attr!=null){attr.setBaseValue(b.health);e.setHealth(attr.getValue());}
        e.setCustomName(b.name);e.setCustomNameVisible(true);e.setRemoveWhenFarAway(false);e.setPersistent(true);
        e.getPersistentDataContainer().set(tag,PersistentDataType.STRING,id);
        e.getPersistentDataContainer().set(expiry,PersistentDataType.LONG,System.currentTimeMillis()+1000L*b.life);
        track(e);new WorldBossSpawnEvent(id,e).callEvent();Bukkit.broadcastMessage(b.name+" 已现身");
    }
    void track(Entity e){if(e.getPersistentDataContainer().has(tag))tracked.add(e.getUniqueId());}
    void hit(LivingEntity boss, Player player,double amount){
        if(!boss.getPersistentDataContainer().has(tag))return;
        damage.computeIfAbsent(boss.getUniqueId(),none->new HashMap<>()).merge(player.getUniqueId(),Math.min(boss.getHealth(),amount),Double::sum);
    }
    void killed(LivingEntity e){
        String id=e.getPersistentDataContainer().get(tag,PersistentDataType.STRING);if(id==null)return;
        var b=specs.get(id);var p=e.getKiller();
        new WorldBossDeathEvent(id,e).callEvent();
        if(p!=null)host.record("boss",id,1,p.getUniqueId());
        if(b!=null){
            if(p!=null)for(String cmd:b.rewards)Bukkit.dispatchCommand(Bukkit.getConsoleSender(),cmd.replace("{player}",p.getName()));
            var entries=damage.getOrDefault(e.getUniqueId(),Map.of()).entrySet().stream().sorted(Map.Entry.<UUID,Double>comparingByValue().reversed()).toList();
            for(int i=0;i<Math.min(entries.size(),b.ranking.size());i++){
                var participant=Bukkit.getOfflinePlayer(entries.get(i).getKey());
                if(participant.getName()!=null)Bukkit.dispatchCommand(Bukkit.getConsoleSender(),b.ranking.get(i).replace("{player}",participant.getName()).replace("{rank}",String.valueOf(i+1)));
            }
        }
        damage.remove(e.getUniqueId());remove(e.getUniqueId());
    }
    void remove(UUID id){tracked.remove(id);var bar=bars.remove(id);if(bar!=null)bar.removeAll();}
    void close(){bars.values().forEach(BossBar::removeAll);bars.clear();}
    void tick(){
        for(UUID uid:List.copyOf(tracked)){
            if(!(Bukkit.getEntity(uid) instanceof LivingEntity e)||!host.controls(e.getWorld())){remove(uid);continue;}
            if(e.getPersistentDataContainer().getOrDefault(expiry,PersistentDataType.LONG,Long.MAX_VALUE)<System.currentTimeMillis()){e.remove();remove(uid);damage.remove(uid);continue;}
            var bar=bars.computeIfAbsent(uid,ignored->Bukkit.createBossBar(Objects.toString(e.getCustomName(),e.getName()),BarColor.RED,BarStyle.SOLID));
            var hp=e.getAttribute(Attribute.MAX_HEALTH);if(hp!=null)bar.setProgress(Math.clamp(e.getHealth()/hp.getValue(),0,1));
            for(Player p:bar.getPlayers())if(!p.getWorld().equals(e.getWorld()))bar.removePlayer(p);
            for(Player p:e.getWorld().getPlayers())if(!bar.getPlayers().contains(p))bar.addPlayer(p);
        }
        long minute=System.currentTimeMillis()/60000;if(minute==lastMinute)return;lastMinute=minute;
        var now=ZonedDateTime.now();int[] parts={now.getMinute(),now.getHour(),now.getDayOfMonth(),now.getMonthValue(),now.getDayOfWeek().getValue()%7};
        for(var entry:specs.entrySet()){
            var boss=entry.getValue();var w=Bukkit.getWorld(boss.world);
            if(boss.schedule.isEmpty()||host.stage()<boss.stage||w==null||!host.controls(w))continue;
            boolean match=true;for(int i=0;i<5;i++)if(!boss.schedule.get(i).contains(parts[i]))match=false;
            if(match)host.once("boss:"+w.getUID()+":"+entry.getKey()+":"+minute,new UUID(0,0),first->{
                if(first&&host.controls(w)&&host.stage()>=boss.stage)spawn(entry.getKey(),new Location(w,boss.coords.get(0)+.5,boss.coords.get(1),boss.coords.get(2)+.5));});
        }
    }
}
