package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.block.structure.*;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.*;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.structure.Structure;
import java.io.File;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

final class Sites {
    private final WorldSql sql;
    record Loot(Material item,int min,int max,double chance,int stage){}
    record Site(String id,int stage,double chance,int limit,double spacing,double inner,double outer,
                Set<NamespacedKey> biomes, Structure nbt,Schematic schematic,boolean rotate,String heightMode,int sx,int sy,int sz,EntityType guard,int guards,List<Loot> loot,List<String> rewards){}
    final WorldStagePlugin host;final Protection protection;final SiteCycles cycles;
    final Map<NamespacedKey,Integer> vanilla=new HashMap<>();
    final Map<String,Site> sites=new LinkedHashMap<>();
    final NamespacedKey siteKey,homeKey,remainingKey,chestKey,guardGeneration;
    final boolean controlVanilla,allowUnknown,mapFallback;
    private final double spawnClearance;
    private record Buffer(String world,double x,double z,double radius,boolean altar){}
    private final List<Buffer> buffers=new ArrayList<>();
    private final Set<String> nearAltar=new HashSet<>(),nearSpawn=new HashSet<>();
    private final String locked,discovered;
    private volatile boolean live=true;
    Sites(WorldStagePlugin host,ConfigurationSection y,Protection guard)throws Exception{
        this.host=host;sql=new WorldSql(host);protection=guard;cycles=new SiteCycles(host,this,guard,y);
        guardGeneration=new NamespacedKey(host,"guard_generation");siteKey=new NamespacedKey(host,"site");homeKey=new NamespacedKey(host,"site_home");remainingKey=new NamespacedKey(host,"site_guards");chestKey=new NamespacedKey(host,"site_chest");
        controlVanilla=y.getBoolean("vanilla.enabled",true);allowUnknown=y.getBoolean("vanilla.allow-unlisted",false);
        var vs=Rules.section(y,"vanilla.unlock");
        for(String stage:vs.getKeys(false))for(String k:Rules.strings(vs,stage)){
            var key=Rules.key(k);if(Registry.STRUCTURE.get(key)==null)throw Rules.error(vs,stage,"未知结构 "+k);
            if(vanilla.put(key,Rules.stageKey(stage))!=null)throw Rules.error(vs,stage,"重复结构 "+k);
        }
        locked=y.getString("messages.locked","守卫仍在游荡");discovered=y.getString("messages.discovered","发现遗迹 {site}");
        spawnClearance=Rules.number(y,"spawn-clearance",96,0,30000000);mapFallback=y.getBoolean("map-fallback-paper",true);
        double altarRadius=Rules.number(y,"altar-clearance",24,0,30000000);
        for(String v:Rules.strings(Rules.yaml(host,"ui.yml"),"altar.locations")){
            String[] t=v.split(",",-1);if(t.length!=4)throw Rules.error(y,"altar","ui.yml 需要 world,x,y,z");
            buffers.add(new Buffer(t[0].trim(),Double.parseDouble(t[1].trim()),Double.parseDouble(t[3].trim()),altarRadius,true));
        }
        var reserved=Rules.section(y,"reserved-centers");for(String k:reserved.getKeys(false)){
            var point=Rules.section(reserved,k);buffers.add(new Buffer(point.getString("world",""),point.getDouble("x"),point.getDouble("z"),Rules.number(point,"radius",16,0,30000000),false));
        }
        var definitions=Rules.section(y,"sites");
        for(String id:definitions.getKeys(false)){
            if(!id.matches("[a-z0-9_-]{1,40}"))throw Rules.error(definitions,id,"ID 需 1–40 位小写英文、数字、- 或 _");
            var s=Rules.section(definitions,id);if(s.getBoolean("allow-near-altar",false))nearAltar.add(id);if(s.getBoolean("allow-near-spawn",false))nearSpawn.add(id);
            boolean rotate=s.getBoolean("random-rotation",false);String heightMode=s.getString("height-mode","surface");
            if(!Set.of("surface","underground","seabed").contains(heightMode))throw Rules.error(s,"height-mode","未知高度模式");
            Schematic schematic=null;Structure nbt=null;int sx=3,sy=3,sz=3;
            if(s.contains("file")){
                var root=host.getDataFolder().toPath().resolve("structures").toAbsolutePath().normalize();
                var file=root.resolve(s.getString("file","")).normalize();
                if(!file.startsWith(root))throw Rules.error(s,"file","文件不在 structures 下");
                if(file.toString().endsWith(".schem")||file.toString().endsWith(".schematic")){schematic=new Schematic(file.toFile(),rotate);sx=schematic.width;sy=schematic.height;sz=schematic.length;}
                else if(file.toString().endsWith(".nbt")){
                nbt=Bukkit.getStructureManager().loadStructure(file.toFile());var size=nbt.getSize();
                sx=size.getBlockX();sy=size.getBlockY();sz=size.getBlockZ();
                if(sx<1||sx>16||sz<1||sz>16||sy<1||sy>32||nbt.getPaletteCount()<1)throw Rules.error(s,"file","单区块模板最大 16×32×16");
                }else throw Rules.error(s,"file","支持 .nbt / .schem / .schematic");
            }
            var ent=Rules.entity(s.getString("guard-type","zombie"));
            var biomes=new HashSet<NamespacedKey>();for(String v:Rules.strings(s,"biomes")){
                var k=Rules.key(v);if(Registry.BIOME.get(k)==null)throw Rules.error(s,"biomes","未知群系 "+v);biomes.add(k);
            }
            List<Loot> loot=new ArrayList<>();var table=Rules.section(s,"loot");
            for(String k:table.getKeys(false)){
                var row=Rules.section(table,k);Material mat=Rules.material(k);
                if(!mat.isItem())throw Rules.error(table,k,"必须可放入箱子");
                int min=Rules.integer(row,"min",1,1,mat.getMaxStackSize());
                loot.add(new Loot(mat,min,Rules.integer(row,"max",min,min,mat.getMaxStackSize()),Rules.number(row,"chance",1,0,1),Rules.integer(row,"stage",1,1,Integer.MAX_VALUE)));
            }
            double ringMin=Rules.number(s,"ring-min",0,0,30000000);
            sites.put(id,new Site(id,Rules.integer(s,"stage",1,1,Integer.MAX_VALUE),Rules.number(s,"chance",0,0,1),Rules.integer(s,"limit",10,1,100000),
              Rules.number(s,"spacing",128,0,30000000),ringMin,Rules.number(s,"ring-max",30000000,ringMin,30000000),Set.copyOf(biomes),nbt,schematic,rotate,heightMode,sx,sy,sz,ent,
              Rules.integer(s,"guards",0,0,16),List.copyOf(loot),Rules.strings(s,"first-rewards")));
        }
    }
    void start(){sql.submit(c->{try(var s=c.createStatement()){
        s.executeUpdate("CREATE TABLE IF NOT EXISTS ws_world_site (world VARCHAR(36), cx INT, cz INT, kind VARCHAR(40), x INT, y INT, z INT, PRIMARY KEY(world,cx,cz))");
    }return null;}).join();}
    void close(){live=false;cycles.close();}
    boolean allows(NamespacedKey k,int stage){return !controlVanilla||vanilla.getOrDefault(k,allowUnknown?1:Integer.MAX_VALUE)<=stage;}
    Location surface(Chunk c,Site s){
        var w=c.getWorld();int x=c.getX()*16+(16-s.sx)/2,z=c.getZ()*16+(16-s.sz)/2;
                int y=w.getHighestBlockYAt(x,z,s.heightMode.equals("seabed")?HeightMap.OCEAN_FLOOR:HeightMap.MOTION_BLOCKING_NO_LEAVES)+1;
        if(s.heightMode.equals("underground")){
            for(int target=y-s.sy-2;target>w.getMinHeight();target--)if(w.getBlockAt(x,target,z).getType().isAir()&&w.getBlockAt(x,target-1,z).getType().isSolid()){y=target;break;}
        }
        return new Location(w,x,y,z);
    }
    void generate(Chunk c){
        for(Site s:sites.values()) if(host.stage()>=s.stage && ThreadLocalRandom.current().nextDouble()<s.chance){
            var loc=surface(c,s);if(fits(loc,s)){spawn(s,loc,null);return;}
        }
    }
    private boolean fits(Location loc,Site s) {
        var w=loc.getWorld();int x=loc.getBlockX(),y=loc.getBlockY(),z=loc.getBlockZ();
        if(!host.controls(w)||host.stage()<s.stage||y<=w.getMinHeight()||y+s.sy>w.getMaxHeight()||
            (x>>4)!=((x+s.sx-1)>>4)||(z>>4)!=((z+s.sz-1)>>4)||!w.isChunkLoaded(x>>4,z>>4))return false;
        var spawn=w.getSpawnLocation();
        if(!nearSpawn.contains(s.id)&&distanceToFootprint(spawn.getX(),spawn.getZ(),x,z,s)<spawnClearance)return false;
        for(var pt:buffers)if(pt.world.equals(w.getName())&&!(pt.altar&&nearAltar.contains(s.id))&&distanceToFootprint(pt.x,pt.z,x,z,s)<pt.radius)return false;
        var c=loc.getChunk();if(c.getPersistentDataContainer().has(siteKey))return false;
        double r=Math.max(Math.abs(x-w.getWorldBorder().getCenter().getX()),Math.abs(z-w.getWorldBorder().getCenter().getZ()));
        if(r<s.inner||r>s.outer||(!s.biomes.isEmpty()&&!s.biomes.contains(loc.getBlock().getBiome().getKey())))return false;
        for(int dx=0;dx<s.sx;dx++)for(int dz=0;dz<s.sz;dz++){
            Block ground=w.getBlockAt(x+dx,y-1,z+dz);
            if(!ground.getType().isSolid() || ground.getState() instanceof TileState || protection.claimed(ground.getLocation()))return false;
            for(int dy=0;dy<s.sy;dy++){
                var b=w.getBlockAt(x+dx,y+dy,z+dz);
                if((!b.getType().isAir()&&!(s.heightMode.equals("seabed")&&b.getType()==Material.WATER))||!w.getWorldBorder().isInside(b.getLocation())||protection.claimed(b.getLocation()))return false;
            }
        }
        return true;
    }
    private static double distanceToFootprint(double px,double pz,int x,int z,Site site){
        return Math.hypot(px-Math.clamp(px,x,x+site.sx-1),pz-Math.clamp(pz,z,z+site.sz-1));
    }
    boolean submit(Site s,Location l,CommandSender sender){if(!fits(l,s))return false;spawn(s,l,sender);return true;}
    void spawn(Site s,Location l,CommandSender sender){
        if(!fits(l,s)){ if(sender!=null)sender.sendMessage("遗迹位置不可用，请选择单个已加载区块内平坦、空旷的野外位置。");return;}
        String uid=l.getWorld().getUID().toString();int x=l.getBlockX(),y=l.getBlockY(),z=l.getBlockZ(),cx=x>>4,cz=z>>4;
        sql.submit(c->{
            int count=0;try(var select=c.prepareStatement("SELECT kind,x,z,cx,cz FROM ws_world_site WHERE world=?")){
                select.setString(1,uid);try(var rs=select.executeQuery()){while(rs.next()){
                    if(rs.getString(1).equals(s.id))count++;
                    if((rs.getInt(4)==cx&&rs.getInt(5)==cz)||Math.hypot((double)x-rs.getInt(2),(double)z-rs.getInt(3))<s.spacing)return false;
                }}
            }if(count>=s.limit)return false;
            try(var ins=c.prepareStatement("INSERT INTO ws_world_site(world,cx,cz,kind,x,y,z) VALUES(?,?,?,?,?,?,?)")){
                ins.setString(1,uid);ins.setInt(2,cx);ins.setInt(3,cz);ins.setString(4,s.id);ins.setInt(5,x);ins.setInt(6,y);ins.setInt(7,z);ins.executeUpdate();
            }return true;
        }).whenComplete((approved,error)->{
            if(!host.isEnabled())return;
            Bukkit.getScheduler().runTask(host,()->{
                if(!live){if(Boolean.TRUE.equals(approved))release(uid,cx,cz);return;}
                if(error!=null||!Boolean.TRUE.equals(approved)){if(sender!=null)sender.sendMessage("遗迹未生成（数量、间距、位置或数据库限制）");return;}
                if(!fits(l,s)){release(uid,cx,cz);return;}
                place(s,l);if(sender!=null)sender.sendMessage("已生成 "+s.id);
            });
        });
    }
    void release(String uid,int x,int z){
        sql.submit(c->{try(var q=c.prepareStatement("DELETE FROM ws_world_site WHERE world=? AND cx=? AND cz=?")){
            q.setString(1,uid);q.setInt(2,x);q.setInt(3,z);q.executeUpdate();
        }return null;});
    }
    private void place(Site s,Location l){
        var w=l.getWorld();var c=l.getChunk();var data=c.getPersistentDataContainer();
                if(s.schematic!=null)s.schematic.place(l);
        else if(s.nbt!=null){
            int turn=s.rotate?(s.sx==s.sz?ThreadLocalRandom.current().nextInt(4):2*ThreadLocalRandom.current().nextInt(2)):0;
            var pivot=l.clone();StructureRotation rotation=StructureRotation.NONE;
            if(turn==1){rotation=StructureRotation.CLOCKWISE_90;pivot.add(s.sz-1,0,0);}
            if(turn==2){rotation=StructureRotation.CLOCKWISE_180;pivot.add(s.sx-1,0,s.sz-1);}
            if(turn==3){rotation=StructureRotation.COUNTERCLOCKWISE_90;pivot.add(0,0,s.sx-1);}
            s.nbt.place(pivot,false,rotation,Mirror.NONE,0,1,new Random());
        }
        else{
            l.getBlock().setType(Material.CAMPFIRE,false); l.clone().add(2,0,0).getBlock().setType(Material.OAK_LOG,false);
            l.clone().add(1,0,1).getBlock().setType(Material.CHEST,false);
        }
        data.set(siteKey,PersistentDataType.STRING,s.id);
        stock(s,l,false);cycles.capture(s,l);new StructureSpawnEvent(s.id,l).callEvent();
    }
    void stock(Site s,Location l,boolean reset){
        var w=l.getWorld();var c=l.getChunk();var data=c.getPersistentDataContainer();
        int count=0;String token=UUID.randomUUID().toString();data.set(guardGeneration,PersistentDataType.STRING,token);
        for(int i=0;i<s.guards;i++){
            var guard=(LivingEntity)w.spawnEntity(l.clone().add(.5,1,.5),s.guard);
            if(!guard.isValid())continue;
            guard.setPersistent(true);guard.setRemoveWhenFarAway(false);guard.getPersistentDataContainer().set(guardGeneration,PersistentDataType.STRING,token);
            guard.getPersistentDataContainer().set(homeKey,PersistentDataType.STRING,c.getX()+"/"+c.getZ());count++;
        }
        data.set(remainingKey,PersistentDataType.INTEGER,count);
        for(var state:c.getTileEntities())if(state instanceof Chest chest &&
            chest.getX()>=l.getBlockX()&&chest.getX()<l.getBlockX()+s.sx&&chest.getY()>=l.getBlockY()&&chest.getY()<l.getBlockY()+s.sy&&
            chest.getZ()>=l.getBlockZ()&&chest.getZ()<l.getBlockZ()+s.sz){
            if(protection.claimed(chest.getLocation())||(reset&&!chest.getBlockInventory().isEmpty()))continue;
            chest.getPersistentDataContainer().set(chestKey,PersistentDataType.STRING,s.id);chest.update();
            for(var row:s.loot)if(host.stage()>=row.stage&&ThreadLocalRandom.current().nextDouble()<row.chance)
                chest.getBlockInventory().addItem(new ItemStack(row.item,ThreadLocalRandom.current().nextInt(row.min,row.max+1)));
        }
    }
    void killed(LivingEntity mob) {
        String home=mob.getPersistentDataContainer().get(homeKey,PersistentDataType.STRING);
        if(home==null)return;String[] coords=home.split("/");
        Chunk c=mob.getWorld().getChunkAt(Integer.parseInt(coords[0]),Integer.parseInt(coords[1]));
        var p=c.getPersistentDataContainer();if(!Objects.equals(mob.getPersistentDataContainer().get(guardGeneration,PersistentDataType.STRING),p.get(guardGeneration,PersistentDataType.STRING)))return;int count=p.getOrDefault(remainingKey,PersistentDataType.INTEGER,0);
        p.set(remainingKey,PersistentDataType.INTEGER,Math.max(0,count-1));
    }
    String lockedMessage(){return locked;}
    boolean locked(Chest chest){
        return chest.getPersistentDataContainer().has(chestKey) && chest.getChunk().getPersistentDataContainer().getOrDefault(remainingKey,PersistentDataType.INTEGER,0)>0;
    }
    boolean open(Player player,Chest chest){
        String id=chest.getPersistentDataContainer().get(chestKey,PersistentDataType.STRING);
        if(id==null)return true;
        if(locked(chest)){player.sendMessage(locked);return false;}
        var site=sites.get(id);if(site==null)return true;
        host.once("firstsite:"+id,new UUID(0,0),first->{if(!first)return;
            host.record("structure",id,1,player.getUniqueId());
            new StructureFirstLootEvent(id,chest.getLocation(),player.getUniqueId()).callEvent();
            for(String cmd:site.rewards)Bukkit.dispatchCommand(Bukkit.getConsoleSender(),cmd.replace("{player}",player.getName()));
        });return true;
    }
    void discover(Player p,Chunk c){
        String id=c.getPersistentDataContainer().get(siteKey,PersistentDataType.STRING);
        if(id==null)return;
        host.once("site-seen:"+id,p.getUniqueId(),first->{if(first){            var at=cycles.anchor(c);p.sendMessage(discovered.replace("{site}",id));host.mapDiscovery(id,at);host.playModule().discovered(p,id);
            if(mapFallback&&!Bukkit.getPluginManager().isPluginEnabled("dynmap")&&!Bukkit.getPluginManager().isPluginEnabled("BlueMap")){
                var paper=new ItemStack(Material.PAPER);paper.editMeta(m->{m.displayName(net.kyori.adventure.text.Component.text("遗迹坐标 · "+id));m.lore(List.of(net.kyori.adventure.text.Component.text(at.getWorld().getName()+" "+at.getBlockX()+" "+at.getBlockY()+" "+at.getBlockZ())));});
                p.getInventory().addItem(paper).values().forEach(item->p.getWorld().dropItemNaturally(p.getLocation(),item));
            }}});
    }
}
