package dev.worldcontrol;

import org.bukkit.*;
import org.bukkit.block.Biome;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.*;
import org.bukkit.event.entity.CreatureSpawnEvent.SpawnReason;
import org.bukkit.generator.structure.GeneratedStructure;
import org.bukkit.generator.structure.Structure;
import java.util.*;
import java.lang.reflect.Method;

final class MobsRules {
    enum Kind { SPAWN, LIMIT, MODIFY, BLOCK_CHANGE, DAMAGE, TARGET, TRANSFORM, BARTER, BREED, SUMMON, SPAWNER, TRIAL }
    record Limits(int chunk, int world) {}
    record Behavior(boolean allow, Set<Material> blocks, Set<EntityType> targets, Set<String> causes) {}
    record Breed(boolean allow, int cooldown, Set<Material> foods) {}
    record Summon(boolean allow, String permission, Boolean op, int minLevel, int maxLevel) {}
    record Rule(String id, Kind kind, Set<EntityType> types, Filter filter, Object value, int priority, int order) {}

    static final class Filter {
        final Set<String> reasons;
        final Set<Biome> biomes, exclude;
        final Set<Structure> structures;
        final int minY, maxY, minLight, maxLight;
        final int[] box;
        final double playerRadius;
        final PlayerContexts.Filter proximity;
        Filter(ConfigurationSection s) {
            proximity=PlayerContexts.Filter.from(s);
            reasons = new HashSet<>();
            for (String r : strings(s,"reasons")) {
                String reason = upper(r);
                if (!reason.equals("STRUCTURE") && !reason.equals("CHUNK_GEN")) SpawnReason.valueOf(reason);
                reasons.add(reason);
            }
            biomes = keys(s, "biomes", Registry.BIOME);
            exclude = keys(s, "exclude-biomes", Registry.BIOME);
            structures = keys(s, "structures", Registry.STRUCTURE);
            minY = integer(s,"min-y",Integer.MIN_VALUE,Integer.MIN_VALUE,Integer.MAX_VALUE);
            maxY = integer(s,"max-y",Integer.MAX_VALUE,minY,Integer.MAX_VALUE);
            minLight = integer(s,"min-light",0,0,15);
            maxLight = integer(s,"max-light",15,minLight,15);
            playerRadius = number(s,"nearby-player-radius",0,0,256);
            if (s.contains("region")) {
                List<?> coords = s.getList("region");
                if(coords == null || coords.size()!=6) throw new IllegalArgumentException("region 需要 [x1,y1,z1,x2,y2,z2]");
                box = new int[6];
                for (int i=0; i<6; i++) {
                    if (!(coords.get(i) instanceof Integer n)) throw new IllegalArgumentException("region 坐标必须为整数");
                    box[i]=n;
                }
                for(int i=0; i<3; i++) if(box[i]>box[i+3]) {
                    int tmp=box[i]; box[i]=box[i+3]; box[i+3]=tmp;
                }
            } else box=null;
        }
        boolean matches(Location l, String reason) {return matches(l,reason,null);}
        boolean staticMatch(String world,int x,int y,int z,String reason) {
            if(!reasons.isEmpty() && !reasons.contains(reason) && !("STRUCTURE".equals(reason) && reasons.contains("CHUNK_GEN")))return false;
            if(y<minY || y>maxY)return false;
            if(box!=null && (x<box[0] || y<box[1] || z<box[2] || x>box[3] || y>box[4] || z>box[5]))return false;
            return proximity.matches(world,x,y,z);
        }
        boolean needsLive() {return !biomes.isEmpty() || !exclude.isEmpty() || !structures.isEmpty() || minLight>0 || maxLight<15 || playerRadius>0;}
        boolean matches(Location l, String reason,String structureId) {
            if(!staticMatch(l.getWorld().getName(),l.getBlockX(),l.getBlockY(),l.getBlockZ(),reason))return false;
            boolean structureSource="STRUCTURE".equals(reason);
            if(!biomes.isEmpty() || !exclude.isEmpty()) {
                Biome biome=l.getBlock().getBiome();
                if((!biomes.isEmpty() && !biomes.contains(biome)) || exclude.contains(biome)) return false;
            }
            if (minLight>0 || maxLight<15) {
                int light=l.getBlock().getLightLevel();
                if(light<minLight || light>maxLight) return false;
            }
            if (playerRadius>0 && l.getWorld().getNearbyPlayers(l,playerRadius).isEmpty()) return false;
            if(structures.isEmpty())return true;
            if(structureId!=null) {
                for(Structure st:structures)if(st.getKey().toString().equals(structureId))return true;
                return false;
            }
            return !structureSource && insideStructure(l,structures);
        }
    }
    static boolean insideStructure(Location l, Set<Structure> types) {
        World w=l.getWorld();
        if(!w.isChunkLoaded(l.getBlockX()>>4,l.getBlockZ()>>4)) return false;
        for(GeneratedStructure structure : w.getStructures(l.getBlockX()>>4,l.getBlockZ()>>4)) {
            if((types.isEmpty() || types.contains(structure.getStructure())) &&
                    structure.getBoundingBox().contains(l.getX(),l.getY(),l.getZ())) return true;
        }
        return false;
    }
    static Rule parse(Spec in, int order) {
        ConfigurationSection s=in.data();
        Kind kind=Kind.valueOf(upper(required(s,"kind")));
        checkFields(s,kind);
        Set<EntityType> types=selector(s);
        Filter filter=new Filter(s);
        int priority=(filter.box!=null ? 8 : !filter.biomes.isEmpty() || !filter.exclude.isEmpty() ? 4 : 0)+(in.global()?0:2)+(filter.reasons.isEmpty()?0:1);
        Object value=switch(kind) {
            case SPAWN -> bool(s,"allow",false);
            case LIMIT -> {
                int chunk=integer(s,"per-chunk",-1,-1,Integer.MAX_VALUE);
                int world=integer(s,"per-world",-1,-1,Integer.MAX_VALUE);
                if(chunk<0 && world<0) throw new IllegalArgumentException("limit 需要 per-chunk 或 per-world");
                yield new Limits(chunk,world);
            }
            case MODIFY -> new MobsProfile(s);
            case BLOCK_CHANGE, DAMAGE, TARGET, TRANSFORM, BARTER -> {
                Set<String> causes=new HashSet<>();
                for(String c:strings(s,"causes")) {
                    String cause=upper(c);
                    if(kind==Kind.DAMAGE && !cause.equals("CACTUS")) org.bukkit.event.entity.EntityDamageEvent.DamageCause.valueOf(cause);
                    if(kind==Kind.TARGET) org.bukkit.event.entity.EntityTargetEvent.TargetReason.valueOf(cause);
                    if(kind==Kind.TRANSFORM) org.bukkit.event.entity.EntityTransformEvent.TransformReason.valueOf(cause);
                    causes.add(cause);
                }
                yield new Behavior(bool(s,"allow",false),materials(s,"blocks"), keys(s,"targets",Registry.ENTITY_TYPE),causes);
            }
            case BREED -> new Breed(bool(s,"allow",true), integer(s,"cooldown-ticks",-1,-1,Integer.MAX_VALUE),materials(s,"foods"));
            case SUMMON -> {
                int min=integer(s,"min-permission-level",0,0,4),max=integer(s,"max-permission-level",4,min,4);
                if(min>0 || max<4)MobsLevels.prepare();
                yield new Summon(bool(s,"allow",false),s.getString("permission"),s.contains("op")?bool(s,"op",false):null,min,max);
            }
            case SPAWNER -> new MobsSpawners.Standard(s);
            case TRIAL -> new MobsSpawners.Trial(s);
        };
        return new Rule(in.id(),kind,types,filter,value,priority,order);
    }
    private static void checkFields(ConfigurationSection s,Kind kind) {
        var common=Set.of("kind","active","inherit","exclusive","entity","entities","category","reasons","biomes","exclude-biomes",
                "region","structures","min-y","max-y","min-light","max-light","nearby-player-radius","near-player");
        Set<String> extra=switch(kind) {
            case SPAWN -> Set.of("allow");
            case LIMIT -> Set.of("per-chunk","per-world");
            case MODIFY -> Set.of("attributes","effects","equipment","name","name-visible","silent","ai","movement","targeting",
                    "burn-in-sunlight","glowing","lifetime-ticks","health-per-nearby-player","player-radius","difficulty-health-multiplier","loot-table");
            case BLOCK_CHANGE -> Set.of("allow","blocks");
            case DAMAGE -> Set.of("allow","causes");
            case TARGET, TRANSFORM -> Set.of("allow","targets","causes");
            case BARTER -> Set.of("allow");
            case BREED -> Set.of("allow","foods","cooldown-ticks");
            case SUMMON -> Set.of("allow","permission","op","min-permission-level","max-permission-level");
            case SPAWNER -> Set.of("allow","min-delay","max-delay","count","range","total-spawns","total-kills","on-exhausted","allow-type-change","silk-touch","label");
            case TRIAL -> Set.of("allow","waves","wait-for-clear","simultaneous","interval","range","reward-min-players","reward-nearby-permission","reward-tables");
        };
        for(String key:s.getKeys(false)) if(!common.contains(key) && !extra.contains(key))
            throw new IllegalArgumentException(kind+" 不支持字段 "+key);
    }
    static Set<EntityType> selector(ConfigurationSection s) {
        Set<EntityType> explicit=keys(s,"entities", Registry.ENTITY_TYPE);
        if(s.contains("entity")) explicit.add(key(Registry.ENTITY_TYPE,required(s,"entity")));
        SpawnCategory cat=s.contains("category")?SpawnCategory.valueOf(upper(required(s,"category"))):null;
        Set<EntityType> selected=EnumSet.noneOf(EntityType.class);
        for(EntityType t:EntityType.values()) {
            Class<?> c=t.getEntityClass();
            if(c==null || !LivingEntity.class.isAssignableFrom(c) || t==EntityType.PLAYER) continue;
            if(!explicit.isEmpty() && !explicit.contains(t)) continue;
            if(cat!=null && Categories.ALL.get(t)!=cat) continue;
            selected.add(t);
        }
        if(selected.isEmpty()) throw new IllegalArgumentException("没有匹配的生物类型");
        return Set.copyOf(selected);
    }
    // Paper's pre-spawn event exposes an EntityType before there is an Entity. Read the
    // server's category registry once so classification also covers striders and golems.
    private static final class Categories {
        static final Map<EntityType,SpawnCategory> ALL=load();
        private static Map<EntityType,SpawnCategory> load() {
            try {
                Method toNms=Class.forName("org.bukkit.craftbukkit.entity.CraftEntityType").getMethod("bukkitToMinecraft",EntityType.class);
                Method category=toNms.getReturnType().getMethod("getCategory");
                Method toBukkit=Class.forName("org.bukkit.craftbukkit.util.CraftSpawnCategory").getMethod("toBukkit",category.getReturnType());
                Map<EntityType,SpawnCategory> out=new EnumMap<>(EntityType.class);
                for(EntityType t:EntityType.values()) if(t.getEntityClass()!=null && LivingEntity.class.isAssignableFrom(t.getEntityClass()))
                    out.put(t,(SpawnCategory)toBukkit.invoke(null,category.invoke(toNms.invoke(null,t))));
                return Map.copyOf(out);
            } catch(ReflectiveOperationException e) {
                throw new IllegalStateException("无法读取当前 Paper 的生成类别，请使用 Paper 1.21.11",e);
            }
        }
    }
    static String required(ConfigurationSection s,String p) {
        if(!(s.get(p) instanceof String v) || v.isBlank()) throw new IllegalArgumentException("缺少或无效字段 "+p);
        return v;
    }
    static String upper(String v) {return v.toUpperCase(Locale.ROOT).replace('-','_');}
    static boolean bool(ConfigurationSection s,String p,boolean d) {
        if(s.contains(p) && !(s.get(p) instanceof Boolean)) throw new IllegalArgumentException(p+" 需要 true 或 false");
        return s.getBoolean(p,d);
    }
    static double number(ConfigurationSection s,String p,double d,double min,double max) {
        if(!s.contains(p)) return d;
        if(!(s.get(p) instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()<min || n.doubleValue()>max)
            throw new IllegalArgumentException(p+" 数值必须在 "+min+" 至 "+max+" 内");
        return n.doubleValue();
    }
    static int integer(ConfigurationSection s,String p,int d,int min,int max) {
        double n=number(s,p,d,min,max);
        if (Math.rint(n)!=n) throw new IllegalArgumentException(p+" 需要整数");
        return (int)n;
    }
    static List<String> strings(ConfigurationSection s,String p) {
        if(!s.contains(p)) return List.of();
        if(s.get(p) instanceof String v) return List.of(v);
        List<?> raw=s.getList(p);
        if(raw==null || raw.stream().anyMatch(v->!(v instanceof String))) throw new IllegalArgumentException(p+" 需要 ID 列表");
        return s.getStringList(p);
    }
    static <T extends Keyed> T key(Registry<T> registry,String v) {
        NamespacedKey key=NamespacedKey.fromString(v.toLowerCase(Locale.ROOT));
        T value=key==null?null:registry.get(key);
        if(value==null) throw new IllegalArgumentException("未知 ID "+v);
        return value;
    }
    static <T extends Keyed> Set<T> keys(ConfigurationSection s,String p,Registry<T> r) {
        Set<T> out=new HashSet<>();
        for(String v:strings(s,p)) out.add(key(r,v));
        return out;
    }
    static Material material(String id) {
        Material m=Material.matchMaterial(id);
        if(m==null || m.isLegacy()) throw new IllegalArgumentException("未知物品/方块 "+id);
        return m;
    }
    static Set<Material> materials(ConfigurationSection s,String p) {
        Set<Material> r=EnumSet.noneOf(Material.class);
        for(String v:strings(s,p)) r.add(material(v));
        return r;
    }
    static ConfigurationSection section(ConfigurationSection s,String p) {
        ConfigurationSection result=s.getConfigurationSection(p);
        if(result==null) throw new IllegalArgumentException(p+" 需要 YAML 键值段");
        return result;
    }
}

