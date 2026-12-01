package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import org.bukkit.*;
import org.bukkit.block.Biome;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.EntityType;
import java.io.File;
import java.util.*;

final class Rules {
    static YamlConfiguration yaml(WorldStagePlugin host, String name) throws Exception {
        File f = new File(host.getDataFolder(), name);
        if (!f.exists()) host.saveResource(name, false);
        YamlConfiguration y = new YamlConfiguration();
        y.load(f);
        return y;
    }
    static ConfigurationSection section(ConfigurationSection y, String key) {
        ConfigurationSection s = y.getConfigurationSection(key);
        if (s == null) throw error(y,key,"需要配置段");
        return s;
    }
    static IllegalArgumentException error(ConfigurationSection y,String key,String msg) {
        return new IllegalArgumentException((y.getCurrentPath().isEmpty()?"":y.getCurrentPath()+".")+key+" "+msg);
    }
    static int integer(ConfigurationSection y, String key, int fallback, int min, int max) {
        if(!y.contains(key)) return fallback;
        if(!y.isInt(key)) throw error(y,key,"需要整数");
        int n = y.getInt(key);
        if(n<min||n>max) throw error(y,key,"超出范围 "+min+".."+max);
        return n;
    }
    static double number(ConfigurationSection y, String key, double fallback,double min,double max) {
        if(!y.contains(key)) return fallback;
        if(!(y.get(key) instanceof Number)) throw error(y,key,"需要数字");
        double n=y.getDouble(key);
        if(!Double.isFinite(n)||n<min||n>max) throw error(y,key,"超出范围 "+min+".."+max);
        return n;
    }
    static List<String> strings(ConfigurationSection y,String key) {
        if(!y.contains(key)) return List.of();
        if(!y.isList(key)) throw error(y,key,"需要列表");
        for(Object e:y.getList(key)) if(!(e instanceof String)) throw error(y,key,"列表项需要字符串");
        return y.getStringList(key);
    }
    static Material material(String key) {
        Material m=Material.matchMaterial(key);
        if(m==null || m.isAir() || m.isLegacy()) throw new IllegalArgumentException("未知材料 "+key);
        return m;
    }
    static Material block(String key) {
        Material m=material(key);
        if(!m.isBlock()) throw new IllegalArgumentException("不是方块 "+key);
        return m;
    }
    static EntityType entity(String key) {
        NamespacedKey k=key(key);
        EntityType t=Registry.ENTITY_TYPE.get(k);
        if(t==null || !t.isAlive() || !t.isSpawnable()) throw new IllegalArgumentException("未知生物 "+key);
        return t;
    }
    static NamespacedKey key(String raw) {
        NamespacedKey k=NamespacedKey.fromString(raw.toLowerCase(Locale.ROOT));
        if(k==null) throw new IllegalArgumentException("非法注册名 "+raw);
        return k;
    }
    static int stageKey(String raw) {
        int n=Integer.parseInt(raw);
        if(n<1) throw new IllegalArgumentException("阶段必须是正整数 "+raw);
        return n;
    }
    record Box(String world,int x1,int y1,int z1,int x2,int y2,int z2) {
        static Box read(ConfigurationSection s) {
            String w=s.getString("world","");
            List<Integer> min=s.getIntegerList("min"),max=s.getIntegerList("max");
            if(w.isBlank()||min.size()!=3||max.size()!=3) throw error(s,"world/min/max","需要世界和两组 XYZ");
            for(int i=0;i<3;i++) if(min.get(i)>max.get(i)) throw error(s,"min/max","最小坐标大于最大坐标");
            return new Box(w,min.get(0),min.get(1),min.get(2),max.get(0),max.get(1),max.get(2));
        }
        boolean contains(Location l) {
            return world.equals(l.getWorld().getName()) && l.getBlockX()>=x1 && l.getBlockX()<=x2 &&
              l.getBlockY()>=y1 && l.getBlockY()<=y2 && l.getBlockZ()>=z1 && l.getBlockZ()<=z2;
        }
    }
}
