package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.*;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.persistence.PersistentDataType;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

final class MobRules {
    record Band(double density,double elite,Set<EntityType> deny){}
    final WorldStagePlugin host;
    final Map<Integer,double[]> scaling=new HashMap<>();
    final Map<Integer,Double> natural=new HashMap<>();
    final Map<String,Double> qualityWeights=new LinkedHashMap<>();
    final Map<String,String> weatherCmd=new HashMap<>();
    final Map<String,Double> weatherChance=new HashMap<>();
    final int playerCap,affixMin,affixMax,levelSpread,eliteCap,startHour,endHour;final double ownerRadius;final boolean scaleLevels;
    final Map<EntityType,Integer> unlock=new EnumMap<>(EntityType.class);
    final Map<EntityType,Double> weight=new EnumMap<>(EntityType.class);
    final Map<EntityType,EntityType> substitutes=new EnumMap<>(EntityType.class);
    final Set<EntityType> blacklist=EnumSet.noneOf(EntityType.class);
    final Map<NamespacedKey,Map<EntityType,Double>> biomes=new HashMap<>();
    final NavigableMap<Double,Band> rings=new TreeMap<>();
    final EnumSet<CreatureSpawnEvent.SpawnReason> reasons=EnumSet.noneOf(CreatureSpawnEvent.SpawnReason.class);
    final Map<SpawnCategory,Integer> categoryCap=new EnumMap<>(SpawnCategory.class);
    final boolean whitelist,blacklistFirst;
    final int raidStage,globalCap;
    final double day,night,rain,storm,hp,damage;
    final NamespacedKey exemption,level,quality,affixes,eliteBand;
    MobRules(WorldStagePlugin h,ConfigurationSection y) {
        host=h;String mode=y.getString("mode","whitelist");
        if(!Set.of("whitelist","blacklist").contains(mode)) throw Rules.error(y,"mode","whitelist / blacklist");
        whitelist=mode.equals("whitelist");
        blacklistFirst=y.getBoolean("blacklist-first",true);
        for(String v:Rules.strings(y,"control-reasons")) reasons.add(CreatureSpawnEvent.SpawnReason.valueOf(v));
        var stages=Rules.section(y,"unlock");
        for(String stage:stages.getKeys(false)) for(String v:Rules.strings(stages,stage)){
            if(unlock.put(Rules.entity(v),Rules.stageKey(stage))!=null) throw Rules.error(stages,stage,"重复配置 "+v);
        }
        for(String v:Rules.strings(y,"blacklist")) blacklist.add(Rules.entity(v));
        for(EntityType t:blacklist) if(unlock.containsKey(t)) throw Rules.error(y,"blacklist","与解锁表冲突 "+t);
        var weights=Rules.section(y,"weights");
        for(String k:weights.getKeys(false)) weight.put(Rules.entity(k),Rules.number(weights,k,1,0,1));
        var sub=Rules.section(y,"spawner-replacements");
        for(String k:sub.getKeys(false)) substitutes.put(Rules.entity(k),Rules.entity(sub.getString(k,"")));
        var bc=Rules.section(y,"biomes");
        for(String k:bc.getKeys(false)) {
            var key=Rules.key(k);
            if(Registry.BIOME.get(key)==null) throw Rules.error(bc,k,"未知群系");
            var sec=Rules.section(bc,k); var table=new EnumMap<EntityType,Double>(EntityType.class);
            for(String t:sec.getKeys(false)) table.put(Rules.entity(t),Rules.number(sec,t,1,0,1));
            biomes.put(key,Map.copyOf(table));
        }
        var rs=Rules.section(y,"rings");
        for(String k:rs.getKeys(false)) {
            double radius=Double.parseDouble(k); if(!Double.isFinite(radius)||radius<0) throw Rules.error(rs,k,"无效半径");
            var sec=Rules.section(rs,k); Set<EntityType> ban=EnumSet.noneOf(EntityType.class);
            for(String t:Rules.strings(sec,"deny")) ban.add(Rules.entity(t));
            rings.put(radius,new Band(Rules.number(sec,"density",1,0,1),Rules.number(sec,"elite",0,0,1),ban));
        }
        rings.putIfAbsent(0d,new Band(1,0,Set.of()));
        var caps=Rules.section(y,"caps");
        playerCap=Rules.integer(caps,"per-player",0,0,10000);ownerRadius=Rules.number(caps,"player-radius",96,1,256);
        globalCap=Rules.integer(caps,"total",0,0,1000000);
        var cats=Rules.section(caps,"categories");
        for(String k:cats.getKeys(false)) categoryCap.put(SpawnCategory.valueOf(k),Rules.integer(cats,k,0,0,1000000));
        var weather=Rules.section(y,"weather");
        day=Rules.number(weather,"day",1,0,1);night=Rules.number(weather,"night",1,0,1);
        rain=Rules.number(weather,"rain",1,0,1);storm=Rules.number(weather,"thunder",1,0,1);
        raidStage=Rules.integer(y,"raid-stage",1,1,Integer.MAX_VALUE);
        var scal=Rules.section(y,"scaling");
        scaleLevels=scal.getBoolean("write-level",false);levelSpread=Rules.integer(scal,"level-spread",5,0,100);
        var scalStages=Rules.section(scal,"stages");
        for(String k:scalStages.getKeys(false)){var row=Rules.section(scalStages,k);scaling.put(Rules.stageKey(k),new double[]{Rules.number(row,"health",1,.01,100),Rules.number(row,"attack",1,.01,100)});}
        var freq=Rules.section(y,"natural-rate");for(String k:freq.getKeys(false))natural.put(Rules.stageKey(k),Rules.number(freq,k,1,0,1));
        var el=Rules.section(y,"elites");eliteCap=Rules.integer(el,"per-ring-cap",0,0,10000);
        affixMin=Rules.integer(el,"min-affixes",1,0,99);affixMax=Rules.integer(el,"max-affixes",1,affixMin,99);
        startHour=Rules.integer(el,"start-hour",0,0,23);endHour=Rules.integer(el,"end-hour",23,0,23);
        var qq=Rules.section(el,"quality");double sum=0;
        for(String k:qq.getKeys(false)){double weight=Rules.number(qq,k,1,0,1);sum+=weight;qualityWeights.put(k,weight);}
        if(Math.abs(sum-1)>.000001)throw Rules.error(el,"quality","概率合计必须为 1");
        var effects=Rules.section(y,"weather-spawns");
        for(String k:effects.getKeys(false)){if(!Set.of("day","night","rain","thunder").contains(k))throw Rules.error(effects,k,"未知天气");
            var row=Rules.section(effects,k);weatherCmd.put(k,row.getString("command",""));weatherChance.put(k,Rules.number(row,"chance",0,0,1));}
        eliteBand=new NamespacedKey(h,"elite_band");
        hp=Rules.number(y,"elite-health-multiplier",1,0.01,100); damage=Rules.number(y,"elite-damage-multiplier",1,0.01,100);
        exemption=new NamespacedKey(h,"horde_exempt");level=new NamespacedKey(h,"level");quality=new NamespacedKey(h,"quality");affixes=new NamespacedKey(h,"affixes");
    }
    boolean allowed(EntityType t,int stage){
        boolean listed=unlock.getOrDefault(t,Integer.MAX_VALUE)<=stage;
        if(blacklistFirst && blacklist.contains(t)) return false;
        return whitelist?listed:!blacklist.contains(t);
    }
    Set<EntityType> table(int stage){
        var set=EnumSet.noneOf(EntityType.class);
        for(var t:EntityType.values()) if(t.isAlive()&&t.isSpawnable()&&allowed(t,stage))set.add(t);
        return Collections.unmodifiableSet(set);
    }
    Player nearest(Location l){
        Player closest=null;double best=Double.MAX_VALUE;
        for(Player p:l.getWorld().getNearbyPlayers(l,ownerRadius)){
            if(p.getGameMode()==GameMode.SPECTATOR)continue;double d=p.getLocation().distanceSquared(l);if(d<best){best=d;closest=p;}
        }return closest;
    }
    void filter(CreatureSpawnEvent e,int stage, Map<SpawnCategory,Integer> counts,Map<UUID,Integer> owners,Map<String,Integer> eliteCounts) {
        var entity=e.getEntity();var w=entity.getWorld();var loc=e.getLocation();
        if(!reasons.contains(e.getSpawnReason())||entity.getPersistentDataContainer().has(exemption,PersistentDataType.BYTE))return;
        var type=e.getEntityType();
        if(!allowed(type,stage)){
            e.setCancelled(true);
            var sub=substitutes.get(type);
            if(e.getSpawnReason()==CreatureSpawnEvent.SpawnReason.SPAWNER && sub!=null && allowed(sub,stage)) {
                var mob=sub.getEntityClass();
                if(mob!=null && LivingEntity.class.isAssignableFrom(mob)) w.spawn(loc,mob.asSubclass(LivingEntity.class),CreatureSpawnEvent.SpawnReason.SPAWNER,true,null);
            }
            return;
        }
        int cap=categoryCap.getOrDefault(entity.getSpawnCategory(),0);
        if((globalCap>0 && counts.values().stream().mapToInt(i->i).sum()>=globalCap)||
            (cap>0 && counts.getOrDefault(entity.getSpawnCategory(),0)>=cap)){ e.setCancelled(true);return; }
        var center=w.getWorldBorder().getCenter();
                var ring=rings.floorEntry(Math.max(Math.abs(loc.getX()-center.getX()),Math.abs(loc.getZ()-center.getZ())));var band=ring.getValue();
        var near=(playerCap>0||scaleLevels)?nearest(loc):null;
        if(playerCap>0&&near!=null&&owners.getOrDefault(near.getUniqueId(),0)>=playerCap){e.setCancelled(true);return;}
        double chance=weight.getOrDefault(type,1d);
        if(!biomes.isEmpty()) chance=biomes.getOrDefault(loc.getBlock().getBiome().getKey(),Map.of()).getOrDefault(type,chance);
        if(e.getSpawnReason()==CreatureSpawnEvent.SpawnReason.NATURAL)chance*=natural.getOrDefault(stage,1d);
        chance*=host.playModule().spawnMultiplier(w)*band.density()*(w.isThundering()?storm:w.hasStorm()?rain:w.isDayTime()?day:night);
        var rand=ThreadLocalRandom.current();
        if(band.deny().contains(type)||rand.nextDouble()>=chance){e.setCancelled(true);return;}
        String weather=w.isThundering()?"thunder":w.hasStorm()?"rain":w.isDayTime()?"day":"night";
        if(weatherCmd.containsKey(weather)&&rand.nextDouble()<weatherChance.get(weather)){
            String cmd=weatherCmd.get(weather).replace("{world}",w.getName()).replace("{x}",Integer.toString(loc.getBlockX())).replace("{y}",Integer.toString(loc.getBlockY())).replace("{z}",Integer.toString(loc.getBlockZ()));
            Bukkit.getScheduler().runTask(host,()->{if(entity.isValid()&&!cmd.isBlank())Bukkit.dispatchCommand(Bukkit.getConsoleSender(),cmd);});
        }
        if(scaleLevels&&near!=null)entity.getPersistentDataContainer().set(level,PersistentDataType.INTEGER,Math.max(1,host.level(near)+rand.nextInt(-levelSpread,levelSpread+1)));
        var factors=scaling.get(stage);if(factors!=null){scale(entity,factors[0],factors[1]);}
        int hour=java.time.LocalTime.now().getHour();boolean inWindow=startHour<=endHour?hour>=startHour&&hour<=endHour:hour>=startHour||hour<=endHour;
        String ringKey=w.getUID()+"/"+ring.getKey();
        if(!inWindow||(eliteCap>0&&eliteCounts.getOrDefault(ringKey,0)>=eliteCap)||rand.nextDouble()>=Math.min(1,band.elite()*host.playModule().eliteMultiplier(w)))return;
        var data=entity.getPersistentDataContainer();
        if(!data.has(level))data.set(level,PersistentDataType.INTEGER,stage);
        data.set(eliteBand,PersistentDataType.STRING,ringKey);
        double roll=rand.nextDouble();for(var q:qualityWeights.entrySet()){roll-=q.getValue();if(roll<=0){data.set(quality,PersistentDataType.STRING,q.getKey());break;}}
        data.set(affixes,PersistentDataType.INTEGER,rand.nextInt(affixMin,affixMax+1));
        scale(entity,hp,damage);
    }
    private static void scale(LivingEntity entity,double hp,double damage){
        var health=entity.getAttribute(Attribute.MAX_HEALTH);
        if(health!=null){ health.setBaseValue(Math.min(1024,health.getBaseValue()*hp));entity.setHealth(health.getValue()); }
        var attack=entity.getAttribute(Attribute.ATTACK_DAMAGE);
        if(attack!=null) attack.setBaseValue(Math.min(2048,attack.getBaseValue()*damage));
    }
}
