package cn.fivecats.worldstage.world;

import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import java.util.*;

final class OreRules {
    record Ore(int stage, Material mask){}
        record Mine(String id,Rules.Box box,long delay,double inner,double outer,int cx,int cz,List<Material> refill,
                long hotspotPeriod,int hotspotRadius,double speed){
        boolean contains(org.bukkit.Location loc){
            double d=Math.max(Math.abs((double)loc.getBlockX()-cx),Math.abs((double)loc.getBlockZ()-cz));return box.contains(loc)&&d>=inner&&d<=outer;
        }
        int[] hotspot(long now){
            if(hotspotPeriod<=0)return null;
            Random random=new Random(Objects.hash(id,box.world(),now/hotspotPeriod));
            int x=random.nextInt(box.x1(),box.x2()+1),z=random.nextInt(box.z1(),box.z2()+1);
            return new int[]{x,z};
        }
        long delayAt(org.bukkit.Location loc,long now){int[] spot=hotspot(now);
            return spot!=null&&Math.hypot(loc.getX()-spot[0],loc.getZ()-spot[1])<=hotspotRadius?(long)(delay/speed):delay;}
    }
    final Map<Material,Ore> ores=new EnumMap<>(Material.class);
    final Map<String,Set<Material>> tools=new HashMap<>();
    final Map<Material,Integer> place=new EnumMap<>(Material.class), use=new EnumMap<>(Material.class);
    final List<Rules.Box> excludes=new ArrayList<>();
    final Map<String,Mine> mines=new LinkedHashMap<>();
    final int budget; final double tps;
    final boolean enabled,old,restrictWild,restrictClaims;
    OreRules(ConfigurationSection c) {
        restrictWild=c.getBoolean("break-rules.wilderness",true);restrictClaims=c.getBoolean("break-rules.claims",true);enabled=c.getBoolean("seal.enabled",true);old=c.getBoolean("seal.scan-existing",true);
        budget=Rules.integer(c,"seal.edits-per-tick",96,1,16384);tps=Rules.number(c,"seal.minimum-tps",18,0,20);
        var section=Rules.section(c,"ores");
        for(String k:section.getKeys(false)){
            var o=Rules.section(section,k);
            var mat=Rules.block(k);var mask=Rules.block(o.getString("mask",""));
            if(mat==mask) throw Rules.error(o,"mask","伪装等于原矿");
            ores.put(mat,new Ore(Rules.integer(o,"stage",1,1,Integer.MAX_VALUE),mask));
        }
        for(var o:ores.values()) if(ores.containsKey(o.mask())) throw Rules.error(section,"mask","伪装本身不能是受控矿");
        var ts=Rules.section(c,"tools");
        for(String k:ts.getKeys(false)) {
            String id=k.startsWith("cloud:")?k:k.contains(":")?Rules.key(k).toString():Rules.material(k).name();
            Set<Material> allowed=EnumSet.noneOf(Material.class);
            for(String v:Rules.strings(ts,k)) allowed.add(Rules.block(v));
            tools.put(id,Set.copyOf(allowed));
        }
        readUnlock(c,"place-unlock",place);readUnlock(c,"use-unlock",use);
        var ex=Rules.section(c,"protected-boxes");
        for(String k:ex.getKeys(false)) excludes.add(Rules.Box.read(Rules.section(ex,k)));
        var ms=Rules.section(c,"mines");
        for(String k:ms.getKeys(false)) {
            var s=Rules.section(ms,k);
                        double inner=Rules.number(s,"ring-min",0,0,30000000),outer=Rules.number(s,"ring-max",30000000,inner,30000000);
            var materials=new ArrayList<Material>();for(String mat:Rules.strings(s,"refill")){var m=Rules.block(mat);if(!ores.containsKey(m))throw Rules.error(s,"refill","需要 ores 中的矿物");materials.add(m);}
            var box=Rules.Box.read(s);if(box.x2()==Integer.MAX_VALUE||box.z2()==Integer.MAX_VALUE)throw Rules.error(s,"max","世界坐标越界");
            mines.put(k,new Mine(k,box,1000L*Rules.integer(s,"seconds",86400,1,31536000),inner,outer,s.getInt("center-x",0),s.getInt("center-z",0),List.copyOf(materials),
                1000L*Rules.integer(s,"hotspot-period",0,0,31536000),Rules.integer(s,"hotspot-radius",8,1,10000),Rules.number(s,"hotspot-speed",2,1,100)));
        }
    }
    static void readUnlock(ConfigurationSection c,String path,Map<Material,Integer> result) {
        var sec=Rules.section(c,path);
        for(String k:sec.getKeys(false)) result.put(Rules.block(k),Rules.integer(sec,k,1,1,Integer.MAX_VALUE));
    }
}
