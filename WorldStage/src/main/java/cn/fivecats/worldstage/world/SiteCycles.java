package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import cn.fivecats.worldstage.play.Cron;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.*;
import org.bukkit.persistence.PersistentDataType;
import java.io.*;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.time.*;
import java.util.zip.*;

final class SiteCycles {
    private final WorldSql sql;
    record Cycle(long reset,long lifetime,boolean preserve,String world,Cron cron){}
    record Cell(int dx,int dy,int dz,String state){}
    private final WorldStagePlugin host;
    private final Sites sites;
    private final Protection guard;
    private final Map<String,Cycle> cycles=new HashMap<>();
    private final Map<OreEngine.Ref,Long> due=new HashMap<>();
    private final Set<OreEngine.Ref> busy=new HashSet<>(),loading=new HashSet<>();
    private final ArrayDeque<Job> jobs=new ArrayDeque<>();
    private record Job(OreEngine.Ref ref,Sites.Site site,Location anchor,Iterator<Cell> cells,boolean expire,boolean preserve){}
    private final NamespacedKey anchorKey,dueKey,endKey;
    private final int budget;
    private long minute=-1;
    private volatile boolean live=true;
    SiteCycles(WorldStagePlugin h,Sites sites,Protection guard,ConfigurationSection s) {
        host=h;sql=new WorldSql(h);this.sites=sites;this.guard=guard;this.budget=Rules.integer(s,"reset-edits-per-tick",32,1,512);
        anchorKey=new NamespacedKey(h,"site_anchor");dueKey=new NamespacedKey(h,"site_reset");endKey=new NamespacedKey(h,"site_expiry");
        var rows=Rules.section(s,"sites");for(String id:rows.getKeys(false)){
            var row=Rules.section(rows,id);String cron=row.getString("cron","");String w=row.getString("scheduled-world","");
            if(!cron.isBlank()&&w.isBlank())throw Rules.error(row,"scheduled-world","限时遗迹需要世界");
            cycles.put(id,new Cycle(1000L*Rules.integer(row,"reset-seconds",0,0,31536000),1000L*Rules.integer(row,"lifetime-seconds",0,0,31536000),
                row.getBoolean("preserve-player-edits",true),w,cron.isBlank()?null:new Cron(cron)));
        }
    }
    void init(){
        sql.submit(c->{try(var s=c.createStatement()){
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ws_world_site_timer (world VARCHAR(36), cx INT, cz INT, kind VARCHAR(40), anchor VARCHAR(60), due_at BIGINT, expires_at BIGINT, PRIMARY KEY(world,cx,cz))");
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ws_world_site_snapshot (world VARCHAR(36), cx INT, cz INT, snapshot MEDIUMBLOB, PRIMARY KEY(world,cx,cz))");
        }return null;}).join();
    }
    void load(Chunk c){
        var p=c.getPersistentDataContainer();if(!p.has(anchorKey))return;
        var epochKey=new NamespacedKey(host,"site_epoch");
        if(!sql.epoch.equals(p.get(epochKey,PersistentDataType.STRING))){
            var ref=OreEngine.Ref.of(c);if(!loading.add(ref))return;
            sql.submit(conn->{try(var q=conn.prepareStatement("SELECT kind,anchor,due_at,expires_at FROM ws_world_site_timer WHERE world=? AND cx=? AND cz=?")){
                bind(q,ref);try(var r=q.executeQuery()){return r.next()?new Timer(r.getString(1),r.getString(2),r.getLong(3),r.getLong(4)):null;}
            }}).whenComplete((saved,error)->{if(!live||!host.isEnabled())return;Bukkit.getScheduler().runTask(host,()->{
                if(!live)return;loading.remove(ref);Chunk target=ref.loaded();if(target==null||error!=null)return;
                var tags=target.getPersistentDataContainer();tags.set(epochKey,PersistentDataType.STRING,sql.epoch);
                if(saved==null||!Objects.equals(saved.id,tags.get(sites.siteKey,PersistentDataType.STRING))||
                   !Objects.equals(saved.anchor,tags.get(anchorKey,PersistentDataType.STRING))){
                    for(var k:List.of(anchorKey,dueKey,endKey,sites.siteKey,sites.remainingKey))tags.remove(k);
                    return;
                }
                tags.set(dueKey,PersistentDataType.LONG,saved.due);tags.set(endKey,PersistentDataType.LONG,saved.expires);load(target);
            });});return;
        }
        long at=Math.min(p.getOrDefault(dueKey,PersistentDataType.LONG,Long.MAX_VALUE),p.getOrDefault(endKey,PersistentDataType.LONG,Long.MAX_VALUE));
        if(at<Long.MAX_VALUE)due.put(OreEngine.Ref.of(c),at);
    }
    void unload(Chunk c){due.remove(OreEngine.Ref.of(c));}
    void close(){live=false;due.clear();jobs.clear();busy.clear();}
    void changed(Block b){
        var c=b.getChunk();var p=c.getPersistentDataContainer();if(!p.has(anchorKey))return;
        p.set(editKey(b),PersistentDataType.BYTE,(byte)1);
    }
    private NamespacedKey editKey(Block b){return new NamespacedKey(host,"site_edit/"+(b.getX()&15)+"_"+b.getY()+"_"+(b.getZ()&15));}
    static String anchor(Location l){return l.getBlockX()+"/"+l.getBlockY()+"/"+l.getBlockZ();}
    Location anchor(Chunk c){String raw=c.getPersistentDataContainer().get(anchorKey,PersistentDataType.STRING);
        if(raw==null)return c.getBlock(8,c.getWorld().getSeaLevel(),8).getLocation();
        String[] xyz=raw.split("/");return new Location(c.getWorld(),Integer.parseInt(xyz[0]),Integer.parseInt(xyz[1]),Integer.parseInt(xyz[2]));
    }
    private record Timer(String id,String anchor,long due,long expires){}
    private void timer(Chunk chunk,String id){
        var p=chunk.getPersistentDataContainer();p.set(new NamespacedKey(host,"site_epoch"),PersistentDataType.STRING,sql.epoch);
        var row=new Timer(id,p.get(anchorKey,PersistentDataType.STRING),p.getOrDefault(dueKey,PersistentDataType.LONG,Long.MAX_VALUE),p.getOrDefault(endKey,PersistentDataType.LONG,Long.MAX_VALUE));
        var ref=OreEngine.Ref.of(chunk);
        sql.submit(conn->{try(var d=conn.prepareStatement("DELETE FROM ws_world_site_timer WHERE world=? AND cx=? AND cz=?");var i=conn.prepareStatement("INSERT INTO ws_world_site_timer(world,cx,cz,kind,anchor,due_at,expires_at) VALUES(?,?,?,?,?,?,?)")){
            bind(d,ref);d.executeUpdate();bind(i,ref);i.setString(4,row.id);i.setString(5,row.anchor);i.setLong(6,row.due);i.setLong(7,row.expires);i.executeUpdate();
        }return null;});
    }
    void capture(Sites.Site site,Location l){
        var p=l.getChunk().getPersistentDataContainer();p.set(anchorKey,PersistentDataType.STRING,anchor(l));
        var cycle=cycles.get(site.id());if(cycle.reset<=0&&cycle.lifetime<=0){timer(l.getChunk(),site.id());return;}
        var cells=new ArrayList<Cell>();
        for(int x=0;x<site.sx();x++)for(int y=0;y<site.sy();y++)for(int z=0;z<site.sz();z++){
            Block b=l.getBlock().getRelative(x,y,z);if(!b.getType().isAir())cells.add(new Cell(x,y,z,b.getBlockData().getAsString()));
        }
        var ref=OreEngine.Ref.of(l.getChunk());var now=System.currentTimeMillis();
        if(cycle.reset>0)p.set(dueKey,PersistentDataType.LONG,now+cycle.reset);
        if(cycle.lifetime>0)p.set(endKey,PersistentDataType.LONG,now+cycle.lifetime);
        timer(l.getChunk(),site.id());load(l.getChunk());
        sql.submit(c->{if(!live)return null;try(var d=c.prepareStatement("DELETE FROM ws_world_site_snapshot WHERE world=? AND cx=? AND cz=?");
            var i=c.prepareStatement("INSERT INTO ws_world_site_snapshot(world,cx,cz,snapshot) VALUES(?,?,?,?)")){
            bind(d,ref);d.executeUpdate();bind(i,ref);i.setBytes(4,encode(cells));i.executeUpdate();
        }return null;}).exceptionally(e->{host.getLogger().warning("遗迹快照未保存 "+e.getMessage());return null;});
    }
    private static void bind(java.sql.PreparedStatement s,OreEngine.Ref ref)throws java.sql.SQLException{s.setString(1,ref.world().toString());s.setInt(2,ref.x());s.setInt(3,ref.z());}
    private static byte[] encode(List<Cell> cells)throws IOException{
        var bytes=new ByteArrayOutputStream();try(var out=new DataOutputStream(new DeflaterOutputStream(bytes))){
            out.writeInt(cells.size());for(var c:cells){out.writeByte(c.dx);out.writeByte(c.dy);out.writeByte(c.dz);out.writeUTF(c.state);}
        }return bytes.toByteArray();
    }
    private static List<Cell> decode(byte[] bytes)throws IOException{
        try(var in=new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(bytes)))){
            int n=in.readInt();if(n<0||n>16*32*16)throw new IOException("遗迹快照损坏");
            var cells=new ArrayList<Cell>(n);for(int i=0;i<n;i++)cells.add(new Cell(in.readUnsignedByte(),in.readUnsignedByte(),in.readUnsignedByte(),in.readUTF()));return cells;
        }
    }
    void tick(){
        int edits=budget;
        while(edits>0&&!jobs.isEmpty()){
            var j=jobs.peek();var chunk=j.ref.loaded();
            if(chunk==null || !host.controls(chunk.getWorld())){jobs.remove();busy.remove(j.ref);continue;}
            while(edits>0&&j.cells.hasNext()){
                edits--;var cell=j.cells.next();var b=j.anchor.getBlock().getRelative(cell.dx,cell.dy,cell.dz);
                var p=chunk.getPersistentDataContainer();if(guard.claimed(b.getLocation())||(j.preserve&&p.has(editKey(b))))continue;
                boolean same=b.getBlockData().getAsString().equals(cell.state);
                if(j.expire){if(same){if(b.getState() instanceof Container ct&&!ct.getInventory().isEmpty())continue;b.setType(Material.AIR,false);}}
                else if(!same&&(b.getType().isAir()||(!j.preserve&&!(b.getState() instanceof Container))))b.setBlockData(Bukkit.createBlockData(cell.state),false);
            }
            if(j.cells.hasNext())return;
            jobs.remove();busy.remove(j.ref);finish(j,chunk);
        }
    }
    private void finish(Job j,Chunk chunk){
        var p=chunk.getPersistentDataContainer();var cfg=cycles.get(j.site.id());
        if(guard.claimed(j.anchor)){due.put(j.ref,System.currentTimeMillis()+60000);return;}
        // Do not target guards from other locations.
        for(var e:chunk.getEntities())if((chunk.getX()+"/"+chunk.getZ()).equals(e.getPersistentDataContainer().get(sites.homeKey,PersistentDataType.STRING)))e.remove();
        if(j.expire){
            for(var k:new ArrayList<>(p.getKeys()))if(k.getNamespace().equals(anchorKey.getNamespace())&&k.getKey().startsWith("site_edit/"))p.remove(k);
            for(var k:List.of(anchorKey,dueKey,endKey,sites.siteKey,sites.remainingKey))p.remove(k);
            due.remove(j.ref);sites.release(j.ref.world().toString(),j.ref.x(),j.ref.z());
            sql.submit(c->{try(var d=c.prepareStatement("DELETE FROM ws_world_site_snapshot WHERE world=? AND cx=? AND cz=?")){bind(d,j.ref);d.executeUpdate();}try(var d=c.prepareStatement("DELETE FROM ws_world_site_timer WHERE world=? AND cx=? AND cz=?")){bind(d,j.ref);d.executeUpdate();}return null;});
        }else{
            sites.stock(j.site,j.anchor,true);p.set(dueKey,PersistentDataType.LONG,System.currentTimeMillis()+cfg.reset);
            timer(chunk,j.site.id());load(chunk);new StructureResetEvent(j.site.id(),j.anchor).callEvent();
        }
    }
    void second(){
        var now=System.currentTimeMillis();
        for(var e:List.copyOf(due.entrySet())){
            if(e.getValue()>now||busy.contains(e.getKey()))continue;
            var ref=e.getKey();var c=ref.loaded();if(c==null){due.remove(ref);continue;}
            var p=c.getPersistentDataContainer();var id=p.get(sites.siteKey,PersistentDataType.STRING);var site=sites.sites.get(id);
            if(site==null){due.remove(ref);continue;}
            Location loc=anchor(c);if(guard.claimed(loc)){due.put(ref,now+60000);continue;}
            var cycle=cycles.get(id);boolean expire=now>=p.getOrDefault(endKey,PersistentDataType.LONG,Long.MAX_VALUE);
            if(!expire&&cycle.reset<=0){p.remove(dueKey);due.remove(ref);load(c);continue;}
            if(!cycle.preserve)for(Player player:c.getWorld().getPlayers())if(player.getLocation().distanceSquared(loc)<1024)player.sendMessage("附近的遗迹正在刷新");
            busy.add(ref);
            sql.submit(conn->{try(var q=conn.prepareStatement("SELECT snapshot FROM ws_world_site_snapshot WHERE world=? AND cx=? AND cz=?")){
                bind(q,ref);try(var row=q.executeQuery()){return row.next()?decode(row.getBytes(1)):List.<Cell>of();}
            }}).whenComplete((cells,error)->{
                if(!live||!host.isEnabled())return;
                Bukkit.getScheduler().runTask(host,()->{
                    if(!live)return;
                    if(error!=null||cells.isEmpty()){busy.remove(ref);due.put(ref,System.currentTimeMillis()+60000);return;}
                    jobs.add(new Job(ref,site,loc,cells.iterator(),expire,cycle.preserve));
                });
            });break;
        }
        if(now/60000==minute)return;minute=now/60000;var time=ZonedDateTime.now();
        for(var entry:cycles.entrySet()){
            var cfg=entry.getValue();if(cfg.cron==null||!cfg.cron.matches(time))continue;
            var site=sites.sites.get(entry.getKey());World world=Bukkit.getWorld(cfg.world);
            if(world==null||!host.controls(world)||host.stage()<site.stage())continue;
            host.once("timedsite:"+world.getUID()+":"+site.id()+":"+minute,new UUID(0,0),first->{if(first&&live)schedule(world,site,6);});
        }
    }
    private void schedule(World w,Sites.Site site,int attempts){
        if(!live||attempts==0)return;
        var rng=ThreadLocalRandom.current();double radius=Math.min(site.outer(),w.getWorldBorder().getSize()/2)-12;
        if(radius<=site.inner())return;
        var center=w.getWorldBorder().getCenter();double dist=rng.nextDouble(site.inner(),radius),angle=rng.nextDouble()*Math.PI*2;
        int x=(int)Math.floor(center.getX()+Math.cos(angle)*dist),z=(int)Math.floor(center.getZ()+Math.sin(angle)*dist);
        w.getChunkAtAsync(x>>4,z>>4,true,false).thenAccept(chunk->{if(!host.isEnabled())return;Bukkit.getScheduler().runTask(host,()->{
            if(!live)return;var loc=sites.surface(chunk,site);
            if(!sites.submit(site,loc,null))schedule(w,site,attempts-1);
        });});
    }
}
