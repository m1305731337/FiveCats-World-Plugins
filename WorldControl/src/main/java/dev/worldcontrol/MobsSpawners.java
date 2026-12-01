package dev.worldcontrol;

import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.persistence.*;
import org.bukkit.spawner.TrialSpawnerConfiguration;
import com.destroystokyo.paper.event.entity.PreSpawnerSpawnEvent;
import java.util.*;
import static dev.worldcontrol.MobsRules.*;
import static dev.worldcontrol.MobsProfile.tag;

final class MobsSpawners implements Listener {
    static final class Standard {
        final int min,max,count,range,limit,kills; final Material exhausted;
        final boolean enabled,eggs,silk; final String label;
        boolean tuned(){return min>=0 || max>=0 || count>=0 || range>=0;}
        Standard(ConfigurationSection s) {
            min=integer(s,"min-delay",-1,1,32767); max=integer(s,"max-delay",-1,Math.max(1,min),32767);
            count=integer(s,"count",-1,1,128); range=integer(s,"range",-1,0,32);
            limit=integer(s,"total-spawns",-1,0,Integer.MAX_VALUE); kills=integer(s,"total-kills",-1,0,Integer.MAX_VALUE);
            String action=s.getString("on-exhausted","disable");
            exhausted=action.equalsIgnoreCase("disable")?null:material(action.equalsIgnoreCase("destroy")?"air":action);
            if(exhausted!=null && (!exhausted.isBlock() || exhausted==Material.SPAWNER)) throw new IllegalArgumentException("on-exhausted 需要 disable、destroy 或其他方块 ID");
            enabled=bool(s,"allow",true); eggs=bool(s,"allow-type-change",true); silk=bool(s,"silk-touch",false); label=s.getString("label");
        }
    }
    record Group(EntityType type,int count) {}
    record Wave(List<Group> composition,int count) {
        EntityType at(int index) {
            for(Group group:composition) {if(index<group.count)return group.type;index-=group.count;}
            return composition.getLast().type;
        }
    }
    static final class Trial {
        final List<Wave> waves=new ArrayList<>();
        final int total,simult,interval,range,minPlayers;
        final boolean enabled,waitForClear;
        final Map<org.bukkit.loot.LootTable,Integer> rewards=new LinkedHashMap<>();
        final String rewardPermission;
        Trial(ConfigurationSection s) {
            if(s.contains("waves")) {
                if(!(s.get("waves") instanceof List<?> list) || list.isEmpty()) throw new IllegalArgumentException("waves 需要非空列表");
                for(Object obj:list) {
                    if(!(obj instanceof Map<?,?> map)) throw new IllegalArgumentException("waves 的每项需要键值映射");
                    List<Group> groups=new ArrayList<>();
                    if(map.get("composition") instanceof Map<?,?> composition) {
                        for(var entry:composition.entrySet())groups.add(group(entry.getKey(),entry.getValue()));
                    } else groups.add(group(map.get("entity"),map.get("count")));
                    if(groups.isEmpty())throw new IllegalArgumentException("每波至少包含一种生物");
                    waves.add(new Wave(List.copyOf(groups),groups.stream().mapToInt(Group::count).sum()));
                }
            }
            int n=0; for(Wave w:waves) n=Math.addExact(n,w.count);
            if(n>4096) throw new IllegalArgumentException("试炼总数上限 4096");
            total=n; simult=integer(s,"simultaneous",-1,1,128);interval=integer(s,"interval",-1,1,32767);
            range=integer(s,"range",-1,1,32);minPlayers=integer(s,"reward-min-players",0,0,128);
            rewardPermission=s.getString("reward-nearby-permission");
            enabled=bool(s,"allow",true);waitForClear=bool(s,"wait-for-clear",true);
            if(s.contains("reward-tables")) {
                var entries=section(s,"reward-tables");
                for(String k:entries.getKeys(false)) {
                    NamespacedKey key=NamespacedKey.fromString(k); var table=key==null?null:Bukkit.getLootTable(key);
                    if(table==null) throw new IllegalArgumentException("未知奖励表 "+k);
                    rewards.put(table,integer(entries,k,1,1,65535));
                }
            }
        }
        private Group group(Object id,Object count) {
            if(!(id instanceof String name) || !(count instanceof Integer n) || n<1 || n>256)
                throw new IllegalArgumentException("试炼波次需要生物 ID 和 1..256 数量");
            EntityType type=key(Registry.ENTITY_TYPE,name);
            if(type.getEntityClass()==null || !LivingEntity.class.isAssignableFrom(type.getEntityClass()) || type==EntityType.PLAYER)
                throw new IllegalArgumentException("试炼生物无效 "+name);
            return new Group(type,n);
        }
        EntityType at(int index) {
            for(Wave w:waves) { if(index<w.count) return w.at(index); index-=w.count; }
            return waves.isEmpty()?null:waves.getLast().at(Integer.MAX_VALUE);
        }
        boolean waveStarts(int index) {
            if(index<=0 || index>=total)return false;
            for(Wave w:waves) {index-=w.count;if(index==0)return true;if(index<0)return false;}
            return false;
        }
    }
    private final Mobs parent;
    private final Map<Location,TextDisplay> labels=new HashMap<>();
    private final Set<Location> managed=new HashSet<>();
    private String generation=UUID.randomUUID().toString();
    private final Set<Location> replacements=new HashSet<>();
    private final Map<Location,Kind> trackedTrials=new HashMap<>();
    MobsSpawners(Mobs parent){this.parent=parent;}

    void refresh() {
        generation=UUID.randomUUID().toString();
        for(TextDisplay d:labels.values()) if(d.isValid()) d.remove();
        labels.clear(); trackedTrials.clear();
    }
    void clear() {
        for(TextDisplay d:labels.values()) if(d.isValid()) d.remove();
        labels.clear(); trackedTrials.clear();
        for(Location l:List.copyOf(managed)) if(l.isChunkLoaded() && l.getBlock().getState(false) instanceof TileState tile) MobsOriginals.restore(tile);
        managed.clear();
    }
    void scan(Chunk chunk) {
        var rules=parent.rules(chunk.getWorld());
        if(!rules.has(Kind.SPAWNER) && !rules.has(Kind.TRIAL) && !marked(chunk)) return;
        for(BlockState tile:chunk.getTileEntities(b->b.getType()==Material.SPAWNER || b.getType()==Material.TRIAL_SPAWNER,false)) configure(tile);
    }
    static boolean marked(Chunk c) {return c.getPersistentDataContainer().has(tag("managed_spawners"));}
    private Rule standard(CreatureSpawner s) {
        return parent.find(Kind.SPAWNER,s.getSpawnedType(),s.getLocation(),"SPAWNER");
    }
    private Rule trial(TrialSpawner s) {
        var pdc=s.getPersistentDataContainer();
        var c=s.isOminous()?s.getOminousConfiguration():s.getNormalConfiguration();
        String marker=pdc.get(tag(s.isOminous()?"trial_original_o":"trial_original_n"),PersistentDataType.STRING);
        EntityType t=marker==null?c.getSpawnedType():Registry.ENTITY_TYPE.get(Objects.requireNonNull(NamespacedKey.fromString(marker)));
        return parent.find(Kind.TRIAL,t,s.getLocation(),"TRIAL_SPAWNER");
    }
    private static int read(TileState s,String key) {return s.getPersistentDataContainer().getOrDefault(tag(key),PersistentDataType.INTEGER,0);}
    private static void put(TileState s,String key,int value){s.getPersistentDataContainer().set(tag(key),PersistentDataType.INTEGER,value);}
    private static String identity(TileState s) {
        var data=s.getPersistentDataContainer();
        String id=data.get(tag("identity"),PersistentDataType.STRING);
        if(id==null) {id=UUID.randomUUID().toString();data.set(tag("identity"),PersistentDataType.STRING,id);}
        return id;
    }
    private static boolean spent(CreatureSpawner s,Standard rule) {
        return (rule.kills>=0 && read(s,"kills")>=rule.kills) || (rule.limit>=0 && read(s,"spawns")>=rule.limit);
    }
    private void configure(BlockState state) {
        if(state instanceof TileState tile && MobsOriginals.has(tile) && !generation.equals(tile.getPersistentDataContainer().get(tag("rules_generation"),PersistentDataType.STRING))) MobsOriginals.restore(tile);

        if(state instanceof CreatureSpawner s) {
            Rule r=standard(s); if(r==null) {label(s.getLocation(),null);MobsOriginals.restore(s);managed.remove(s.getLocation());return;}
            Standard rule=(Standard)r.value();
            if(rule.tuned()) remember(s);
            identity(s);
            // Setter preconditions require increasing max before min, or reducing min before max.
            int min=rule.min<0?s.getMinSpawnDelay():rule.min;
            int max=rule.max<0?Math.max(min,s.getMaxSpawnDelay()):rule.max;
            if(rule.min<0) min=Math.min(min,max);
            if(max>s.getMaxSpawnDelay()) s.setMaxSpawnDelay(max);
            if(min!=s.getMinSpawnDelay()) s.setMinSpawnDelay(min);
            if(max!=s.getMaxSpawnDelay()) s.setMaxSpawnDelay(max);
            if(rule.count>=0 && s.getSpawnCount()!=rule.count) s.setSpawnCount(rule.count);
            if(rule.range>=0 && s.getSpawnRange()!=rule.range) s.setSpawnRange(rule.range);
            if(s.getDelay()>max) s.setDelay(max);
            String id=identity(s);
            for(World w:Bukkit.getWorlds()) {
                var key=tag("pending_"+id); var store=w.getPersistentDataContainer();
                Integer pending=store.get(key,PersistentDataType.INTEGER);
                if(pending!=null) {put(s,"kills",read(s,"kills")+pending);store.remove(key);}
            }
            s.update(false,false);
            if(spent(s,rule) && rule.exhausted!=null) {
                Location loc=s.getLocation();label(loc,null);
                if(replacements.add(loc))parent.later(()->{
                    replacements.remove(loc);
                    if(!loc.isChunkLoaded() || !(loc.getBlock().getState(false) instanceof CreatureSpawner current) || !id.equals(identity(current)))return;
                    Rule match=standard(current);if(match==null)return;
                    Standard active=(Standard)match.value();
                    if(active.exhausted!=null && spent(current,active))loc.getBlock().setType(active.exhausted,false);
                });
                return;
            }
            String value=rule.label;
            if(value!=null) value=value.replace("{type}",s.getSpawnedType().getKey().toString()).replace("{spawns}",""+read(s,"spawns"))
                    .replace("{kills}",""+read(s,"kills")).replace("{remaining}",rule.limit<0?"∞":""+Math.max(0,rule.limit-read(s,"spawns")))
                    .replace("{warning}",spent(s,rule)?"已耗尽":"");
            label(s.getLocation(),value);
        } else if(state instanceof TrialSpawner s) configureTrial(s);
    }
    private void remember(TileState s) {
        MobsOriginals.remember(s); managed.add(s.getLocation());
        s.getPersistentDataContainer().set(tag("rules_generation"),PersistentDataType.STRING,generation);
    }
    private void configureTrial(TrialSpawner s) {
        Rule rule=trial(s); if(rule==null) {trackedTrials.remove(s.getLocation());MobsOriginals.restore(s);managed.remove(s.getLocation());return;}
        Trial t=(Trial)rule.value(); TrialSpawnerConfiguration c=s.isOminous()?s.getOminousConfiguration():s.getNormalConfiguration();
        if(!t.waves.isEmpty() || t.simult>0 || t.interval>0 || t.range>0 || !t.rewards.isEmpty())remember(s);
        var pdc=s.getPersistentDataContainer(); var marker=tag(s.isOminous()?"trial_original_o":"trial_original_n");
        if(!pdc.has(marker) && c.getSpawnedType()!=null) pdc.set(marker,PersistentDataType.STRING,c.getSpawnedType().getKey().toString());
        if(!t.waves.isEmpty()) {
            trackedTrials.put(s.getLocation(),Kind.TRIAL);parent.wake();
            var data=(org.bukkit.block.data.type.TrialSpawner)s.getBlockData();
            switch(data.getTrialSpawnerState()) {
                case COOLDOWN,WAITING_FOR_PLAYERS,INACTIVE -> put(s,"wave_index",0);
                default -> {}
            }
            int index=read(s,"wave_index");
            c.setBaseSpawnsBeforeCooldown(t.total);
            c.setAdditionalSpawnsBeforeCooldown(0);
            EntityType wanted=t.at(index);
            if(c.getSpawnedType()!=wanted) c.setSpawnedType(wanted);
        }
        if(t.simult>0) {c.setBaseSimultaneousEntities(t.simult);c.setAdditionalSimultaneousEntities(0);}
        if(t.interval>0) c.setDelay(t.interval);
        if(t.range>0) c.setSpawnRange(t.range);
        if(!t.rewards.isEmpty()) c.setPossibleRewards(t.rewards);
        identity(s); s.update(false,false);
    }
    boolean needsPulse(){return !labels.isEmpty() || !trackedTrials.isEmpty();}
    void pulse() {
        for(var it=labels.entrySet().iterator();it.hasNext();) {
            var e=it.next(); if(!e.getValue().isValid() || e.getKey().getBlock().getType()!=Material.SPAWNER) {
                if(e.getValue().isValid())e.getValue().remove();
                it.remove();
            }
        }
        for(Location loc:List.copyOf(trackedTrials.keySet())) {
            if(!loc.getWorld().isChunkLoaded(loc.getBlockX()>>4,loc.getBlockZ()>>4)) {trackedTrials.remove(loc);continue;}
            var state=loc.getBlock().getState(false);
            if(!(state instanceof TrialSpawner t)) {trackedTrials.remove(loc);continue;}
            // Reset the wave marker between vanilla trial cycles, including after restarts.
            var data=(org.bukkit.block.data.type.TrialSpawner)t.getBlockData();
            if(read(t,"wave_index")>0 && data.getTrialSpawnerState()!=org.bukkit.block.data.type.TrialSpawner.State.ACTIVE &&
               data.getTrialSpawnerState()!=org.bukkit.block.data.type.TrialSpawner.State.EJECTING_REWARD &&
               data.getTrialSpawnerState()!=org.bukkit.block.data.type.TrialSpawner.State.WAITING_FOR_REWARD_EJECTION) configureTrial(t);
        }
    }
    private void label(Location pos,String text) {
        TextDisplay old=labels.get(pos);
        if(text==null || text.isBlank()) {
            if(old!=null){old.remove(); labels.remove(pos);}
            return;
        }
        if(old==null || !old.isValid()) {
            old=pos.getWorld().spawn(pos.clone().add(.5,1.2,.5),TextDisplay.class,d->{d.setPersistent(false);d.setBillboard(Display.Billboard.CENTER);});
            labels.put(pos,old);parent.wake();
        }
        old.setText(ChatColor.translateAlternateColorCodes('&',text));
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void unloading(ChunkUnloadEvent e) {
        labels.entrySet().removeIf(entry->{
            var p=entry.getKey(); if(!sameChunk(p,e.getChunk())) return false; entry.getValue().remove();return true;
        });
        trackedTrials.keySet().removeIf(p->sameChunk(p,e.getChunk()));
        managed.removeIf(p->sameChunk(p,e.getChunk()));
    }
    private static boolean sameChunk(Location l,Chunk c) {return l.getWorld()==c.getWorld() && l.getBlockX()>>4==c.getX() && l.getBlockZ()>>4==c.getZ();}
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void pre(PreSpawnerSpawnEvent e) {
        if(e.isAsynchronous() || !Bukkit.isPrimaryThread())return;
        var loc=e.getSpawnerLocation(); if(!parent.rules(loc.getWorld()).has(Kind.SPAWNER)) return;
        if(!(loc.getBlock().getState(false) instanceof CreatureSpawner s)) return;
        var r=standard(s);
        if(r!=null && ((Standard)r.value()).tuned() && !generation.equals(s.getPersistentDataContainer().get(tag("rules_generation"),PersistentDataType.STRING))) {
            configure(s);e.setCancelled(true);e.setShouldAbortSpawn(true);return;
        }
        if(r!=null && (!((Standard)r.value()).enabled || spent(s,(Standard)r.value()))) {
            e.setCancelled(true);e.setShouldAbortSpawn(true);parent.hit(loc,r,"刷怪笼停止");
        }
    }
    private static void source(Entity entity,TileState tile,boolean trial) {
        String id=identity(tile); tile.update(false,false);
        var l=tile.getLocation();
        String origin=l.getWorld().getUID()+","+l.getBlockX()+","+l.getBlockY()+","+l.getBlockZ()+","+id;
        entity.getPersistentDataContainer().set(tag("origin"),PersistentDataType.STRING,origin);
        entity.getPersistentDataContainer().set(tag("new_spawn"),PersistentDataType.BYTE,(byte)(trial?2:1));
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void spawner(SpawnerSpawnEvent e) {
        var s=e.getSpawner(); if(s==null || !parent.rules(s.getWorld()).has(Kind.SPAWNER)) return;
        var r=standard(s); if(r==null) return;
        var config=(Standard)r.value();
        if(!config.enabled || spent(s,config)) {e.setCancelled(true);parent.hit(s.getLocation(),r,"刷怪笼停止");return;}
        if(config.limit>=0 || config.kills>=0 || config.label!=null) source(e.getEntity(),s,false);
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void trial(TrialSpawnerSpawnEvent e) {
        var s=e.getTrialSpawner(); if(!parent.rules(s.getWorld()).has(Kind.TRIAL)) return;
        var r=trial(s);if(r==null)return;
        var t=(Trial)r.value();
        if(!t.enabled) {e.setCancelled(true);parent.hit(s.getLocation(),r,"试炼刷怪笼停止");return;}
        if(!t.waves.isEmpty()) {
            int index=read(s,"wave_index");
            if(t.waitForClear && t.waveStarts(index) && !s.getTrackedEntities().isEmpty()) {e.setCancelled(true);return;}
            if(e.getEntityType()!=t.at(index)) {
                e.setCancelled(true);
                configureTrial(s);
                return;
            }
            source(e.getEntity(),s,true);
        }
    }
    private static String[] origin(Entity e) {
        String data=e.getPersistentDataContainer().get(tag("origin"),PersistentDataType.STRING);
        if(data==null) return null;
        String[] pieces=data.split(",",5); return pieces.length==5?pieces:null;
    }
    private static TileState locate(String[] origin) {
        World w=Bukkit.getWorld(UUID.fromString(origin[0]));
        int x=Integer.parseInt(origin[1]),y=Integer.parseInt(origin[2]),z=Integer.parseInt(origin[3]);
        if(w==null || !w.isChunkLoaded(x>>4,z>>4)) return null;
        if(!(w.getBlockAt(x,y,z).getState(false) instanceof TileState s)) return null;
        return origin[4].equals(s.getPersistentDataContainer().get(tag("identity"),PersistentDataType.STRING))?s:null;
    }
    void accepted(Entity entity) {
        var d=entity.getPersistentDataContainer(); Byte pending=d.get(tag("new_spawn"),PersistentDataType.BYTE);
        if(pending==null)return;
        d.remove(tag("new_spawn")); var origin=origin(entity); if(origin==null)return;
        TileState tile=locate(origin);
        if(tile instanceof CreatureSpawner s) {
            put(s,"spawns",read(s,"spawns")+1);s.update(false,false);configure(s);
        } else if(tile instanceof TrialSpawner s) {
            d.remove(tag("origin"));
            put(s,"wave_index",read(s,"wave_index")+1);s.update(false,false);
            // Reapply next entity after vanilla finishes committing this attempt.
            var l=s.getLocation(); parent.later(()->{if(l.isChunkLoaded() && l.getBlock().getState(false) instanceof TrialSpawner now) configureTrial(now);});
        }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void death(EntityDeathEvent e) {
        // On Paper EntityDeathEvent can be cancelled (revival plugins).
        var origin=origin(e.getEntity());if(origin==null)return;
        TileState tile=locate(origin);
        if(tile instanceof CreatureSpawner s) {
            put(s,"kills",read(s,"kills")+1);s.update(false,false);configure(s);
        } else if(tile==null) {
            World w=Bukkit.getWorld(UUID.fromString(origin[0]));
            int x=Integer.parseInt(origin[1]),z=Integer.parseInt(origin[3]);
            if(w!=null && w.isChunkLoaded(x>>4,z>>4))return; // Broken or replaced spawner.
            if(w==null) w=e.getEntity().getWorld();
            var data=w.getPersistentDataContainer();var key=tag("pending_"+origin[4]);
            data.set(key,PersistentDataType.INTEGER,data.getOrDefault(key,PersistentDataType.INTEGER,0)+1);
        }
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void reward(BlockDispenseLootEvent e) {
        if(e.getBlock().getType()!=Material.TRIAL_SPAWNER || !parent.rules(e.getBlock().getWorld()).has(Kind.TRIAL))return;
        var s=(TrialSpawner)e.getBlock().getState(false);var r=trial(s);if(r==null)return;
        Trial t=(Trial)r.value();
        var nearby=s.getWorld().getNearbyPlayers(s.getLocation(),Math.max(1,s.getRequiredPlayerRange()));
        if(!t.enabled || nearby.size()<t.minPlayers || (t.rewardPermission!=null && nearby.stream().noneMatch(p->p.hasPermission(t.rewardPermission)))) {
            e.setCancelled(true);parent.hit(s.getLocation(),r,"未满足试炼奖励条件");
        }
    }
    @EventHandler(priority=EventPriority.LOWEST)
    public void egg(PlayerInteractEvent e) {
        Block b=e.getClickedBlock();
        if(e.getAction()!=Action.RIGHT_CLICK_BLOCK || e.getItem()==null || !e.getItem().getType().name().endsWith("_SPAWN_EGG") ||
                b==null || b.getType()!=Material.SPAWNER || !parent.rules(b.getWorld()).has(Kind.SPAWNER))return;
        var s=(CreatureSpawner)b.getState(false);var r=standard(s);
        if(r!=null && !((Standard)r.value()).eggs) {e.setUseInteractedBlock(Event.Result.DENY);e.setUseItemInHand(Event.Result.DENY);parent.hit(b.getLocation(),r,"刷怪蛋改笼");}
        else parent.later(()->{if(b.getType()==Material.SPAWNER)configure(b.getState(false));});
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void place(BlockPlaceEvent e) {
        Block b=e.getBlockPlaced();
        if(b.getType()==Material.SPAWNER || b.getType()==Material.TRIAL_SPAWNER) parent.later(()->configure(b.getState(false)));
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void broken(BlockBreakEvent e) {
        if(e.getBlock().getType()!=Material.SPAWNER || !e.isDropItems() || !parent.rules(e.getBlock().getWorld()).has(Kind.SPAWNER))return;
        var s=(CreatureSpawner)e.getBlock().getState();var r=standard(s);
        if(r==null || !((Standard)r.value()).silk || e.getPlayer().getGameMode()==GameMode.CREATIVE ||
           !e.getPlayer().getInventory().getItemInMainHand().containsEnchantment(Enchantment.SILK_TOUCH))return;
        ItemStack drop=new ItemStack(Material.SPAWNER);BlockStateMeta meta=(BlockStateMeta)drop.getItemMeta();meta.setBlockState(s);drop.setItemMeta(meta);
        e.setDropItems(false);e.setExpToDrop(0);
        // Other plugins may still cancel breaking. Verify the block actually disappeared before dropping.
        Location l=s.getLocation();parent.later(()->{if(!e.isCancelled() && l.isChunkLoaded() && l.getBlock().getType()!=Material.SPAWNER)
            l.getWorld().dropItemNaturally(l.clone().add(.5,.5,.5),drop);});
    }
}

