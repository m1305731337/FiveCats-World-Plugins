package dev.worldcontrol;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.world.*;
import org.bukkit.generator.BiomeProvider;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.BoundingBox;

/** Compiled structure rules. No chunk access is permitted during start selection. */
public final class Structures implements Listener {
    private final WorldControl plugin;
    private final NamespacedKey transformer;
    private final StructuresLoot loot;
    private final StructuresJournal journal;
    private final StructuresProtection protection;
    private final StructuresPlacer placer;
    private static final NamespacedKey ORIGIN=Objects.requireNonNull(NamespacedKey.fromString("worldcontrol:structure_origin"));
    static String source(Entity e) {return e.getPersistentDataContainer().get(ORIGIN,PersistentDataType.STRING);}
    private final StructuresSpacing spacing = new StructuresSpacing();
    private record Context(long seed, int difficulty,BiomeProvider biomes) {}
    private final Map<UUID,Context> contexts=new ConcurrentHashMap<>();

    public Structures(WorldControl plugin) {
        this.plugin = plugin;
        transformer = new NamespacedKey(plugin, "structure_content");
        loot = new StructuresLoot(plugin);
        journal = new StructuresJournal(plugin);
        protection = new StructuresProtection(plugin);
        placer = new StructuresPlacer(plugin,this);
    }

    public void start() {
        Bukkit.getPluginManager().registerEvents(loot, plugin);
        Bukkit.getPluginManager().registerEvents(journal, plugin);
        Bukkit.getPluginManager().registerEvents(protection, plugin);
        for (World world : Bukkit.getWorlds()) remember(world);
        journal.start();
    }

    public void stop() { placer.stop();journal.stop(); }
    public void command(CommandSender sender, String[] args) {
        if(args.length>1 && args[1].equalsIgnoreCase("place")) placer.enqueue(sender,args);
        else journal.command(sender,args);
    }

    public void refresh() {for(World w:Bukkit.getWorlds()) remember(w);}
    public void prepare(RuleBook next) {
        for(World w:Bukkit.getWorlds()) remember(w,next.view(w.getName()).structures());
    }
    private void remember(World world){remember(world,plugin.view(world.getName()).structures());}
    private void remember(World world, Rules rules) {
        Context previous=contexts.get(world.getUID());
        BiomeProvider provider=previous==null?null:previous.biomes();
        boolean sample=false,guard=false;
        Set<String> spaced=new HashSet<>();
        for(var kinds:rules.chains.values()) for(Entry e:kinds.getOrDefault("placement",List.of())) {
            Placement p=(Placement)e.value();
            sample|=!p.biomes().isEmpty() || !p.deniedBiomes().isEmpty();
            guard|=p.protect();
            if(p.distance()>1) spaced.add(e.target());
        }
        if(sample) {
            provider=world.getBiomeProvider();
            if(provider==null) provider=world.vanillaBiomeProvider();
        }
        if(guard) protection.remember(world);
        if(!spaced.isEmpty()) for(var structure:Registry.STRUCTURE)
            if(spaced.contains("*") || spaced.contains(org.bukkit.Registry.STRUCTURE.getKeyOrThrow(structure).toString())) spacing.prepare(world,structure);
        contexts.put(world.getUID(),new Context(world.getSeed(),world.getDifficulty().ordinal(),provider));
    }
    @EventHandler public void init(WorldInitEvent e) { remember(e.getWorld()); }
    @EventHandler public void difficulty(io.papermc.paper.event.world.WorldDifficultyChangeEvent e) {
        contexts.computeIfPresent(e.getWorld().getUID(),(id,c)->new Context(c.seed(),e.getDifficulty().ordinal(),c.biomes()));
    }
    @EventHandler(ignoreCancelled=true) public void unload(WorldUnloadEvent e) {
        contexts.remove(e.getWorld().getUID());spacing.clear(e.getWorld());protection.forget(e.getWorld());
    }

    record Entry(String id, String target, String kind, boolean global, boolean exclusive, int order,
                 PlayerContexts.Filter players, Object value) {}
    record Placement(Boolean enabled, boolean onlyBlockedWorlds, Set<String> worlds, Set<String> deniedWorlds, Set<String> biomes,
                     Set<String> deniedBiomes, int minY, int maxY, int distance, long salt,
                     double chance, boolean protect, List<BoundingBox> protectedBoxes,int perTick) {}
    record Replace(Material from, Material to, double chance) {}
    record Encounter(EntityType from, EntityType to, int min, int max, boolean glow, boolean scale) {}
    record Spawner(EntityType type, int min, int max, int count, int range) {}
    public static final class Rules {
        private final Map<String,Map<String,List<Entry>>> chains;
        private final Map<String,Map<Material,List<Entry>>> blocks=new HashMap<>();
        private final Map<String,Map<EntityType,List<Entry>>> encounters=new HashMap<>();
        Rules(Map<String,Map<String,List<Entry>>> chains) {
            this.chains=chains;
            for(var target:chains.entrySet()){
                Map<Material,List<Entry>> mats=new EnumMap<>(Material.class);
                for(Entry e:target.getValue().getOrDefault("block",List.of()))
                    mats.computeIfAbsent(((Replace)e.value()).from(),k->new ArrayList<>()).add(e);
                Map<EntityType,List<Entry>> mobs=new EnumMap<>(EntityType.class);
                for(Entry e:target.getValue().getOrDefault("encounter",List.of()))
                    mobs.computeIfAbsent(((Encounter)e.value()).from(),k->new ArrayList<>()).add(e);
                blocks.put(target.getKey(),mats);encounters.put(target.getKey(),mobs);
            }
        }
        private <T> Map<T,List<Entry>> rulesFor(Map<String,Map<T,List<Entry>>> map,String target){
            return map.getOrDefault(target,map.getOrDefault("*",Map.of()));
        }
        List<Entry> chain(String target, String kind) {
            var typed=chains.get(target);
            if (typed==null) typed=chains.get("*");
            return typed==null ? List.of() : typed.getOrDefault(kind,List.of());
        }
        boolean empty() { return chains.isEmpty(); }
    }

    public static Rules compile(List<Spec> specs) {
        Map<String,List<Entry>> byTarget=new HashMap<>();
        int order=0;
        for (Spec spec:specs) {
            ConfigurationSection d=spec.data();
            String target=d.getString("structure","*");
            if (!target.equals("*")) {
                NamespacedKey name=key(target);
                if(Registry.STRUCTURE.get(name)==null) throw bad(d,"未知结构 "+name);
                target=name.toString();
            }
            String kind=required(d,"kind");
            Object value;
            switch (kind) {
                case "placement" -> {
                    String enabled=d.getString("enabled","true").toLowerCase(Locale.ROOT);
                    if (!Set.of("inherit","true","false").contains(enabled)) throw bad(d,"enabled 应是 true/false/inherit");
                    int min=d.getInt("min-y",Integer.MIN_VALUE), max=d.getInt("max-y",Integer.MAX_VALUE);
                    if (min>max) throw bad(d,"min-y 大于 max-y");
                    List<BoundingBox> boxes=new ArrayList<>();
                    for (Map<?,?> m:d.getMapList("protected-boxes")) {
                        boxes.add(new BoundingBox(coord(m,"min-x"),coord(m,"min-y"),coord(m,"min-z"),
                            coord(m,"max-x")+1d,coord(m,"max-y")+1d,coord(m,"max-z")+1d));
                    }
                    boolean onlyBlockedWorlds=!d.getStringList("blocked-worlds").isEmpty() &&
                        Set.of("kind","active","structure","enabled","blocked-worlds","exclusive","near-player").containsAll(d.getKeys(false));
                    value=new Placement(enabled.equals("inherit")?null:Boolean.valueOf(enabled),onlyBlockedWorlds,
                        Set.copyOf(d.getStringList("allowed-worlds")),Set.copyOf(d.getStringList("blocked-worlds")),
                        keys(d,"biomes"),keys(d,"blocked-biomes"),min,max,number(d,"minimum-distance",0,0,4096),
                        d.getLong("salt",0),probability(d),d.getBoolean("check-worldguard",false),List.copyOf(boxes),
                        number(d,"structures-per-tick",1,1,16));
                }
                case "block" -> value=new Replace(block(required(d,"source")),block(required(d,"target")),probability(d));
                case "encounter" -> {
                    int min=number(d,"min-count",1,0,64);
                    value=new Encounter(entityType(required(d,"source")),entityType(required(d,"target")),min,
                        number(d,"max-count",min,min,64),d.getBoolean("glowing"),d.getBoolean("scale-with-difficulty"));
                }
                case "spawner" -> {
                    int min=number(d,"min-delay",200,1,32767);
                    value=new Spawner(entityType(required(d,"entity")),min,number(d,"max-delay",800,min,32767),
                        number(d,"count",4,1,128),number(d,"range",4,1,32));
                }
                case "loot" -> value=StructuresLoot.compile(d);
                case "journal" -> value=number(d,"structures-per-tick",1,1,16);
                default -> throw bad(d,"不支持的遗迹规则 kind="+kind);
            }
            byTarget.computeIfAbsent(target,k->new ArrayList<>()).add(new Entry(spec.id(),target,kind,spec.global(),
                d.getBoolean("exclusive"),order++,PlayerContexts.Filter.from(d),value));
        }
        Map<String,Map<String,List<Entry>>> index=new HashMap<>();
        for (String target:byTarget.keySet()) {
            List<Entry> all=new ArrayList<>(byTarget.getOrDefault("*",List.of()));
            if (!target.equals("*")) all.addAll(byTarget.get(target));
            // Local beats global. Within one scope an earlier exclusive rule terminates matching.
            all.sort(java.util.Comparator.comparing(Entry::global)
                .thenComparing(e->!e.exclusive()).thenComparingInt(e->e.exclusive()?e.order():-e.order()));
            Map<String,List<Entry>> kinds=new HashMap<>();
            for (Entry e:all) kinds.computeIfAbsent(e.kind(),k->new ArrayList<>()).add(e);
            kinds.replaceAll((k,v)->List.copyOf(v));
            index.put(target,Map.copyOf(kinds));
        }
        return new Rules(Map.copyOf(index));
    }
    static IllegalArgumentException bad(ConfigurationSection d,String message) {return new IllegalArgumentException(d.getCurrentPath()+" "+message);}
    static String required(ConfigurationSection d,String key) {
        String s=d.getString(key);
        if (s==null || s.isBlank()) throw bad(d,"缺少 "+key);
        return s;
    }
    static int number(ConfigurationSection d,String key,int fallback,int min,int max) {
        if (d.contains(key) && !d.isInt(key)) throw bad(d,key+" 应是整数");
        int n=d.getInt(key,fallback);
        if (n<min || n>max) throw bad(d,key+" 必须在 "+min+".."+max);
        return n;
    }
    static double probability(ConfigurationSection d) {
        if (d.contains("chance") && !(d.get("chance") instanceof Number)) throw bad(d,"chance 应是数字");
        double v=d.getDouble("chance",1);
        if (!(v>=0 && v<=1)) throw bad(d,"chance 必须在 0..1");
        return v;
    }
    static NamespacedKey key(String s) {
        NamespacedKey k=NamespacedKey.fromString(s);
        if (k==null) throw new IllegalArgumentException("无效注册表 ID "+s);
        return k;
    }
    static EntityType entityType(String text) {
        EntityType e=Registry.ENTITY_TYPE.get(key(text));
        if (e==null || !e.isSpawnable() || !e.isAlive()) throw new IllegalArgumentException("未知或不可生成的生物 "+text);
        return e;
    }
    static Material block(String text) {
        Material m=Material.matchMaterial(text);
        if (m==null || !m.isBlock()) throw new IllegalArgumentException("未知方块 "+text);
        return m;
    }
    private static int coord(Map<?,?> m,String k) {
        if (m.get(k) instanceof Number n) return n.intValue();
        throw new IllegalArgumentException("保护范围缺少整数 "+k);
    }
    private static Set<String> keys(ConfigurationSection d,String field) {
        Set<String> values=new HashSet<>();
        if(d.contains(field) && !d.isList(field)) throw bad(d,field+" 应是群系列表");
        for (String s:d.getStringList(field)) {
            NamespacedKey k=key(s);
            if(Registry.BIOME.get(k)==null) throw bad(d,"未知生物群系 "+k);
            values.add(k.toString());
        }
        return Set.copyOf(values);
    }

    @EventHandler(priority=EventPriority.LOWEST,ignoreCancelled=true)
    public void select(AsyncStructureSpawnEvent event) {
        World w=event.getWorld();
        Rules rules=plugin.view(w.getName()).structures();
        if (rules.empty()) return;
        if (allowance(w,event.getStructure(),event.getChunkX(),event.getChunkZ(),event.getBoundingBox())==0) event.setCancelled(true);
    }
    int allowance(World w,org.bukkit.generator.structure.Structure structure,int cx,int cz,BoundingBox box) {
        var rules=plugin.view(w.getName()).structures();
        String target=org.bukkit.Registry.STRUCTURE.getKeyOrThrow(structure).toString();
        Context context=contexts.get(w.getUID());
        int x=cx*16+8,z=cz*16+8;
        int y=(int)Math.floor(box.getMinY());
        for (Entry e:rules.chain(target,"placement")) {
            Placement p=(Placement)e.value();
            if (p.enabled()==null || !e.players().matches(w.getName(),x,y,z)) continue;
            if (p.onlyBlockedWorlds() && !p.deniedWorlds().contains(w.getName())) continue;
            boolean allow=p.enabled() && (p.worlds().isEmpty() || p.worlds().contains(w.getName())) &&
                !p.deniedWorlds().contains(w.getName()) && y>=p.minY() && y<=p.maxY();
            if (allow && (!p.biomes().isEmpty() || !p.deniedBiomes().isEmpty())) {
                if(context==null || context.biomes()==null) return 0;
                String biome=context.biomes().getBiome(w,x,y,z).getKey().toString();
                allow=(p.biomes().isEmpty() || p.biomes().contains(biome)) && !p.deniedBiomes().contains(biome);
            }
            if (allow) {
                if(context==null) return 0;
                long seed=context.seed() ^ p.salt() ^ target.hashCode();
                allow=spacing.allows(w,structure,context.seed(),seed,cx,cz,p.distance()) && draw(seed,cx,0,cz)<p.chance();
            }
            if (allow && !p.protectedBoxes().isEmpty()) {
                // Paper's NMS structure bounds include the block at maxX/maxY/maxZ. Bukkit boxes exclude max.
                BoundingBox volume=new BoundingBox(box.getMinX(),box.getMinY(),box.getMinZ(),box.getMaxX()+1,box.getMaxY()+1,box.getMaxZ()+1);
                if(p.protectedBoxes().stream().anyMatch(volume::overlaps)) allow=false;
            }
            if (allow && p.protect() && protection.overlaps(w,box)) allow=false;
            if(plugin.debugging()) plugin.hit(w.getName(),x,y,z,e.id(),target+(allow?" 允许结构起点":" 阻止结构起点"));
            return allow?p.perTick():0;
        }
        return 1;
    }

    // Keep at most one deterministic eligible chunk in each grid cell, with a separating margin.
    static boolean eligible(long seed,int cx,int cz,int distance) {
        if (distance<=1) return true;
        int width=distance*2, cellX=Math.floorDiv(cx,width),cellZ=Math.floorDiv(cz,width);
        int dx=(int)(draw(seed,cellX,37,cellZ)*distance);
        int dz=(int)(draw(seed,cellX,83,cellZ)*distance);
        return Math.floorMod(cx,width)==dx && Math.floorMod(cz,width)==dz;
    }
    static double draw(long seed,int x,int y,int z) {
        long h=seed ^ (x*0x9E3779B97F4A7C15L) ^ (y*0xD1B54A32D192ED03L) ^ (z*0x94D049BB133111EBL);
        h=(h^(h>>>30))*0xbf58476d1ce4e5b9L;
        h=(h^(h>>>27))*0x94d049bb133111ebL;
        return ((h^(h>>>31))>>>11)*0x1.0p-53;
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true)
    public void track(AsyncStructureSpawnEvent event) {
        World w=event.getWorld(); Rules rules=plugin.view(w.getName()).structures();
        if (rules.empty()) return;
        String type=Registry.STRUCTURE.getKeyOrThrow(event.getStructure()).toString();
        var box=event.getBoundingBox();
        for(Entry entry:rules.chain(type,"journal")) {
            if(!entry.players().matches(w.getName(),event.getChunkX()*16+8,(int)Math.floor(box.getMinY()),event.getChunkZ()*16+8)) continue;
            journal.begin(w,type,event.getChunkX(),event.getChunkZ(),box,(Integer)entry.value());
            break;
        }
    }

    private static Entry match(List<Entry> candidates,String world,int x,int y,int z) {
        for(Entry e:candidates) if(e.players().matches(world,x,y,z)) return e;
        return null;
    }
    @EventHandler(priority=EventPriority.HIGH)
    public void generate(AsyncStructureGenerateEvent event) {
        World w=event.getWorld(); var view=plugin.view(w.getName());
        Rules rules=view.structures(); boolean mark=view.mobs().needsStructureMark();
        if (rules.empty() && !mark) return;
        String type=Registry.STRUCTURE.getKeyOrThrow(event.getStructure()).toString();
        Context ctx=contexts.get(w.getUID());
        if(ctx==null) return;
        var blocks=rules.rulesFor(rules.blocks,type);
        var spawners=rules.chain(type,"spawner");
        var drops=rules.chain(type,"loot");
        var encounters=rules.rulesFor(rules.encounters,type);
        // The journal decision is sticky from the structure start. Keep capturing later pieces after players leave.
        boolean track=event.getCause()==AsyncStructureGenerateEvent.Cause.WORLD_GENERATION && !rules.chain(type,"journal").isEmpty();
        if (!blocks.isEmpty() || !spawners.isEmpty() || !drops.isEmpty() || track) {
            event.setBlockTransformer(transformer,(region,x,y,z,state,history)->{
                for (Entry rule:blocks.getOrDefault(state.getType(),List.of())) {
                    if(!rule.players().matches(w.getName(),x,y,z)) continue;
                    Replace b=(Replace)rule.value();
                    if (draw(ctx.seed()^rule.id().hashCode(),x,y,z)<b.chance()) {
                        state=b.to().createBlockData().createBlockState();
                        if(plugin.debugging()) plugin.hit(w.getName(),x,y,z,rule.id(),type+" "+b.from()+" → "+b.to());
                    }
                    break;
                }
                if (!spawners.isEmpty() && state instanceof CreatureSpawner cs) {
                    Entry entry=match(spawners,w.getName(),x,y,z);
                    if(entry!=null){
                        Spawner s=(Spawner)entry.value();
                        cs.setSpawnedType(s.type());cs.setMaxSpawnDelay(32767);cs.setMinSpawnDelay(s.min());
                        cs.setMaxSpawnDelay(s.max());cs.setDelay(s.min());cs.setSpawnCount(s.count());cs.setSpawnRange(s.range());
                        if(plugin.debugging()) plugin.hit(w.getName(),x,y,z,entry.id(),type+" 刷怪笼 "+s.type());
                    }
                }
                if (!drops.isEmpty() && state instanceof Container c && state instanceof org.bukkit.loot.Lootable) {
                    Entry drop=match(drops,w.getName(),x,y,z);
                    if(drop!=null) loot.mark(c,type,drop);
                }
                if (track) journal.block(w.getUID(),type,x,y,z,history.getWorld(),state);
                return state;
            });
        }
        if (!encounters.isEmpty() || track || mark) {
            event.setEntityTransformer(transformer,(region,x,y,z,entity,allowed)->{
                if (!allowed) return false;
                if(mark) entity.getPersistentDataContainer().set(ORIGIN,PersistentDataType.STRING,type);
                for (Entry e:encounters.getOrDefault(entity.getType(),List.of())) {
                    if(!e.players().matches(w.getName(),x,y,z)) continue;
                    Encounter s=(Encounter)e.value();
                    if(plugin.debugging()) plugin.hit(w.getName(),x,y,z,e.id(),type+" "+s.from()+" → "+s.to());
                    long seed=ctx.seed() ^ e.id().hashCode();
                    int count=s.min()+(int)(draw(seed,x,y,z)*(s.max()-s.min()+1));
                    if (s.scale()) count=Math.min(128,(int)Math.round(count*(0.5+0.25*ctx.difficulty())));
                    boolean keep=count>0 && s.to()==entity.getType();
                    if (keep) entity.setGlowing(s.glow());
                    for (int i=keep?1:0;i<count;i++) {
                        Entity created=region.spawnEntity(entity.getLocation(),s.to(),org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason.CHUNK_GEN,
                            replacement->{replacement.setGlowing(s.glow());
                                if(mark) replacement.getPersistentDataContainer().set(ORIGIN,PersistentDataType.STRING,type);});
                        if (track) journal.entity(w.getUID(),type,x,y,z,created);
                    }
                    if (keep && track) journal.entity(w.getUID(),type,x,y,z,entity);
                    return keep;
                }
                if (track) journal.entity(w.getUID(),type,x,y,z,entity);
                return true;
            });
        }
    }
}
