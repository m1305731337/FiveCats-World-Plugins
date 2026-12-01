package cn.fivecats.worldstage;

import java.sql.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.event.*;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.persistence.PersistentDataType;

/** Counts previously loaded chunks inside the current stage's square border. */
final class Exploration implements Listener {
    private final WorldStagePlugin host;
    private record Cell(String world,int x,int z){}
    private final Set<Cell> pending=new HashSet<>();
    Exploration(WorldStagePlugin host){this.host=host;}
    static void schema(Connection c)throws SQLException{
        try(var s=c.createStatement()){s.executeUpdate("CREATE TABLE IF NOT EXISTS ws_world_explored (season BIGINT NOT NULL,world_id VARCHAR(40) NOT NULL,x INTEGER NOT NULL,z INTEGER NOT NULL,PRIMARY KEY(season,world_id,x,z))");}
    }
    boolean enabled(){return host.current().conditions().stream().anyMatch(c->c.type().equals("exploration"));}
    @EventHandler public void loaded(ChunkLoadEvent e){if(enabled()&&host.controls(e.getWorld()))offer(e.getChunk());}
    void reset(){pending.clear();if(enabled())for(World w:Bukkit.getWorlds())if(host.controls(w))for(Chunk c:w.getLoadedChunks())offer(c);}
    private void offer(Chunk c){pending.add(new Cell(c.getWorld().getUID().toString(),c.getX(),c.getZ()));}
    private record Area(String world,int minX,int maxX,int minZ,int maxZ){long size(){return (maxX-minX+1L)*(maxZ-minZ+1L);}}
    void flush(){
        if(!enabled()||pending.isEmpty())return;
        var batch=Set.copyOf(pending);pending.clear();CoreState scope=host.state();String epoch=host.epoch();
        Map<String,List<Area>> queries=new HashMap<>();
        for(Condition c:host.current().conditions())if(c.type().equals("exploration")){
            var areas=new ArrayList<Area>();
            for(World w:Bukkit.getWorlds())if(host.controls(w)&&(c.target().equals("*")||c.target().equalsIgnoreCase(w.getName()))){
                var border=w.getWorldBorder();var o=border.getCenter();double r=w.getPersistentDataContainer().getOrDefault(new NamespacedKey(host,"border_radius"),PersistentDataType.DOUBLE,border.getSize()/2);
                areas.add(new Area(w.getUID().toString(),(int)Math.floor((o.getX()-r)/16),(int)Math.floor(Math.nextDown(o.getX()+r)/16),(int)Math.floor((o.getZ()-r)/16),(int)Math.floor(Math.nextDown(o.getZ()+r)/16)));
            }queries.put(c.id(),areas);
        }
        host.async(c->{
            if(!host.matchesEpoch(c,epoch)||host.store().read(c).season()!=scope.season())return false;
            String prefix=c.getMetaData().getDatabaseProductName().toLowerCase(Locale.ROOT).contains("sqlite")?"INSERT OR IGNORE":"INSERT IGNORE";
            try(var s=c.prepareStatement(prefix+" INTO ws_world_explored VALUES(?,?,?,?)")){
                for(Cell v:batch){s.setLong(1,scope.season());s.setString(2,v.world());s.setInt(3,v.x());s.setInt(4,v.z());s.addBatch();}s.executeBatch();
            }
            for(var q:queries.entrySet()){
                long seen=0,total=0;for(Area a:q.getValue()){
                    total+=a.size();try(var s=c.prepareStatement("SELECT COUNT(*) FROM ws_world_explored WHERE season=? AND world_id=? AND x BETWEEN ? AND ? AND z BETWEEN ? AND ?")){
                        s.setLong(1,scope.season());s.setString(2,a.world());s.setInt(3,a.minX());s.setInt(4,a.maxX());s.setInt(5,a.minZ());s.setInt(6,a.maxZ());
                        try(var r=s.executeQuery()){r.next();seen+=r.getLong(1);}
                    }
                }if(total>0)host.store().set(c,scope,q.getKey(),100d*seen/total);
            }return true;
        },ok->{},err->{if(host.state().season()==scope.season()&&host.epoch().equals(epoch))pending.addAll(batch);host.error(err);});
    }
}

