package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.event.raid.RaidTriggerEvent;
import org.bukkit.event.world.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scheduler.BukkitTask;
import java.util.*;

public final class WorldModule implements Listener {
    private final WorldStagePlugin host;
    private record Bundle(OreRules blocks,MobRules mobs,Protection protection,OreEngine ores,Sites sites,Bosses bosses,BorderRules border,Terrain terrain,Resources ecology,Map<String,String> messages){}
    private volatile Bundle rules;
    private volatile Set<String> controlled=Set.of();
    private volatile int generationStage=1;
    private final Map<UUID,EnumMap<SpawnCategory,Integer>> counts=new HashMap<>();
    private final Map<UUID,UUID> spawnOwners=new HashMap<>();private final Map<UUID,Integer> owned=new HashMap<>();private final Map<String,Integer> eliteCounts=new HashMap<>();
    private BukkitTask task;
    private int ticks;
    public WorldModule(WorldStagePlugin host){this.host=host;}
    public Runnable prepare()throws Exception {
        var b=Rules.yaml(host,"blocks.yml");var m=Rules.yaml(host,"mobs.yml");var s=Rules.yaml(host,"structures.yml");
        var core=Rules.yaml(host,"config.yml");var blocks=new OreRules(b);var mobs=new MobRules(host,m);
        var protection=new Protection(host,blocks.excludes,core.getBoolean("hooks.worldguard",true),core.getBoolean("hooks.cloudworlds",true),b.getString("cloudworlds-protection.meta-key",""),b.getString("cloudworlds-protection.meta-value","true"));
        var templateDir=new java.io.File(host.getDataFolder(),"structures");cn.fivecats.worldstage.play.NativeStructureAssets.install(templateDir);AbandonedVillage.install(templateDir);
        var sites=new Sites(host,s,protection);var bosses=new Bosses(host,Rules.section(m,"bosses"));
        var border=new BorderRules(host,Rules.section(b,"border"),protection);Map<String,String> messages=new HashMap<>();
        var ms=Rules.section(b,"messages");for(String key:ms.getKeys(false))messages.put(key,ms.getString(key,key));
        Bundle next=new Bundle(blocks,mobs,protection,new OreEngine(host,blocks,protection),sites,bosses,border,new Terrain(host,blocks,border,protection,b),new Resources(host,protection,b),Map.copyOf(messages));
        next.terrain.init();next.sites.cycles.init();
        return ()->{
            boolean running=task!=null;if(running)stop();
            rules=next;generationStage=host.stage();if(running)start();
        };
    }
    public void reload()throws Exception{prepare().run();}
    private void scope(){
        Set<String> names=new HashSet<>();for(World w:Bukkit.getWorlds())if(host.controls(w))names.add(w.getName());
        generationStage=host.stage();controlled=Set.copyOf(names);
    }
    public void start(){
        if(task!=null)return;
        scope();rules.protection.initialize();rules.ores.start();rules.sites.start();counts.clear();spawnOwners.clear();owned.clear();eliteCounts.clear();
        for(World w:Bukkit.getWorlds())if(host.controls(w)){
            installTerrain(w);rules.border.stage(w,false,false);for(Chunk c:w.getLoadedChunks()){rules.terrain.load(c,rules.ores);rules.sites.cycles.load(c);}
            for(var e:w.getLivingEntities())add(e,1);
        }
        task=Bukkit.getScheduler().runTaskTimer(host,()->{
            rules.ores.tick();rules.border.tick(rules.blocks.tps);
            if(Bukkit.getTPS()[0]>=rules.blocks.tps)rules.sites.cycles.tick();
            if(++ticks%20==0){rules.protection.refreshGeneration();rules.bosses.tick();if(Bukkit.getTPS()[0]>=rules.blocks.tps){rules.sites.cycles.second();rules.ecology.tick();}}
        },1,1);
    }
    public void stop(){
        if(task!=null)task.cancel();task=null;
        if(rules!=null){for(World w:Bukkit.getWorlds())w.getPopulators().remove(rules.terrain);rules.terrain.close();rules.border.close();rules.ores.close();rules.sites.close();rules.bosses.close();}
        controlled=Set.of();
    }
    public void reconcile(){changed(host.stage(),host.stage(),true);}
    public void changed(int previous,int next,boolean reset){
        if(reset){
            // Discard callbacks from the previous season. Reset bundles create fresh world jobs.
            try{reload();}catch(Exception failure){throw new IllegalStateException("世界模块无法重新初始化",failure);}
        }
        scope();
        for(World w:Bukkit.getWorlds())if(host.controls(w)){
            rules.border.stage(w,reset,next>previous);
            for(var c:w.getLoadedChunks())rules.ores.offer(c,false);
        }
    }
    public double stageRadius(World w,int stage){return Math.min(w.getWorldBorder().getMaxSize()/2d,host.stages().get(stage-1).radius()*rules.border.scales.getOrDefault(w.getName(),1d));}
    public Set<EntityType> getStageMobTable(int stage){return rules.mobs.table(stage);}
    public boolean refreshPlant(String id,org.bukkit.Location at,String season){return rules.ecology.grow(id,at,season);}
    public Set<String> siteIds(){return Set.copyOf(rules.sites.sites.keySet());}
    public boolean spawn(String id,Location location){
        var site=rules.sites.sites.get(id);if(site==null||location.getWorld()==null||!host.controls(location.getWorld()))return false;
        return rules.sites.submit(site,location,null);
    }
    public boolean command(CommandSender sender,String[] args){
        if(args.length==0)return false;
        if(!Set.of("structure","boss","border","regen","worlddebug","debug").contains(args[0].toLowerCase(Locale.ROOT)))return false;
        if(!sender.hasPermission("worldstage.admin")){sender.sendMessage("需要 worldstage.admin");return true;}
        try{
            switch(args[0].toLowerCase(Locale.ROOT)){
                case "worlddebug","debug"->sender.sendMessage("矿脉区块队列 "+rules.ores.queued()+"，TPS 门槛 "+rules.blocks.tps+"，受控世界 "+controlled);
                case "regen"->{if(args.length!=2)throw new IllegalArgumentException("/ws regen <矿区>");rules.ores.forceRegen(args[1]);sender.sendMessage("已调度已加载矿区中的再生队列");}
                case "border"->{if(args.length<3||args.length>4)throw new IllegalArgumentException("/ws border <世界> <半径> [格/秒]");
                    World w=Bukkit.getWorld(args[1]);if(w==null||!host.controls(w))throw new IllegalArgumentException("未知或未受控的世界");
                    double radius=Double.parseDouble(args[2]),speed=args.length==4?Double.parseDouble(args[3]):rules.border.speed;
                    double old=w.getPersistentDataContainer().getOrDefault(rules.border.targetKey,PersistentDataType.DOUBLE,w.getWorldBorder().getSize()/2);
                    if(!Double.isFinite(radius)||radius<old||radius<1||radius>w.getWorldBorder().getMaxSize()/2||
                    !Double.isFinite(speed)||speed<0.001)throw new IllegalArgumentException("半径须合法且不小于当前目标，收缩需赛季重置");
                    rules.border.set(w,radius,speed,true,radius>old);sender.sendMessage("边界目标半径 "+radius);}
                case "structure","boss"->{if(args.length<3||!args[1].equalsIgnoreCase("spawn"))throw new IllegalArgumentException("/ws "+args[0]+" spawn <id> [世界 x y z]");
                    Player p=sender instanceof Player player?player:null;Location loc;
                    if(args.length==3&&p!=null)loc=p.getLocation().getBlock().getLocation();
                    else if(args.length==6&&p!=null)loc=new Location(p.getWorld(),Integer.parseInt(args[3]),Integer.parseInt(args[4]),Integer.parseInt(args[5]));
                    else if(args.length==7&&Bukkit.getWorld(args[3])!=null)loc=new Location(Bukkit.getWorld(args[3]),Integer.parseInt(args[4]),Integer.parseInt(args[5]),Integer.parseInt(args[6]));
                    else throw new IllegalArgumentException("控制台须提供世界与 x y z");
                    if(!host.controls(loc.getWorld()))throw new IllegalArgumentException("未受控的世界");
                    if(args[0].equalsIgnoreCase("boss"))rules.bosses.spawn(args[2],loc);
                    else {var site=rules.sites.sites.get(args[2]);if(site==null)throw new IllegalArgumentException("未知遗迹 "+args[2]);rules.sites.spawn(site,loc,sender);}
                }
            }
        }catch(IllegalArgumentException e){sender.sendMessage(e.getMessage());}
        return true;
    }
    private void add(LivingEntity e,int delta){
        var map=counts.computeIfAbsent(e.getWorld().getUID(),ignored->new EnumMap<>(SpawnCategory.class));map.compute(e.getSpawnCategory(),(k,value)->Math.max(0,(value==null?0:value)+delta));
        String band=e.getPersistentDataContainer().get(rules.mobs.eliteBand,PersistentDataType.STRING);
        if(band!=null)eliteCounts.compute(band,(k,n)->Math.max(0,(n==null?0:n)+delta));
        if(rules.mobs.playerCap>0&&e instanceof Mob){
            UUID owner;if(delta>0){Player p=rules.mobs.nearest(e.getLocation());owner=p==null?null:p.getUniqueId();if(owner!=null)spawnOwners.put(e.getUniqueId(),owner);}
            else owner=spawnOwners.remove(e.getUniqueId());
            if(owner!=null)owned.compute(owner,(k,n)->Math.max(0,(n==null?0:n)+delta));
        }
        if(delta>0)rules.bosses.track(e);else rules.bosses.remove(e.getUniqueId());
    }
    private void installTerrain(World w){if(!w.getPopulators().contains(rules.terrain))w.getPopulators().add(rules.terrain);}
    @EventHandler public void onWorldInit(WorldInitEvent e){
        if(rules==null||!host.controls(e.getWorld()))return;
        generationStage=host.stage();installTerrain(e.getWorld());var names=new HashSet<>(controlled);names.add(e.getWorld().getName());controlled=Set.copyOf(names);
    }
    @EventHandler public void onWorldLoad(WorldLoadEvent e){if(rules!=null&&host.controls(e.getWorld())){scope();rules.border.stage(e.getWorld(),false,false);}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void onVanilla(AsyncStructureSpawnEvent e){
        var config=rules;
        if(config!=null&&controlled.contains(e.getWorld().getName())&&!config.sites.allows(e.getStructure().getKey(),generationStage))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void onMob(CreatureSpawnEvent e){if(host.controls(e.getEntity().getWorld()))rules.mobs.filter(e,host.stage(),counts.getOrDefault(e.getEntity().getWorld().getUID(),new EnumMap<>(SpawnCategory.class)),owned,eliteCounts);}
    @EventHandler public void onAdd(EntityAddToWorldEvent e){if(e.getEntity() instanceof LivingEntity l&&host.controls(l.getWorld()))add(l,1);}
    @EventHandler public void onRemove(EntityRemoveFromWorldEvent e){if(e.getEntity() instanceof LivingEntity l&&host.controls(l.getWorld()))add(l,-1);}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void onRaid(RaidTriggerEvent e){if(host.controls(e.getWorld())&&host.stage()<rules.mobs.raidStage){e.setCancelled(true);e.getPlayer().sendMessage(rules.messages.getOrDefault("raid","袭击未开放"));}}
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void onOmen(EntityPotionEffectEvent e){if(e.getEntity() instanceof Player p&&host.controls(p.getWorld())&&host.stage()<rules.mobs.raidStage&&e.getNewEffect()!=null&&
      (e.getNewEffect().getType().equals(PotionEffectType.BAD_OMEN)||e.getNewEffect().getType().equals(PotionEffectType.RAID_OMEN)))e.setCancelled(true);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void onHit(EntityDamageByEntityEvent e){if(e.getEntity() instanceof LivingEntity l&&host.controls(l.getWorld())){
        if(e.getDamager() instanceof Player p)rules.bosses.hit(l,p,e.getFinalDamage());
        else if(e.getDamager() instanceof Projectile pr&&pr.getShooter() instanceof Player p)rules.bosses.hit(l,p,e.getFinalDamage());}}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void onDeath(EntityDeathEvent e){
        var l=e.getEntity();if(!host.controls(l.getWorld()))return;
        var p=l.getKiller();if(p!=null&&!(l instanceof Player))host.record("kill",l.getType().name(),1,p.getUniqueId());
        rules.sites.killed(l);rules.bosses.killed(l);
    }
    @EventHandler public void onChunk(ChunkLoadEvent e){if(host.controls(e.getWorld())){rules.ores.offer(e.getChunk(),e.isNewChunk());rules.terrain.load(e.getChunk(),rules.ores);rules.sites.cycles.load(e.getChunk());}}
    @EventHandler public void onPopulate(ChunkPopulateEvent e){if(host.controls(e.getWorld())){
        Chunk c=e.getChunk();rules.ores.offer(c,true);
        Bukkit.getScheduler().runTask(host,()->{if(c.isLoaded()&&host.controls(c.getWorld()))rules.sites.generate(c);});}}
    @EventHandler public void onUnload(ChunkUnloadEvent e){if(host.controls(e.getWorld())){rules.ores.unload(e.getChunk());rules.sites.cycles.unload(e.getChunk());}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void onBreak(BlockBreakEvent e){
        var b=e.getBlock();var p=e.getPlayer();if(!host.controls(b.getWorld())||p.getGameMode()==GameMode.CREATIVE)return;
        if(b.getState() instanceof Chest chest&&rules.sites.locked(chest)){e.setCancelled(true);return;}
        var ore=rules.blocks.ores.get(b.getType());if(ore==null)return;
        if(!rules.blocks.restrictWild||!rules.blocks.restrictClaims){boolean claim=rules.protection.claimed(b.getLocation());if(!(claim?rules.blocks.restrictClaims:rules.blocks.restrictWild))return;}
        var item=p.getInventory().getItemInMainHand();Set<Material> allowed=rules.blocks.tools.get(item.getType().name());
        if(item.hasItemMeta())for(var key:item.getItemMeta().getPersistentDataContainer().getKeys()){
            var override=rules.blocks.tools.get(key.toString());if(override!=null){allowed=override;break;}
        }
        String cloudId=host.cloudItemId(item);if(cloudId!=null&&rules.blocks.tools.containsKey("cloud:"+cloudId))allowed=rules.blocks.tools.get("cloud:"+cloudId);
        if(host.personal(p).number()<ore.stage()||allowed==null||!allowed.contains(b.getType())){
            e.setCancelled(true);p.sendMessage(rules.messages.getOrDefault("locked-ore","该矿物尚未开放"));
        }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void broken(BlockBreakEvent e){
        var b=e.getBlock();if(!host.controls(b.getWorld()))return;
        rules.sites.cycles.changed(b);rules.terrain.edit(b);boolean userOre=rules.ores.wasPlaced(b);
        rules.ores.protectEdit(b,false);
        if(e.getPlayer().getGameMode()!=GameMode.CREATIVE){if(!userOre)rules.ores.mine(b,b.getType());host.record("break",b.getType().name(),1,e.getPlayer().getUniqueId());}
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void placing(BlockPlaceEvent e){
        if(!host.controls(e.getBlock().getWorld())||e.getPlayer().getGameMode()==GameMode.CREATIVE)return;
        var ore=rules.blocks.ores.get(e.getBlock().getType());int need=rules.blocks.place.getOrDefault(e.getBlock().getType(),1);
        if(host.personal(e.getPlayer()).number()<Math.max(need,ore==null?1:ore.stage())){
            e.setCancelled(true);e.getPlayer().sendMessage(rules.messages.getOrDefault("locked-place","这个方块尚未开放"));
        }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void placed(BlockPlaceEvent e){if(host.controls(e.getBlock().getWorld())){rules.sites.cycles.changed(e.getBlock());rules.terrain.edit(e.getBlock());rules.ores.protectEdit(e.getBlock(),true);}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void use(PlayerInteractEvent e){
        var b=e.getClickedBlock();if(e.getAction()!=Action.RIGHT_CLICK_BLOCK||b==null||!host.controls(b.getWorld()))return;
        var p=e.getPlayer();if(p.getGameMode()==GameMode.CREATIVE)return;
        if(host.personal(p).number()<rules.blocks.use.getOrDefault(b.getType(),1)){
            e.setCancelled(true);p.sendMessage(rules.messages.getOrDefault("locked-use","这个方块尚未开放"));return;
        }
        if(b.getState() instanceof Chest chest&&rules.sites.locked(chest)){e.setCancelled(true);p.sendMessage(rules.sites.lockedMessage());}
    }
    private static java.util.List<Chest> chests(org.bukkit.inventory.InventoryHolder holder){
        if(holder instanceof Chest chest)return java.util.List.of(chest);
        var both=new java.util.ArrayList<Chest>();if(holder instanceof org.bukkit.block.DoubleChest d){if(d.getLeftSide() instanceof Chest c)both.add(c);if(d.getRightSide() instanceof Chest c)both.add(c);}
        return both;
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void guardLock(org.bukkit.event.inventory.InventoryOpenEvent e){
        if(e.getPlayer() instanceof Player p && host.controls(p.getWorld()) && chests(e.getInventory().getHolder()).stream().anyMatch(rules.sites::locked)){e.setCancelled(true);p.sendMessage(rules.sites.lockedMessage());}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void chest(org.bukkit.event.inventory.InventoryOpenEvent e){
        if(e.getPlayer() instanceof Player p&&host.controls(p.getWorld()))for(var c:chests(e.getInventory().getHolder()))rules.sites.open(p,c);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void hopper(InventoryMoveItemEvent e){for(var c:chests(e.getSource().getHolder()))if(host.controls(c.getWorld())&&rules.sites.locked(c)){e.setCancelled(true);return;}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void blast(EntityExplodeEvent e){if(host.controls(e.getLocation().getWorld()))e.blockList().removeIf(b->b.getState() instanceof Chest c&&rules.sites.locked(c));}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void blockBlast(BlockExplodeEvent e){if(host.controls(e.getBlock().getWorld()))e.blockList().removeIf(b->b.getState() instanceof Chest c&&rules.sites.locked(c));}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void exploded(EntityExplodeEvent e){if(host.controls(e.getLocation().getWorld()))for(var b:e.blockList())rules.ores.protectEdit(b,false);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void explodedBlock(BlockExplodeEvent e){if(host.controls(e.getBlock().getWorld()))for(var b:e.blockList())rules.ores.protectEdit(b,false);}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void movedPiston(BlockPistonExtendEvent e){if(host.controls(e.getBlock().getWorld()))for(var b:e.getBlocks()){rules.ores.protectEdit(b,false);rules.ores.protectEdit(b.getRelative(e.getDirection()),false);}}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void pulledPiston(BlockPistonRetractEvent e){if(host.controls(e.getBlock().getWorld()))for(var b:e.getBlocks()){rules.ores.protectEdit(b,false);rules.ores.protectEdit(b.getRelative(e.getDirection()),false);}}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void move(PlayerMoveEvent e){
        if(!e.hasChangedBlock()||!host.controls(e.getTo().getWorld()))return;
        rules.border.move(e.getPlayer(),e.getTo());
        if((e.getFrom().getBlockX()>>4)!=(e.getTo().getBlockX()>>4)||(e.getFrom().getBlockZ()>>4)!=(e.getTo().getBlockZ()>>4))rules.sites.discover(e.getPlayer(),e.getTo().getChunk());
    }
}
