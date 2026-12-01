package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.generator.*;
import org.bukkit.persistence.PersistentDataType;
import java.io.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

/** Generates a durable chunk-sized compressed reservation before replacing generated ore.
 * Only LimitedRegion is touched on a decoration thread. Rehydration writes chunk PDC on main. */
final class Terrain extends BlockPopulator {
    private final WorldSql sql;
    record Vein(Material ore,Material base,int stage,int low,int high,int attempts,int length){}
    record Entry(int x,int y,int z,Material ore,Material mask){}
    final WorldStagePlugin host;final OreRules rules;final BorderRules border;final Protection guard;
    final NavigableMap<Double,Double> rates=new TreeMap<>();
    final List<Vein> veins=new ArrayList<>();
    final long season;
    final boolean seal;
    private final Set<OreEngine.Ref> reading=new HashSet<>();
    private final Set<OreEngine.Ref> transientFailed=ConcurrentHashMap.newKeySet();
    private final Map<OreEngine.Ref,Set<String>> touched=new HashMap<>();
    private volatile boolean live=true;
    private final NamespacedKey imported;
    Terrain(WorldStagePlugin host,OreRules rules,BorderRules border,Protection guard,ConfigurationSection b){
        this.host=host;this.guard=guard;sql=new WorldSql(host);this.rules=rules;this.border=border;season=host.state().season();seal=rules.enabled&&b.getBoolean("seal.at-generation",true);
        imported=new NamespacedKey(host,"gen_imported");
        var distributions=Rules.section(b,"distribution");
        var rings=Rules.section(distributions,"ring-multipliers");
        for(String k:rings.getKeys(false)){
            double n=Double.parseDouble(k);if(!Double.isFinite(n)||n<0)throw Rules.error(rings,k,"环带半径无效");
            rates.put(n,Rules.number(rings,k,1,0,10));
        }rates.putIfAbsent(0d,1d);
        var table=Rules.section(distributions,"veins");
        for(String k:table.getKeys(false)){
            var v=Rules.section(table,k);Material m=Rules.block(k),base=Rules.block(v.getString("base","STONE"));
            int low=Rules.integer(v,"min-y",-64,-2032,2031),high=Rules.integer(v,"max-y",64,low,2031);
            veins.add(new Vein(m,base,Rules.integer(v,"stage",1,1,Integer.MAX_VALUE),low,high,Rules.integer(v,"per-chunk",1,0,64),Rules.integer(v,"size",4,1,64)));
        }
    }
    void init(){
        sql.submit(c->{try(var s=c.createStatement()){
            s.executeUpdate("CREATE TABLE IF NOT EXISTS ws_world_gen (world VARCHAR(36), cx INT, cz INT, season BIGINT, journal MEDIUMBLOB, PRIMARY KEY(world,cx,cz))");
        }return null;}).join();
    }
    void close(){live=false;reading.clear();touched.clear();}
    @Override public void populate(WorldInfo w,Random rng,int cx,int cz,LimitedRegion region){
        if(!live||!host.controls(w.getName())||!guard.generationAllowed(w.getName(),cx,cz)||(!seal&&veins.isEmpty()))return;
        int stage=host.stage(),ox=cx*16,oz=cz*16;
        double dist=Math.max(Math.abs(ox+8-border.centerX(w.getName())),Math.abs(oz+8-border.centerZ(w.getName())));
        double rate=rates.floorEntry(dist).getValue();
        // Custom distributions replace vanilla deposits of the same configured type in this new chunk.
        Set<Material> custom=EnumSet.noneOf(Material.class);
        for(var v:veins)custom.add(v.ore);
        Map<Material,Material> bases=new EnumMap<>(Material.class);
        for(var v:veins)bases.put(v.ore,v.base);
        List<Entry> pending=new ArrayList<>();
        for(int y=w.getMinHeight();y<w.getMaxHeight();y++)for(int x=0;x<16;x++)for(int z=0;z<16;z++){
            Material ore=region.getType(ox+x,y,oz+z);
            if(custom.contains(ore)){region.setType(ox+x,y,oz+z,bases.get(ore));continue;}
            var rule=rules.ores.get(ore);if(seal&&rule!=null&&rule.stage()>stage)pending.add(new Entry(x,y,z,ore,rule.mask()));
        }
        for(var v:veins){
            int low=Math.max(w.getMinHeight(),v.low),high=Math.min(w.getMaxHeight()-1,v.high);
            if(low>high||stage<v.stage)continue;
            int count=(int)Math.floor(v.attempts*rate+rng.nextDouble());
            for(int n=0;n<count;n++){
                int x=rng.nextInt(16),z=rng.nextInt(16),y=rng.nextInt(low,high+1);
                for(int j=0;j<v.length;j++){
                    if(region.getType(ox+x,y,oz+z)==v.base){
                        var rule=rules.ores.get(v.ore);region.setType(ox+x,y,oz+z,v.ore);
                        if(seal&&rule!=null&&rule.stage()>stage)pending.add(new Entry(x,y,z,v.ore,rule.mask()));
                    }
                    x=Math.clamp(x+rng.nextInt(3)-1,0,15);z=Math.clamp(z+rng.nextInt(3)-1,0,15);y=Math.clamp(y+rng.nextInt(3)-1,low,high);
                }
            }
        }
        if(pending.isEmpty()||!live)return;
        byte[] bytes=encode(pending);
        try{
            boolean saved=sql.submit(c->{
                if(!live||!sameSeason(c))return false;
                try(var d=c.prepareStatement("DELETE FROM ws_world_gen WHERE world=? AND cx=? AND cz=?");var i=c.prepareStatement("INSERT INTO ws_world_gen(world,cx,cz,season,journal) VALUES(?,?,?,?,?)")){
                    bind(d,w.getUID(),cx,cz);d.executeUpdate();bind(i,w.getUID(),cx,cz);i.setLong(4,season);i.setBytes(5,bytes);i.executeUpdate();
                }return true;
            }).join();
            if(!saved||!live)return;
            for(Entry e:pending)region.setType(ox+e.x,e.y,oz+e.z,e.mask);
        }catch(CompletionException failure){
            transientFailed.add(new OreEngine.Ref(w.getUID(),cx,cz));host.getLogger().warning("新区块矿脉预留失败，转为加载后扫描 "+failure.getMessage());
        }
    }
    private boolean sameSeason(Connection c)throws SQLException{
        try(var q=c.createStatement();var r=q.executeQuery("SELECT season FROM ws_core WHERE id=1")){return r.next()&&r.getLong(1)==season;}
    }
    private static void bind(PreparedStatement q,UUID w,int x,int z)throws SQLException{q.setString(1,w.toString());q.setInt(2,x);q.setInt(3,z);}
    private static byte[] encode(List<Entry> entries){
        try{var buffer=new ByteArrayOutputStream();
            try(var out=new DataOutputStream(new DeflaterOutputStream(buffer))){
                out.writeInt(entries.size());for(var e:entries){out.writeByte(e.x);out.writeShort(e.y);out.writeByte(e.z);out.writeUTF(e.ore.name());out.writeUTF(e.mask.name());}
            }return buffer.toByteArray();
        }catch(IOException e){throw new UncheckedIOException(e);}
    }
    private static List<Entry> decode(byte[] data)throws IOException{
        try(var in=new DataInputStream(new InflaterInputStream(new ByteArrayInputStream(data)))){
            int count=in.readInt();if(count<0||count>1048576)throw new IOException("矿脉记录损坏");
            List<Entry> entries=new ArrayList<>(count);for(int i=0;i<count;i++)entries.add(new Entry(in.readUnsignedByte(),in.readShort(),in.readUnsignedByte(),Material.valueOf(in.readUTF()),Material.valueOf(in.readUTF())));
            return entries;
        }
    }
    void edit(org.bukkit.block.Block b){
        var ref=OreEngine.Ref.of(b.getChunk());if(!reading.contains(ref))return;
        touched.computeIfAbsent(ref,k->new HashSet<>()).add((b.getX()&15)+"_"+b.getY()+"_"+(b.getZ()&15));
    }
    void load(Chunk chunk,OreEngine ores){
        if(!seal||!live || sql.epoch.equals(chunk.getPersistentDataContainer().get(imported,PersistentDataType.STRING)))return;
        var ref=OreEngine.Ref.of(chunk);if(!reading.add(ref))return;
        sql.submit(c->{try(var q=c.prepareStatement("SELECT journal FROM ws_world_gen WHERE world=? AND cx=? AND cz=? AND season=?")){
            bind(q,ref.world(),ref.x(),ref.z());q.setLong(4,season);try(var r=q.executeQuery()){return r.next()?decode(r.getBytes(1)):List.<Entry>of();}
        }}).whenComplete((entries,error)->{
            if(!live||!host.isEnabled())return;
            Bukkit.getScheduler().runTask(host,()->{
                if(!live)return;
                reading.remove(ref);var edits=touched.remove(ref);Chunk loaded=ref.loaded();
                if(loaded==null)return;
                if(error!=null){host.getLogger().warning("区块矿脉读取失败，等待下次加载 "+error.getMessage());return;}
                var p=loaded.getPersistentDataContainer();
                for(var e:entries){
                    String pos=e.x+"_"+e.y+"_"+e.z;
                    if((edits!=null&&edits.contains(pos))||loaded.getBlock(e.x,e.y,e.z).getType()!=e.mask)continue;
                    p.set(new NamespacedKey(host,"vein/"+pos),PersistentDataType.STRING,e.ore.name()+"|"+e.mask.name());
                }
                if(!entries.isEmpty())p.set(new NamespacedKey(host,"has_journal"),PersistentDataType.BYTE,(byte)1);
                p.set(imported,PersistentDataType.STRING,sql.epoch);
                ores.offer(loaded,transientFailed.remove(ref));
            });
        });
    }
}
