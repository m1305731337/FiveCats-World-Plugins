package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

/** Wilderness plant schedule; external season/plant plugins can call grow directly. */
final class Resources {
    record Plant(Material material,Set<Material> soil,int stage,Set<String> seasons,String custom,int ticks){}
    final Map<String,Plant> plants=new HashMap<>();
    final WorldStagePlugin host;
    final Protection guard;
    final String season;
    private int ticks;
    Resources(WorldStagePlugin host,Protection protection,ConfigurationSection s){
        this.host=host;guard=protection;season=s.getString("agriculture.season","default");
        var rows=Rules.section(s,"agriculture.plants");
        for(String id:rows.getKeys(false)){var r=Rules.section(rows,id);Set<Material> soil=EnumSet.noneOf(Material.class);
            for(String v:Rules.strings(r,"soil"))soil.add(Rules.block(v));if(soil.isEmpty())throw Rules.error(r,"soil","需要可种植的地面");
            plants.put(id,new Plant(Rules.block(r.getString("material","")),Set.copyOf(soil),Rules.integer(r,"stage",1,1,Integer.MAX_VALUE),
            Set.copyOf(Rules.strings(r,"seasons")),r.getString("command",""),Rules.integer(r,"interval-ticks",6000,20,864000)));
        }
    }
    boolean grow(String id,Location at,String externalSeason){
        var p=plants.get(id);var w=at.getWorld();if(p==null||w==null||!host.controls(w)||host.stage()<p.stage||
          (!p.seasons.isEmpty()&&!p.seasons.contains(externalSeason))||!w.isChunkLoaded(at.getBlockX()>>4,at.getBlockZ()>>4)||
          !w.getWorldBorder().isInside(at)||guard.claimed(at))return false;
        var b=at.getBlock();if(!b.getType().isAir()||!p.soil.contains(b.getRelative(0,-1,0).getType()))return false;
        if(p.custom.isBlank())b.setType(p.material,false);
        else Bukkit.dispatchCommand(Bukkit.getConsoleSender(),p.custom.replace("{world}",w.getName()).replace("{x}",""+at.getBlockX()).replace("{y}",""+at.getBlockY()).replace("{z}",""+at.getBlockZ()));
        return true;
    }
    void tick(){
        ticks+=20;var rng=ThreadLocalRandom.current();
        for(var e:plants.entrySet())if(ticks%e.getValue().ticks<20)for(World w:Bukkit.getWorlds())if(host.controls(w)&&!w.getPlayers().isEmpty()){
            var player=w.getPlayers().get(rng.nextInt(w.getPlayers().size()));int x=player.getLocation().getBlockX()+rng.nextInt(-40,41),z=player.getLocation().getBlockZ()+rng.nextInt(-40,41);
            if(!w.isChunkLoaded(x>>4,z>>4))continue;
            grow(e.getKey(),new Location(w,x,w.getHighestBlockYAt(x,z,HeightMap.MOTION_BLOCKING_NO_LEAVES)+1,z),season);
        }
    }
}
