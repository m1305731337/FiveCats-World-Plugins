package dev.worldcontrol;

import org.bukkit.*;
import org.bukkit.command.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.server.ServerCommandEvent;
import org.bukkit.event.world.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import com.destroystokyo.paper.event.entity.*;
import io.papermc.paper.event.entity.EntityMoveEvent;
import java.util.*;
import java.util.function.Predicate;
import static dev.worldcontrol.MobsRules.*;
import static dev.worldcontrol.MobsProfile.tag;

public final class Mobs implements Listener {
    public static final class Rules {
        private final EnumMap<Kind,Map<EntityType,List<Rule>>> index=new EnumMap<>(Kind.class);
        private boolean chunkGen, structureReason;
        public boolean needsStructureMark(){return structureReason;}
        boolean has(Kind kind) {return index.containsKey(kind);}
        List<Rule> chain(Kind k,EntityType t) {
            var map=index.get(k);return map==null || t==null?List.of():map.getOrDefault(t,List.of());
        }
    }
    public static Rules compile(List<Spec> specs) {
        Rules rules=new Rules();
        ArrayList<Rule> items=new ArrayList<>();
        IdentityHashMap<Rule,Boolean> exclusive=new IdentityHashMap<>();
        for(Spec spec:specs) {
            try {
                Rule r=MobsRules.parse(spec,items.size()); items.add(r);
                exclusive.put(r,bool(spec.data(),"exclusive",false));
                if(r.kind()==Kind.SPAWN || r.kind()==Kind.MODIFY || r.kind()==Kind.LIMIT) {
                    var reasons=r.filter().reasons;
                    rules.chunkGen|=reasons.isEmpty() || reasons.contains("CHUNK_GEN") || reasons.contains("STRUCTURE");
                    rules.structureReason|=reasons.contains("STRUCTURE") || !r.filter().structures.isEmpty();
                }
                rules.structureReason|=r.filter().reasons.contains("STRUCTURE") || !r.filter().structures.isEmpty();
            } catch(RuntimeException ex) {throw new IllegalArgumentException("生物规则 "+spec.id()+" 错误："+ex.getMessage(),ex);}
        }
        items.sort(Comparator.comparingInt(Rule::priority).reversed()
                .thenComparing((Rule r)->!exclusive.get(r))
                .thenComparingInt(r->exclusive.get(r)?r.order():-r.order()));
        for(Rule r:items) {
            var bucket=rules.index.computeIfAbsent(r.kind(),k->new EnumMap<>(EntityType.class));
            for(EntityType type:r.types()) bucket.computeIfAbsent(type,t->new ArrayList<>()).add(r);
        }
        return rules;
    }
    private final WorldControl plugin;
    private final MobsSpawners spawners;
    private final Map<UUID,Map<EntityType,Integer>> totals=new HashMap<>();
    private final Map<UUID,UUID> counted=new HashMap<>();
    private final Set<UUID> lifetimes=new HashSet<>();
    private final Set<UUID> frozen=new HashSet<>();
    private final Set<UUID> passive=new HashSet<>();
    private final Map<UUID,Integer> unseeded=new HashMap<>();
    private final ArrayDeque<ChunkRef> pending=new ArrayDeque<>();
    private final LinkedHashSet<ChunkRef> newlyLoadedSpawners=new LinkedHashSet<>();
    private static final Kind[] EARLY_CHECKS={Kind.SPAWN,Kind.LIMIT};
    private final Set<ChunkRef> freshChunks=new HashSet<>();
    private volatile boolean clockNeeded;
    private final java.util.concurrent.atomic.AtomicBoolean pulseQueued=new java.util.concurrent.atomic.AtomicBoolean();
    void wake(){clockNeeded=true;}
    private record ChunkRef(UUID world,int x,int z) {}
    Mobs(WorldControl plugin) {this.plugin=plugin;spawners=new MobsSpawners(this);}
    Rules rules(World world) {return plugin.view(world.getName()).mobs();}
    void hit(Location l, Rule r,String detail){if(plugin.debugging())plugin.hit(l,"mobs/"+r.id(),detail);}
    void later(Runnable run) {Bukkit.getScheduler().runTask(plugin,run);}
    void start() {
        Bukkit.getPluginManager().registerEvents(spawners,plugin);
        refresh();
        // All Entity, Chunk and BlockState access is performed on Paper's owning thread.
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin,()->{
            if(clockNeeded && pulseQueued.compareAndSet(false,true)) Bukkit.getScheduler().runTask(plugin,()->{
                try {pulse();} finally {pulseQueued.set(false);}
            });
        },20L,20L);
    }
    void stop() {clockNeeded=false;spawners.clear();pending.clear();newlyLoadedSpawners.clear();lifetimes.clear();frozen.clear();passive.clear();totals.clear();counted.clear();unseeded.clear();freshChunks.clear();}
    void refresh() {
        spawners.refresh(); pending.clear(); newlyLoadedSpawners.clear(); totals.clear(); counted.clear();unseeded.clear();
        for(World world:Bukkit.getWorlds()) seed(world);
    }
    private void seed(World world) {
        var r=rules(world);
        boolean configured=r.has(Kind.LIMIT) || r.has(Kind.SPAWNER) || r.has(Kind.TRIAL) || r.has(Kind.MODIFY);
        Chunk[] chunks=world.getLoadedChunks();
        if(r.has(Kind.LIMIT) && chunks.length>0)unseeded.put(world.getUID(),chunks.length);
        for(Chunk c:chunks) if(configured || MobsSpawners.marked(c)) pending.add(new ChunkRef(world.getUID(),c.getX(),c.getZ()));
        if(!pending.isEmpty())wake();
    }
    private void count(LivingEntity entity) {
        if(entity instanceof Player)return;
        UUID world=entity.getWorld().getUID();
        if(counted.putIfAbsent(entity.getUniqueId(),world)==null)
            totals.computeIfAbsent(world,w->new EnumMap<>(EntityType.class)).merge(entity.getType(),1,Integer::sum);
    }
    private void track(LivingEntity entity) {
        var d=entity.getPersistentDataContainer();
        UUID id=entity.getUniqueId();
        if(d.has(tag("immobile")))frozen.add(id);else frozen.remove(id);
        if(d.has(tag("passive")))passive.add(id);else passive.remove(id);
        if(d.has(tag("expires")) || d.has(tag("scale_per_player"))) {
            lifetimes.add(id);wake();
            if(d.getOrDefault(tag("expires"),PersistentDataType.LONG,Long.MAX_VALUE)<=System.currentTimeMillis())
                later(()->{if(entity.isValid() && d.getOrDefault(tag("expires"),PersistentDataType.LONG,Long.MAX_VALUE)<=System.currentTimeMillis())entity.remove();});
        }
    }
    private void pulse() {
        for(int i=0;i<12 && !pending.isEmpty();i++) {
            var ref=pending.removeFirst();var w=Bukkit.getWorld(ref.world());
            if(w!=null && w.isChunkLoaded(ref.x(),ref.z())) {
                Chunk c=w.getChunkAt(ref.x(),ref.z());var rules=rules(w);spawners.scan(c);
                if((rules.has(Kind.LIMIT)||rules.has(Kind.MODIFY)) && c.isEntitiesLoaded())
                    for(Entity entity:c.getEntities()) if(entity instanceof LivingEntity l) {if(rules.has(Kind.LIMIT))count(l);track(l);}
            }
            unseeded.computeIfPresent(ref.world(),(id,n)->n<=1?null:n-1);
        }
        for(int i=0;i<8 && !newlyLoadedSpawners.isEmpty();i++) {
            ChunkRef ref=newlyLoadedSpawners.removeFirst();var w=Bukkit.getWorld(ref.world());
            if(w!=null && w.isChunkLoaded(ref.x(),ref.z()))spawners.scan(w.getChunkAt(ref.x(),ref.z()));
        }
        long now=System.currentTimeMillis();
        for(UUID id:List.copyOf(lifetimes)) {
            if(!(Bukkit.getEntity(id) instanceof LivingEntity e) || !e.isValid()){lifetimes.remove(id);continue;}
            var data=e.getPersistentDataContainer();
            if(data.getOrDefault(tag("expires"),PersistentDataType.LONG,Long.MAX_VALUE)<=now) {
                e.remove();lifetimes.remove(id);continue;
            }
            if(data.has(tag("scale_per_player"))) MobsProfile.scale(e,false);
        }
        spawners.pulse();
        clockNeeded=!pending.isEmpty() || !newlyLoadedSpawners.isEmpty() || !lifetimes.isEmpty() || spawners.needsPulse();
    }
    Rule find(Kind kind,EntityType type,Location l,String reason) {
        return find(kind,type,l,reason,null);
    }
    private Rule find(Kind kind,EntityType type,Location l,String reason,String structure) {
        for(Rule r:rules(l.getWorld()).chain(kind,type)) if(r.filter().matches(l,reason,structure))return r;
        return null;
    }
    private String reason(Entity e) {var reason=e.getEntitySpawnReason();return reason==null?"DEFAULT":reason.name();}
    private Rule find(Kind kind,Entity entity,Predicate<Rule> test) {
        var chain=rules(entity.getWorld()).chain(kind,entity.getType());
        if(chain.isEmpty())return null;
        Location l=entity.getLocation();
        String structure=Structures.source(entity);
        String origin=structure!=null?"STRUCTURE":entity.getPersistentDataContainer().getOrDefault(tag("generated"),PersistentDataType.STRING,reason(entity));
        for(Rule r:chain) if(test.test(r) && r.filter().matches(l,origin,structure))return r;
        return null;
    }
    private boolean refuse(EntityType type,Location l,String reason,Entity existing) {
        String structure=existing==null?null:Structures.source(existing);
        Rule spawn=find(Kind.SPAWN,type,l,reason,structure);
        if(spawn!=null) {boolean allow=(boolean)spawn.value();hit(l,spawn,reason+(allow?" 放行 ":" 拦截 ")+type.name());if(!allow)return true;}
        Rule cap=find(Kind.LIMIT,type,l,reason,structure);if(cap==null)return false;
        Limits limits=(Limits)cap.value(); int chunk=0,world=0;
        if(limits.world()>=0) {
            if(unseeded.containsKey(l.getWorld().getUID())) {hit(l,cap,"首次统计实体数量");return true;}
            var counts=totals.get(l.getWorld().getUID());
            if(counts!=null) for(EntityType t:cap.types()) world+=counts.getOrDefault(t,0);
            if(existing!=null && counted.containsKey(existing.getUniqueId()))world--;
            if(world>=limits.world()) {hit(l,cap,"世界数量上限 "+world);return true;}
        }
        if(limits.chunk()>=0) {
            if(limits.chunk()==0) {hit(l,cap,"区块上限 0");return true;}
            if(!l.isChunkLoaded()) return false;
            var c=l.getChunk();
            if(c.isEntitiesLoaded()) for(Entity e:c.getEntities()) if(e!=existing && cap.types().contains(e.getType()) && ++chunk>=limits.chunk()) {
                hit(l,cap,"区块数量上限 "+chunk);return true;
            }
        }
        return false;
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void pre(PreCreatureSpawnEvent e) {
        var l=e.getSpawnLocation();var r=rules(l.getWorld());
        if(!r.has(Kind.SPAWN) && !r.has(Kind.LIMIT))return;
        if(e.isAsynchronous() || !Bukkit.isPrimaryThread()) {
            String world=l.getWorld().getName(),reason=e.getReason().name();
            int x=l.getBlockX(),y=l.getBlockY(),z=l.getBlockZ();
            for(Kind kind:EARLY_CHECKS) for(Rule rule:r.chain(kind,e.getType())) {
                if(!rule.filter().staticMatch(world,x,y,z,reason))continue;
                if(rule.filter().needsLive())return;
                boolean deny=kind==Kind.SPAWN ? !((Boolean)rule.value()) :
                        ((Limits)rule.value()).chunk()==0 || ((Limits)rule.value()).world()==0;
                if(deny) {
                    e.setCancelled(true);
                    if(plugin.debugging())plugin.hit(world,x,y,z,"mobs/"+rule.id(),"异步预生成拦截 "+reason);
                    return;
                }
                break;
            }
            return;
        }
        if(refuse(e.getType(),l,e.getReason().name(),null)) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void spawning(CreatureSpawnEvent e) {
        var r=rules(e.getEntity().getWorld());
        if(!r.has(Kind.SPAWN) && !r.has(Kind.LIMIT))return;
        if(refuse(e.getEntityType(),e.getLocation(),e.getSpawnReason().name(),null))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void decorate(CreatureSpawnEvent e) {
        if(!rules(e.getEntity().getWorld()).has(Kind.MODIFY))return;
        apply(e.getEntity(),e.getSpawnReason().name());
    }
    private void apply(LivingEntity entity,String reason) {
        Rule profile=find(Kind.MODIFY,entity.getType(),entity.getLocation(),reason,Structures.source(entity));if(profile==null)return;
        ((MobsProfile)profile.value()).apply(entity,profile.id()); if(entity.isValid())track(entity);hit(entity.getLocation(),profile,"应用生物属性 "+reason);
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void world(WorldLoadEvent e){seed(e.getWorld());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void worldUnload(WorldUnloadEvent e) {
        UUID id=e.getWorld().getUID(); totals.remove(id); unseeded.remove(id);counted.values().removeIf(id::equals);pending.removeIf(ref->ref.world().equals(id));
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void added(EntityAddToWorldEvent e) {
        if(!(e.getEntity() instanceof LivingEntity l) || l instanceof Player)return;
        if(rules(l.getWorld()).has(Kind.LIMIT))count(l);
        track(l);spawners.accepted(l);

    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void removed(EntityRemoveFromWorldEvent e) {
        UUID id=e.getEntity().getUniqueId();
        lifetimes.remove(id);frozen.remove(id);passive.remove(id);UUID w=counted.remove(id);
        if(w!=null && totals.containsKey(w))totals.get(w).computeIfPresent(e.getEntityType(),(type,n)->n<=1?null:n-1);
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void chunk(ChunkLoadEvent e) {
        var rules=rules(e.getWorld());boolean generated=e.isNewChunk() && rules.chunkGen;
        Chunk c=e.getChunk(); World w=c.getWorld();int x=c.getX(),z=c.getZ();
        if(generated) {
            if(c.isEntitiesLoaded())generated(c,Arrays.asList(c.getEntities()));
            else freshChunks.add(new ChunkRef(w.getUID(),x,z));
        }
        if(rules.has(Kind.SPAWNER) || rules.has(Kind.TRIAL) || MobsSpawners.marked(c)) {
            newlyLoadedSpawners.add(new ChunkRef(w.getUID(),x,z));wake();
        }
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void entities(EntitiesLoadEvent e) {
        Chunk c=e.getChunk();
        if(freshChunks.remove(new ChunkRef(c.getWorld().getUID(),c.getX(),c.getZ())))generated(c,e.getEntities());
    }
    @EventHandler(priority=EventPriority.MONITOR)
    public void chunkUnload(ChunkUnloadEvent e) {
        Chunk c=e.getChunk();var key=new ChunkRef(c.getWorld().getUID(),c.getX(),c.getZ());freshChunks.remove(key);newlyLoadedSpawners.remove(key);
    }
    private void generated(Chunk c,Collection<? extends Entity> entities) {
        var rules=rules(c.getWorld());if(!rules.chunkGen)return;
        for(Entity ent:entities) if(ent instanceof LivingEntity l && !(l instanceof Player)) {
            if(l.getPersistentDataContainer().has(tag("generated")))continue;
            String source=reason(l), structure=Structures.source(l);
            if(structure==null && !source.equals("CHUNK_GEN") && !source.equals("DEFAULT") && !source.equals("NATURAL"))continue;
            String detail=structure!=null?"STRUCTURE":"CHUNK_GEN";
            l.getPersistentDataContainer().set(tag("generated"),PersistentDataType.STRING,detail);
            if(refuse(l.getType(),l.getLocation(),detail,l))l.remove();else apply(l,detail);
        }
    }
    private boolean behavior(Kind kind,Entity who,Material before,Material after,EntityType target,String cause,String alt) {
        Rule r=find(kind,who,rule->{
            Behavior b=(Behavior)rule.value();
            return (b.blocks().isEmpty() || b.blocks().contains(before) || b.blocks().contains(after)) &&
                   (b.targets().isEmpty() || (target!=null && b.targets().contains(target))) &&
                   (b.causes().isEmpty() || b.causes().contains(cause) || (alt!=null && b.causes().contains(alt)));
        });
        if(r==null)return false;boolean blocked=!((Behavior)r.value()).allow();
        hit(who.getLocation(),r,kind+" "+(blocked?"禁止":"放行"));return blocked;
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void blocks(EntityChangeBlockEvent e) {
        if(behavior(Kind.BLOCK_CHANGE,e.getEntity(),e.getBlock().getType(),e.getTo(),null,"CHANGE",null))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void trample(EntityInteractEvent e) {
        if(behavior(Kind.BLOCK_CHANGE,e.getEntity(),e.getBlock().getType(),e.getBlock().getType(),null,"TRAMPLE",null))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void damage(EntityDamageEvent e) {
        if(!rules(e.getEntity().getWorld()).has(Kind.DAMAGE))return;
        String alt=e.getDamageSource().getDamageType().getKey().getKey().equals("cactus")?"CACTUS":null;
        if(behavior(Kind.DAMAGE,e.getEntity(),null,null,null,e.getCause().name(),alt))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void target(EntityTargetEvent e) {
        if(e.getTarget()==null)return;
        if((passive.contains(e.getEntity().getUniqueId()) && e.getEntity().getWorld().getName().equals(e.getEntity().getPersistentDataContainer().get(tag("passive"),PersistentDataType.STRING))) ||
           behavior(Kind.TARGET,e.getEntity(),null,null,e.getTarget().getType(),e.getReason().name(),null)) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void move(EntityMoveEvent e) {
        if(frozen.isEmpty() || !frozen.contains(e.getEntity().getUniqueId()) || !e.hasChangedPosition())return;
        if(e.getEntity().getWorld().getName().equals(e.getEntity().getPersistentDataContainer().get(tag("immobile"),PersistentDataType.STRING)))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void transform(EntityTransformEvent e) {
        if(behavior(Kind.TRANSFORM,e.getEntity(),null,null,e.getTransformedEntity().getType(),e.getTransformReason().name(),null))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void barter(PiglinBarterEvent e) {
        if(behavior(Kind.BARTER,e.getEntity(),null,null,null,"BARTER",null))e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void breed(EntityBreedEvent e) {
        Rule rule=find(Kind.BREED,e.getMother(),r->true);
        if(rule==null)return;
        Breed b=(Breed)rule.value();
        if(!b.allow()) {e.setCancelled(true);hit(e.getMother().getLocation(),rule,"禁止繁殖");return;}
        if(b.cooldown()>=0) later(()->{
            if(e.isCancelled() || !e.getEntity().isValid())return;
            if(e.getMother() instanceof Ageable a && a.isValid())a.setAge(b.cooldown());
            if(e.getFather() instanceof Ageable a && a.isValid())a.setAge(b.cooldown());
        });
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void feed(PlayerInteractEntityEvent e) {
        if(!(e.getRightClicked() instanceof Animals a))return;
        Rule rule=find(Kind.BREED,a,r->true);if(rule==null)return;
        Breed b=(Breed)rule.value();
        if(b.foods().isEmpty() || !a.isAdult())return;
        var inv=e.getPlayer().getInventory(); ItemStack item=inv.getItem(e.getHand());
        boolean vanilla=a.isBreedItem(item);
        if(!b.foods().contains(item.getType()) || !b.allow()) {if(vanilla)e.setCancelled(true);return;}
        if(vanilla || !a.canBreed() || a.getAge()!=0 || a.isLoveMode())return;
        var event=new EntityEnterLoveModeEvent(a,e.getPlayer(),600);
        if(!event.callEvent())return;
        e.setCancelled(true);
        if(e.getPlayer().getGameMode()!=GameMode.CREATIVE) {item.setAmount(item.getAmount()-1);inv.setItem(e.getHand(),item);}
        a.setBreedCause(e.getPlayer().getUniqueId()); a.setLoveModeTicks(event.getTicksInLove());
        a.getWorld().spawnParticle(Particle.HEART,a.getLocation().add(0,a.getHeight(),0),3,.2,.2,.2);
        hit(a.getLocation(),rule,"繁殖饲料");
    }
    private boolean summon(CommandSender sender,String text,Location context) {
        var rs=rules(context.getWorld());if(!rs.has(Kind.SUMMON))return false;
        String raw=text.startsWith("/")?text.substring(1):text;
        String[] args=raw.trim().split("\\s+",6);
        if(args.length<2 || !(args[0].equalsIgnoreCase("summon") || args[0].equalsIgnoreCase("minecraft:summon")))return false;
        NamespacedKey key=NamespacedKey.fromString(args[1]);if(key==null)return false;
        EntityType type=Registry.ENTITY_TYPE.get(key);if(type==null)return false;
        Location pos=context.clone();
        if(args.length>=5) {
            try {
                if(args[2].startsWith("^") || args[3].startsWith("^") || args[4].startsWith("^")) {
                    if(!(args[2].startsWith("^") && args[3].startsWith("^") && args[4].startsWith("^")))return false;
                    var front=context.getDirection(); double angle=Math.toRadians(context.getYaw());
                    var left=new org.bukkit.util.Vector(Math.cos(angle),0,Math.sin(angle));
                    var up=front.clone().crossProduct(left);
                    pos.add(left.multiply(relative(args[2],0))).add(up.multiply(relative(args[3],0))).add(front.multiply(relative(args[4],0)));
                } else {pos.setX(relative(args[2],context.getX()));pos.setY(relative(args[3],context.getY()));pos.setZ(relative(args[4],context.getZ()));}
            } catch(NumberFormatException invalid){return false;}
        }
        Integer senderLevel=null;
        for(Rule r:rs.chain(Kind.SUMMON,type)) {
            var s=(Summon)r.value();
            if((s.op()!=null && sender.isOp()!=s.op()) || (s.permission()!=null && !sender.hasPermission(s.permission())) || !r.filter().matches(pos,"COMMAND"))continue;
            if(s.minLevel()>0 || s.maxLevel()<4) {
                if(senderLevel==null)senderLevel=MobsLevels.level(sender);
                if(senderLevel<s.minLevel() || senderLevel>s.maxLevel())continue;
            }
            hit(pos,r,"召唤命令 "+sender.getName());return !s.allow();
        }
        return false;
    }
    private static double relative(String input,double current) {
        if(input.startsWith("~") || input.startsWith("^"))return current+(input.length()==1?0:Double.parseDouble(input.substring(1)));
        return Double.parseDouble(input);
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void command(PlayerCommandPreprocessEvent e) {
        if(summon(e.getPlayer(),e.getMessage(),e.getPlayer().getLocation())) {e.setCancelled(true);e.getPlayer().sendMessage("该世界的规则禁止此次召唤。");}
    }
    @EventHandler(priority=EventPriority.HIGH,ignoreCancelled=true)
    public void command(ServerCommandEvent e) {
        if(Bukkit.getWorlds().isEmpty())return;
        Location l=e.getSender() instanceof BlockCommandSender b?b.getBlock().getLocation():Bukkit.getWorlds().getFirst().getSpawnLocation();
        if(summon(e.getSender(),e.getCommand(),l)){e.setCancelled(true);e.getSender().sendMessage("该世界的规则禁止此次召唤。");}
    }
}

