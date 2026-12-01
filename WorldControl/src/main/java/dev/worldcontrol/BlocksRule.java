package dev.worldcontrol;

import java.util.*;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.block.Biome;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.scoreboard.Team;

/** Immutable after compilation. No Bukkit world or location object is cached here. */
final class BlocksRule {
    enum Kind { UPDATE, GROWTH, PLACE, BREAK, INTERACT, EXPLOSION, PISTON, REPLACE, VEIN, RETRO }
    enum Action { PHYSICS, REDSTONE, FALLING, FLUID_FLOW, FLUID_SOURCE, FLUID_MIX, GROWTH, SPREAD, LEAVES_DECAY, FORMATION }
    enum Direction { ANY, HORIZONTAL, VERTICAL }
    enum Shape { UNIFORM, TRIANGLE, CUSTOM }
    record Band(int min, int max, double weight) {}
    final Kind kind;
    final String id;
    final PlayerContexts.Filter proximity;
    final boolean global, exclusive, allow, playerOnly, skipTiles, automatic, bone, needPlayer;
    final Boolean op;
    final Action action;
    final Set<Material> types, bases;
    final Set<String> explosions, gameModes, teams;
    final Set<NamespacedKey> biomes, excluded;
    final String permission, withoutPermission;
    final World.Environment environment;
    final Material target;
    final Direction direction;
    final Shape shape;
    final List<Band> bands;
    final int extraBudget, y0, y1, age, boneAge, height, count, size, radius, cx, cz, x0,x1,z0,z1;
    final double chance, discard, rate, boneChance;
    final boolean explicitBounds;

    BlocksRule(Spec spec) {
        id=spec.id();
        global=spec.global();
        ConfigurationSection c=spec.data();
        kind=choice(Kind.class, c.getString("kind", ""));
        proximity=PlayerContexts.Filter.from(c);
        exclusive=bool(c,"exclusive",false);
        allow=bool(c,"allow",false);
        action=kind==Kind.UPDATE?choice(Action.class,c.getString("action","")):null;
        types=materials(c,kind==Kind.VEIN?"hosts":"source");
        if (types.isEmpty() && (!(kind==Kind.UPDATE || kind==Kind.EXPLOSION || kind==Kind.PISTON) || !c.contains("source")))
            throw new IllegalArgumentException("source/hosts 必须指定具体方块，通配请显式填写 '*'");
        bases=materials(c,"whitelist-above");
        direction=choice(Direction.class,c.getString("direction","any"));
        target=switch(kind) { case VEIN,REPLACE,RETRO -> mat(c.getString("target","")); default -> null; };
        biomes=keys(c,"biomes");
        excluded=keys(c,"exclude-biomes");
        environment=c.contains("environment")?choice(World.Environment.class,c.getString("environment","")):null;
        y0=integer(c,"min-height",kind==Kind.VEIN?-64:-2032,-2032,2031);
        y1=integer(c,"max-height",kind==Kind.VEIN?64:2031,-2032,2031);
        if(y0>y1) throw new IllegalArgumentException("min-height 大于 max-height");
        chance=number(c,"chance",1,0,1);
        discard=number(c,"discard-chance-on-air-exposure",0,0,1);
        rate=number(c,"rate",1,0,64); extraBudget=integer(c,"extra-samples-per-tick",2048,1,65536);
        age=integer(c,"max-age",Integer.MAX_VALUE,0,Integer.MAX_VALUE);
        height=integer(c,"max-height-blocks",Integer.MAX_VALUE,1,Integer.MAX_VALUE);
        bone=bool(c,"bonemeal.enabled",true);
        boneChance=number(c,"bonemeal.chance",1,0,1);
        boneAge=integer(c,"bonemeal.max-age",age,0,Integer.MAX_VALUE);
        size=integer(c,"size",8,1,512);
        count=integer(c,"count",1,0,512);
        shape=choice(Shape.class,c.getString("distribution","uniform"));
        bands=readBands(c,y0,y1);
        if(shape==Shape.CUSTOM && bands.isEmpty()) throw new IllegalArgumentException("CUSTOM 需要 bands");
        playerOnly=bool(c,"placed-only",false);
        skipTiles=bool(c,"skip-tile-entities",true); automatic=bool(c,"automatic",false);
        cx=integer(c,"center-chunk-x",0,-1875000,1875000);
        cz=integer(c,"center-chunk-z",0,-1875000,1875000);
        explicitBounds=c.contains("min-chunk-x")||c.contains("min-chunk-z")||c.contains("max-chunk-x")||c.contains("max-chunk-z");
        if(explicitBounds && !(c.contains("min-chunk-x")&&c.contains("min-chunk-z")&&c.contains("max-chunk-x")&&c.contains("max-chunk-z")))
            throw new IllegalArgumentException("区块矩形需要全部四个 min/max-chunk-x/z 字段");
        radius=integer(c,"radius-chunks",8,0,1875000);
        x0=integer(c,"min-chunk-x",-1875000,-1875000,1875000); x1=integer(c,"max-chunk-x",1875000,-1875000,1875000);
        z0=integer(c,"min-chunk-z",-1875000,-1875000,1875000); z1=integer(c,"max-chunk-z",1875000,-1875000,1875000);
        if(x0>x1 || z0>z1) throw new IllegalArgumentException("区块矩形边界倒置");
        explosions=upper(c,"causes");
        gameModes=upper(c,"game-modes");
        for(String mode:gameModes) GameMode.valueOf(mode);
        teams=Set.copyOf(strings(c,"teams"));
        permission=c.getString("permission","");
        withoutPermission=c.getString("without-permission","");
        op=c.contains("op")?bool(c,"op",false):null;
        needPlayer=op!=null||!permission.isEmpty()||!withoutPermission.isEmpty()||!gameModes.isEmpty()||!teams.isEmpty();
        if(needPlayer && kind!=Kind.PLACE && kind!=Kind.BREAK && kind!=Kind.INTERACT)
            throw new IllegalArgumentException("该规则没有可用的玩家操作上下文");
    }
    static <T extends Enum<T>> T choice(Class<T> cls,String s) {
        return Enum.valueOf(cls,s.replace('-','_').toUpperCase(Locale.ROOT));
    }
    private static boolean bool(ConfigurationSection c,String key,boolean def) {
        if(!c.contains(key)) return def;
        if(!c.isBoolean(key)) throw new IllegalArgumentException(key+" 必须为 true/false");
        return c.getBoolean(key);
    }
    static int integer(ConfigurationSection c,String key,int def,int min,int max) {
        if(!c.contains(key)) return def;
        Object value=c.get(key);
        if(!(value instanceof Number n)||!Double.isFinite(n.doubleValue())||n.doubleValue()!=Math.rint(n.doubleValue())
            ||n.doubleValue()<min||n.doubleValue()>max) throw new IllegalArgumentException(key+" 必须是 "+min+" 到 "+max+" 的整数");
        return n.intValue();
    }
    static double number(ConfigurationSection c,String key,double def,double min,double max) {
        if(!c.contains(key)) return def;
        if(!(c.get(key) instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()<min || n.doubleValue()>max)
            throw new IllegalArgumentException(key+" 超出 "+min+" 到 "+max+" 范围");
        return n.doubleValue();
    }
    static List<String> strings(ConfigurationSection c,String key) {
        Object raw=c.get(key);
        if(raw==null) return List.of();
        if(raw instanceof String single && !single.isBlank()) return List.of(single);
        if(!(raw instanceof List<?> list)) throw new IllegalArgumentException(key+" 需要字符串或列表");
        List<String> result=new ArrayList<>();
        for(Object v:list) {
            if(!(v instanceof String s) || s.isBlank()) throw new IllegalArgumentException(key+" 含无效条目");
            result.add(s);
        }
        return result;
    }
    private static Set<String> upper(ConfigurationSection c,String key) {
        Set<String> out=new HashSet<>();
        for(String token:strings(c,key)) out.add(token.toUpperCase(Locale.ROOT).replace('-','_'));
        return Set.copyOf(out);
    }
    private static Set<NamespacedKey> keys(ConfigurationSection c,String key) {
        Set<NamespacedKey> out=new HashSet<>();
        for(String token:strings(c,key)) {
            NamespacedKey ns=NamespacedKey.fromString(token);
            if(ns==null) throw new IllegalArgumentException("无效群系 ID "+token);
            out.add(ns);
        }
        return Set.copyOf(out);
    }
    private static Set<Material> materials(ConfigurationSection c,String key) {
        Set<Material> out=EnumSet.noneOf(Material.class);
        List<String> values=strings(c,key);
        if(values.contains("*")) {
            if(values.size()!=1||!key.equals("source")) throw new IllegalArgumentException("通配 * 只能单独写在 source");
            return Set.of();
        }
        if(c.contains(key)&&values.isEmpty()) throw new IllegalArgumentException(key+" 列表不能为空");
        for(String token:values) out.add(mat(token));
        return Collections.unmodifiableSet(out);
    }
    private static Material mat(String input) {
        Material m=Material.matchMaterial(input);
        if(m==null||!m.isBlock()||m.isLegacy()) throw new IllegalArgumentException("无效方块 ID "+input);
        return m;
    }
    private static List<Band> readBands(ConfigurationSection c,int lo,int hi) {
        List<Band> out=new ArrayList<>();
        for(Map<?,?> entry:c.getMapList("bands")) {
            if(!(entry.get("min") instanceof Number a)||!(entry.get("max") instanceof Number b)||!(entry.get("weight") instanceof Number w)
                ||a.doubleValue()!=a.intValue()||b.doubleValue()!=b.intValue()||a.intValue()<lo||b.intValue()>hi||
                b.intValue()<a.intValue()||!Double.isFinite(w.doubleValue())||w.doubleValue()<=0||w.doubleValue()>1e9)
                throw new IllegalArgumentException("bands 需要有效 min、max 和正 weight，且须在 Y 范围内");
            out.add(new Band(a.intValue(),b.intValue(),w.doubleValue()));
        }
        return List.copyOf(out);
    }
    boolean inRegion(int x,int z) {
        if(explicitBounds) return x>=x0 && x<=x1 && z>=z0 && z<=z1;
        long dx=(long)x-cx,dz=(long)z-cz;
        return dx*dx+dz*dz<=(long)radius*radius;
    }
    boolean context(int y,World.Environment env) { return y>=y0 && y<=y1 && (environment==null||env==environment); }
    boolean needsBiome() { return !biomes.isEmpty()||!excluded.isEmpty(); }
    boolean biome(Biome b) {
        NamespacedKey key=b.getKey();
        return (biomes.isEmpty()||biomes.contains(key)) && !excluded.contains(key);
    }
    boolean at(Block block) {
        return context(block.getY(),block.getWorld().getEnvironment()) && (!needsBiome()||biome(block.getBiome()))
            && proximity.matches(block.getWorld().getName(),block.getX(),block.getY(),block.getZ());
    }
    boolean permitsPlayer(Player p) {
        if(!needPlayer) return true;
        if(p==null || (op!=null&&p.isOp()!=op) || (!gameModes.isEmpty()&&!gameModes.contains(p.getGameMode().name()))
           || (!permission.isEmpty()&&!p.hasPermission(permission)) || (!withoutPermission.isEmpty()&&p.hasPermission(withoutPermission))) return false;
        if(teams.isEmpty()) return true;
        Team t=Objects.requireNonNull(Bukkit.getScoreboardManager()).getMainScoreboard().getEntryTeam(p.getName());
        return t!=null&&teams.contains(t.getName());
    }
}

