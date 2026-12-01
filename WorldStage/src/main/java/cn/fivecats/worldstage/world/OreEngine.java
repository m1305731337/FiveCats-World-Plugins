package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.persistence.PersistentDataType;
import java.util.*;
import java.sql.*;
import java.util.concurrent.CompletableFuture;

/** Main-thread chunk access, one immutable snapshot scanned at a time. The journal and terrain
 * change share the chunk save boundary. SQL reservations are committed before changing blocks. */
final class OreEngine {
    private final WorldSql sql;
    record Ref(UUID world,int x,int z) {
        static Ref of(Chunk c){return new Ref(c.getWorld().getUID(),c.getX(),c.getZ());}
        Chunk loaded(){World w=Bukkit.getWorld(world);return w!=null&&w.isChunkLoaded(x,z)?w.getChunkAt(x,z):null;}
    }
    record Edit(int x,int y,int z,Material ore,Material mask){}
    private final WorldStagePlugin host;
    private final OreRules rules;
    private final Protection guard;
    private final NamespacedKey scanned;
    private final String stamp;
    private final LinkedHashSet<Ref> queue=new LinkedHashSet<>();
    private final Map<Ref,List<String>> retired=new HashMap<>();
    private final Set<Ref> withRegen=new HashSet<>();
    private final Map<Ref,Set<String>> importing=new HashMap<>();
    private Iterator<String> restoreKeys;
    private Iterator<Edit> edits;
    private Ref active;
    private boolean busy; private volatile boolean live=true;
    private long tick;private final Map<String,Long> hotspotWindows=new HashMap<>();
    OreEngine(WorldStagePlugin h,OreRules cfg,Protection protection){
        host=h;sql=new WorldSql(h);rules=cfg;guard=protection;scanned=new NamespacedKey(h,"ore_scan");
        stamp=Integer.toHexString(rules.ores.hashCode());
    }
    void start(){
        sql.submit(c->{try(var s=c.createStatement()){
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ws_world_ore (world VARCHAR(36), cx INT, cz INT, pos VARCHAR(60), value VARCHAR(180), PRIMARY KEY(world,cx,cz,pos))");
        }return null;}).join();
        for(World w:Bukkit.getWorlds())if(host.controls(w))for(Chunk c:w.getLoadedChunks())offer(c,false);
    }
    void close(){live=false;flushRetired();queue.clear();withRegen.clear();}
    int queued(){return queue.size()+(active==null?0:1);}
    private NamespacedKey key(String name){return new NamespacedKey(host,name);}
    private static String pos(int x,int y,int z){return (x&15)+"_"+y+"_"+(z&15);}
    private String pos(Block b){return pos(b.getX(),b.getY(),b.getZ());}
    void offer(Chunk c,boolean fresh){
        if(!live||!host.controls(c.getWorld()))return;
        var p=c.getPersistentDataContainer();
        Ref ref=Ref.of(c);String previous=p.get(key("ore_epoch"),PersistentDataType.STRING);
        if(previous!=null&&!previous.equals(sql.epoch)){
            if(!importing.containsKey(ref))reloadChunk(ref);
            return;
        }
        if(previous==null)p.set(key("ore_epoch"),PersistentDataType.STRING,sql.epoch);
        if(fresh||rules.old||p.has(scanned)||p.has(key("has_journal")))queue.add(ref);
    }
    private void reloadChunk(Ref ref){
        importing.put(ref,new HashSet<>());
        sql.submit(c->{var rows=new HashMap<String,String>();
            try(var q=c.prepareStatement("SELECT pos,value FROM ws_world_ore WHERE world=? AND cx=? AND cz=?")){
                q.setString(1,ref.world().toString());q.setInt(2,ref.x());q.setInt(3,ref.z());
                try(var rs=q.executeQuery()){while(rs.next())rows.put(rs.getString(1),rs.getString(2));}
            }return rows;
        }).whenComplete((rows,error)->{
            if(!live||!host.isEnabled())return;
            Bukkit.getScheduler().runTask(host,()->{
                if(!live)return;var skip=importing.remove(ref);Chunk c=ref.loaded();
                if(error!=null||c==null||skip==null)return;
                var p=c.getPersistentDataContainer();
                for(var k:new ArrayList<>(p.getKeys()))if(k.getNamespace().equals(scanned.getNamespace())&&
                   (k.getKey().startsWith("vein/")||k.getKey().startsWith("regen/")))p.remove(k);
                for(var e:rows.entrySet()){
                    String k=e.getKey(),pos=k.substring(k.indexOf('/')+1);if(skip.contains(pos))continue;
                    String[] xyz=pos.split("_");int y=Integer.parseInt(xyz[1]);if(y<c.getWorld().getMinHeight()||y>=c.getWorld().getMaxHeight())continue;
                    Block b=c.getBlock(Integer.parseInt(xyz[0]),y,Integer.parseInt(xyz[2]));
                    String[] v=e.getValue().split("\\|");
                    if(k.startsWith("vein/")&&(v.length<2||b.getType()!=Material.matchMaterial(v[1])))continue;
                    if(k.startsWith("regen/")&&!b.getType().isAir())continue;
                    p.set(key(k),PersistentDataType.STRING,e.getValue());
                }
                p.set(key("ore_epoch"),PersistentDataType.STRING,sql.epoch);p.remove(scanned);
                if(!rows.isEmpty())p.set(key("has_journal"),PersistentDataType.BYTE,(byte)1);
                queue.add(ref);
            });
        });
    }
    void unload(Chunk c){Ref r=Ref.of(c);queue.remove(r);withRegen.remove(r);}
    boolean wasPlaced(Block b){return b.getChunk().getPersistentDataContainer().has(key("placed/"+pos(b)));}
    void protectEdit(Block b,boolean placed){
        var c=b.getChunk();var p=c.getPersistentDataContainer();String pos=pos(b);
        var importEdits=importing.get(Ref.of(c));if(importEdits!=null)importEdits.add(pos);
        if(!p.has(key("has_journal"))&&!placed && !wasPlaced(b))return;
        for(String prefix:List.of("vein/","regen/")) {
            String k=prefix+pos;
            if(p.has(key(k))){p.remove(key(k));retire(Ref.of(c),k);}
        }
        if(placed && rules.ores.containsKey(b.getType()))p.set(key("placed/"+pos),PersistentDataType.BYTE,(byte)1);
        else p.remove(key("placed/"+pos));
    }
    void mine(Block block,Material broken){
        if(!rules.ores.containsKey(broken)||guard.claimed(block.getLocation()))return;
        for(var mine:rules.mines.values()) if(mine.contains(block.getLocation())){
            var chunk=block.getChunk();var p=chunk.getPersistentDataContainer();
            String k="regen/"+pos(block);String v=broken.name()+"|"+(System.currentTimeMillis()+mine.delayAt(block.getLocation(),System.currentTimeMillis()))+"|"+mine.id();
            p.set(key(k),PersistentDataType.STRING,v);p.set(key("has_journal"),PersistentDataType.BYTE,(byte)1);
            withRegen.add(Ref.of(chunk));flushRetired();persist(Ref.of(chunk),Map.of(k,v));return;
        }
    }
    void forceRegen(String id){
        if(!rules.mines.containsKey(id))throw new IllegalArgumentException("未知矿区 "+id);
        for(Ref r:List.copyOf(withRegen)){
            Chunk c=r.loaded();if(c==null)continue;
            var p=c.getPersistentDataContainer();
            for(var k:p.getKeys()) if(k.getNamespace().equals(host.getName().toLowerCase(Locale.ROOT))&&k.getKey().startsWith("regen/")){
                String v=p.get(k,PersistentDataType.STRING);
                if(v!=null && v.endsWith("|"+id)) {
                    String next=v.split("\\|",2)[0]+"|0|"+id;
                    p.set(k,PersistentDataType.STRING,next);persist(r,Map.of(k.getKey(),next));
                }
            }
            queue.add(r);
        }
    }
    private void retire(Ref r,String k){retired.computeIfAbsent(r,ignored->new ArrayList<>()).add(k);}
    private void flushRetired(){
        if(retired.isEmpty())return;
        var batch=new HashMap<>(retired);retired.clear();
        sql.submit(c->{try(var d=c.prepareStatement("DELETE FROM ws_world_ore WHERE world=? AND cx=? AND cz=? AND pos=?")){
            for(var entry:batch.entrySet())for(String k:entry.getValue()){
                bind(d,entry.getKey(),k);d.addBatch();
            }d.executeBatch();
        }return null;}).exceptionally(ex->{host.getLogger().warning("矿物索引清理失败 "+ex);return null;});
    }
    private static void bind(PreparedStatement s,Ref r,String k)throws SQLException{
        s.setString(1,r.world.toString());s.setInt(2,r.x);s.setInt(3,r.z);s.setString(4,k);
    }
    private CompletableFuture<Void> persist(Ref r,Map<String,String> values){
        return sql.submit(c->{
          try(var d=c.prepareStatement("DELETE FROM ws_world_ore WHERE world=? AND cx=? AND cz=? AND pos=?");
              var i=c.prepareStatement("INSERT INTO ws_world_ore(world,cx,cz,pos,value) VALUES(?,?,?,?,?)")){
              for(var e:values.entrySet()){bind(d,r,e.getKey());d.addBatch();bind(i,r,e.getKey());i.setString(5,e.getValue());i.addBatch();}
              d.executeBatch();i.executeBatch();return null;
          }
        });
    }
    void tick(){
        if(!live)return;
        if(++tick%20==0){
            flushRetired();long now=System.currentTimeMillis();
            for(var mine:rules.mines.values())if(mine.hotspotPeriod()>0){
                long window=now/mine.hotspotPeriod();Long known=hotspotWindows.put(mine.id(),window);
                if(known!=null&&known!=window){World w=Bukkit.getWorld(mine.box().world());if(w==null||!host.controls(w))continue;
                    int[] point=mine.hotspot(now);
                    for(var player:w.getPlayers())player.sendMessage("勘探队在 "+Math.floorDiv(point[0],100)*100+" / "+Math.floorDiv(point[1],100)*100+" 附近发现了新矿脉");
                }
            }
        }
        if(tick%200==0)queue.addAll(withRegen);
        if(busy||Bukkit.getTPS()[0]<rules.tps)return;
        if(active==null){
            var it=queue.iterator();if(!it.hasNext())return;
            active=it.next();it.remove();
            Chunk c=active.loaded();if(c==null||!host.controls(c.getWorld())){finish();return;}
            var p=c.getPersistentDataContainer();
            restoreKeys=p.has(key("has_journal"))?p.getKeys().stream()
                .filter(k->k.getNamespace().equals(scanned.getNamespace())&&(k.getKey().startsWith("vein/")||k.getKey().startsWith("regen/")))
                .map(NamespacedKey::getKey).toList().iterator():Collections.emptyIterator();
            withRegen.remove(active);
        }
        Chunk c=active.loaded();if(c==null||!host.controls(c.getWorld())){finish();return;}
        int left=rules.budget;
        while(left>0 && restoreKeys.hasNext()){restore(c,restoreKeys.next());left--;}
        if(restoreKeys.hasNext())return;
        String marker=stamp+":"+host.stage();
        var p=c.getPersistentDataContainer();
        if(!rules.enabled||marker.equals(p.get(scanned,PersistentDataType.STRING))){finish();return;}
        if(edits==null){scan(c,marker);return;}
        while(left-->0&&edits.hasNext()) seal(c,edits.next());
        if(!edits.hasNext()){p.set(scanned,PersistentDataType.STRING,marker);finish();}
    }
    private void restore(Chunk c,String k){
        var p=c.getPersistentDataContainer();String value=p.get(key(k),PersistentDataType.STRING);
        if(value==null)return;
        String[] xyz=k.substring(k.indexOf('/')+1).split("_"),v=value.split("\\|");
        int y=Integer.parseInt(xyz[1]);if(y<c.getWorld().getMinHeight()||y>=c.getWorld().getMaxHeight())return;
        Block b=c.getBlock(Integer.parseInt(xyz[0]),y,Integer.parseInt(xyz[2]));
        Material ore=Material.matchMaterial(v[0]);
        if(ore==null)return;
        if(k.startsWith("regen/")){
            withRegen.add(active);
            if(v.length!=3 || !rules.mines.containsKey(v[2]) || !rules.mines.get(v[2]).contains(b.getLocation()))return;
            if(Long.parseLong(v[1])>System.currentTimeMillis()||!b.getType().isAir())return;
            var mine=rules.mines.get(v[2]);if(!mine.refill().isEmpty()){var options=mine.refill().stream().filter(m->rules.ores.get(m).stage()<=host.stage()).toList();if(options.isEmpty())return;ore=options.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(options.size()));}
        }else if(b.getType()!=Material.matchMaterial(v[1])){p.remove(key(k));retire(active,k);return;}
        var def=rules.ores.get(ore);
        if((def!=null&&def.stage()>host.stage())||guard.claimed(b.getLocation()))return;
        b.setType(ore,false);if(k.startsWith("vein/"))new OreAwakenEvent(b).callEvent();p.remove(key(k));retire(active,k);
    }
    private void scan(Chunk c,String marker){
        busy=true;flushRetired();Ref r=active;
        var snap=c.getChunkSnapshot(false,false,false);
        int min=c.getWorld().getMinHeight(),max=c.getWorld().getMaxHeight(),stage=host.stage();
        CompletableFuture.supplyAsync(()->{
            List<Edit> found=new ArrayList<>();
            for(int sy=min>>4;sy<=((max-1)>>4);sy++){
                if(snap.isSectionEmpty(sy-(min>>4)))continue;
                for(int y=Math.max(min,sy*16);y<Math.min(max,sy*16+16);y++)
                  for(int x=0;x<16;x++)for(int z=0;z<16;z++){
                    Material ore=snap.getBlockType(x,y,z);var rule=rules.ores.get(ore);
                    if(rule!=null&&rule.stage()>stage)found.add(new Edit(x,y,z,ore,rule.mask()));
                }
            }
            return found;
        }).thenCompose(found->{
            if(!live||found.isEmpty())return CompletableFuture.completedFuture(found);
            Map<String,String> rows=new LinkedHashMap<>();
            for(Edit e:found)rows.put("vein/"+pos(e.x,e.y,e.z),e.ore.name()+"|"+e.mask.name());
            return persist(r,rows).thenApply(done->found);
        }).whenComplete((found,error)->{
            if(!host.isEnabled()||!live)return;
            Bukkit.getScheduler().runTask(host,()->{
                if(!live)return;
                busy=false;
                if(error!=null){host.getLogger().warning("矿脉扫描未生效，将在区块再次加载时重试 "+error);finish();return;}
                if(!marker.equals(stamp+":"+host.stage())){queue.add(r);finish();return;}
                edits=found.iterator();
            });
        });
    }
    private void seal(Chunk c,Edit e){
        var b=c.getBlock(e.x,e.y,e.z);var p=c.getPersistentDataContainer();String pos=pos(e.x,e.y,e.z),k="vein/"+pos;
        if(b.getType()!=e.ore||p.has(key("placed/"+pos))||guard.claimed(b.getLocation())||rules.ores.get(e.ore).stage()<=host.stage()){
            if(!p.has(key(k)))retire(active,k);return;
        }
        p.set(key(k),PersistentDataType.STRING,e.ore.name()+"|"+e.mask.name());
        p.set(key("has_journal"),PersistentDataType.BYTE,(byte)1);b.setType(e.mask,false);
    }
    private void finish(){active=null;restoreKeys=null;edits=null;busy=false;}
}
