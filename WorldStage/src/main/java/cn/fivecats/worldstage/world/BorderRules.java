package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.WorldStagePlugin;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import java.util.*;

final class BorderRules {
    final double x,z,speed,damage,buffer;
    final Map<String,double[]> centers=new HashMap<>();
    final Map<String,Double> scales=new HashMap<>();
    final String mode,frontierMessage;
    final int safeRange;
    final Set<UUID> returning=new HashSet<>();
    final boolean pregen;
    final int interval;
    final List<String> rewards,guardCommands;
    final WorldStagePlugin host;final Protection protection;
    final NamespacedKey targetKey,previousKey;
    final Map<UUID,Cursor> work=new LinkedHashMap<>();
    final Set<UUID> pending=new HashSet<>();
    final Set<String> awards=new HashSet<>();
    private record Visual(int color,double density,float size){}
    private final Map<Integer,Visual> visual=new HashMap<>();
    private final Map<UUID,org.bukkit.boss.BossBar> bars=new HashMap<>();
    private final boolean useChunky;
    private final String expansionTitle;
    int ticks;
    static final class Cursor{
        final int minX,maxX,minZ,maxZ;final double cx,cz,inner,outer;
        int x,z;
        Cursor(double cx,double cz,double inner,double outer){
            this.cx=cx;this.cz=cz;this.inner=inner;this.outer=outer;
            minX=(int)Math.floor((cx-outer)/16);maxX=(int)Math.floor((cx+outer)/16);
            minZ=(int)Math.floor((cz-outer)/16);maxZ=(int)Math.floor((cz+outer)/16);x=minX;z=minZ;
        }
        int[] next(){
            // Skip the whole interior span of a row in O(1).
            while(z<=maxZ){
                if(z*16>=cz-inner && z*16+15<=cz+inner && x*16>=cx-inner && x*16+15<=cx+inner)
                    x=(int)Math.floor((cx+inner-15)/16)+1;
                if(x<=maxX)return new int[]{x++,z};
                x=minX;z++;
            }
            return null;
        }
    }
    BorderRules(WorldStagePlugin host,ConfigurationSection s,Protection protection) {
        this.host=host;this.protection=protection;
        x=Rules.number(s,"center-x",0,-29999984,29999984);z=Rules.number(s,"center-z",0,-29999984,29999984);
        speed=Rules.number(s,"speed",10,0.001,1000000);
        damage=Rules.number(s,"damage",0.2,0,10000);buffer=Rules.number(s,"buffer",5,0,1000000);
        safeRange=Rules.integer(s,"safe-search-radius",4,1,8);
        mode=s.getString("mode","damage");if(!Set.of("damage","teleport","vanilla").contains(mode))throw Rules.error(s,"mode","未知方式");
        pregen=s.getBoolean("pregen",false);interval=Rules.integer(s,"pregen-interval-ticks",5,1,1200);
        rewards=Rules.strings(s,"frontier-rewards");guardCommands=Rules.strings(s,"guard-reset-commands");frontierMessage=s.getString("frontier-message","");
                var perWorld=Rules.section(s,"world-centers");
        for(String name:perWorld.getKeys(false)){var row=Rules.section(perWorld,name);centers.put(name,new double[]{Rules.number(row,"x",x,-29999984,29999984),Rules.number(row,"z",z,-29999984,29999984)});}
        var factors=Rules.section(s,"scales");
        for(String w:factors.getKeys(false))scales.put(w,Rules.number(factors,w,1,0.0001,100));
                useChunky=s.getBoolean("chunky",true);expansionTitle=s.getString("expansion-title","世界正在苏醒…");
        var styles=Rules.section(s,"particles");
        for(String k:styles.getKeys(false)){var row=Rules.section(styles,k);String raw=row.getString("color","FFFFFF");
            if(!raw.matches("[0-9a-fA-F]{6}"))throw Rules.error(row,"color","需要 RRGGBB");
            visual.put(Rules.stageKey(k),new Visual(Integer.parseInt(raw,16),Rules.number(row,"density",0,0,1),(float)Rules.number(row,"size",1,0.1,4)));}
        targetKey=new NamespacedKey(host,"border_radius");previousKey=new NamespacedKey(host,"border_previous");
    }
    double centerX(String world){var c=centers.get(world);return c==null?x:c[0];}
    double centerZ(String world){var c=centers.get(world);return c==null?z:c[1];}
    void stage(World w,boolean reset,boolean advance){
        double x=centerX(w.getName()),z=centerZ(w.getName());
        double want=Math.min(w.getWorldBorder().getMaxSize()/2d,host.current().radius()*scales.getOrDefault(w.getName(),1d));
        double old=w.getPersistentDataContainer().getOrDefault(targetKey,PersistentDataType.DOUBLE,-1d);
        double now=w.getWorldBorder().getSize()/2;
        if(old<0 && now < w.getWorldBorder().getMaxSize()/2d-1 && !reset) want=Math.max(now,want);
        if(!reset&&old>0)want=Math.max(old,want);
        if(reset&&old>want){
            host.getLogger().warning("赛季边界收缩 "+w.getName()+" "+old+" → "+want);
                        var claims=protection.outside(w,x,z,want);
            host.getLogger().info("缩界影响清单 "+w.getName()+"，"+claims.size()+" 个区域："+claims);
            for(String region:claims)for(String cmd:guardCommands)Bukkit.dispatchCommand(Bukkit.getConsoleSender(),cmd.replace("{claim}",region).replace("{world}",w.getName()).replace("{radius}",Double.toString(want)));
        }
        w.getWorldBorder().setCenter(x,z);
        w.getWorldBorder().setDamageAmount(mode.equals("vanilla")?0.2:damage);
        w.getWorldBorder().setDamageBuffer(mode.equals("vanilla")?5:buffer);
        if(old<0 || reset || Math.abs(now-want)>.001) set(w,want,speed,old>=0&&!reset,advance&&old>0&&want>old);
        else w.getPersistentDataContainer().set(targetKey,PersistentDataType.DOUBLE,want);
        if(reset){w.getPersistentDataContainer().remove(previousKey);work.remove(w.getUID());awards.clear();}
    }
    void set(World w,double radius,double velocity,boolean animate,boolean expansion) {
        double x=centerX(w.getName()),z=centerZ(w.getName());var border=w.getWorldBorder();double now=border.getSize()/2;var p=w.getPersistentDataContainer();
        double old=p.getOrDefault(targetKey,PersistentDataType.DOUBLE,now);
        if(expansion)p.set(previousKey,PersistentDataType.DOUBLE,old);
        long seconds=animate?(long)Math.ceil(Math.abs(radius-now)/velocity):0;
        if(seconds<=0)border.setSize(radius*2);else border.setSize(radius*2,seconds);
        p.set(targetKey,PersistentDataType.DOUBLE,radius);
        if(expansion){
            Bukkit.getPluginManager().callEvent(new BorderExpandEvent(w,old,radius,host.stage()));
            if(!expansionTitle.isBlank() && seconds>0){
                var prior=bars.remove(w.getUID());if(prior!=null)prior.removeAll();
                bars.put(w.getUID(),Bukkit.createBossBar(expansionTitle,org.bukkit.boss.BarColor.BLUE,org.bukkit.boss.BarStyle.SOLID));
            }
            if(pregen&&!chunky(w,radius))work.put(w.getUID(),new Cursor(x,z,old,radius));
        }
    }
    private boolean chunky(World world,double radius){
        if(!useChunky||!Bukkit.getPluginManager().isPluginEnabled("Chunky"))return false;
        try{
            var type=Class.forName("org.popcraft.chunky.api.ChunkyAPI");Object api=Bukkit.getServicesManager().load(type);
            if(api==null)return false;
            if((boolean)type.getMethod("isRunning",String.class).invoke(api,world.getName())){host.getLogger().info("Chunky 已在 "+world.getName()+" 工作，保留现有任务");return true;}
            return (boolean)type.getMethod("startTask",String.class,String.class,double.class,double.class,double.class,double.class,String.class)
                .invoke(api,world.getName(),"square",centerX(world.getName()),centerZ(world.getName()),radius,radius,"concentric");
        }catch(ReflectiveOperationException|RuntimeException|LinkageError failure){host.getLogger().warning("Chunky 调用失败，使用内置预生成 "+failure.getMessage());return false;}
    }
    void close(){bars.values().forEach(org.bukkit.boss.BossBar::removeAll);bars.clear();work.clear();}
    private void visuals(){
        for(var it=bars.entrySet().iterator();it.hasNext();){
            var row=it.next();var world=Bukkit.getWorld(row.getKey());var bar=row.getValue();
            if(world==null){bar.removeAll();it.remove();continue;}
            double now=world.getWorldBorder().getSize()/2,from=world.getPersistentDataContainer().getOrDefault(previousKey,PersistentDataType.DOUBLE,now),to=world.getPersistentDataContainer().getOrDefault(targetKey,PersistentDataType.DOUBLE,now);
            if(Math.abs(to-now)<.05||to<=from){bar.removeAll();it.remove();continue;}
            bar.setProgress(Math.clamp((now-from)/(to-from),0,1));
            for(var p:bar.getPlayers())if(!p.getWorld().equals(world))bar.removePlayer(p);
            for(var p:world.getPlayers())if(!bar.getPlayers().contains(p))bar.addPlayer(p);
        }
        var style=visual.get(host.stage());if(style==null||style.density<=0)return;
        var rng=java.util.concurrent.ThreadLocalRandom.current();var dust=new Particle.DustOptions(Color.fromRGB(style.color),style.size);
        for(var p:Bukkit.getOnlinePlayers()){
            var w=p.getWorld();if(!host.controls(w))continue;var loc=p.getLocation();double r=w.getWorldBorder().getSize()/2;
            double x=centerX(w.getName()),z=centerZ(w.getName());double dx=loc.getX()-x,dz=loc.getZ()-z;if(Math.abs(r-Math.max(Math.abs(dx),Math.abs(dz)))>18)continue;
            boolean wallX=Math.abs(dx)>Math.abs(dz);for(int i=0;i<18;i++)if(rng.nextDouble()<style.density){
                double a=wallX?x+Math.copySign(r,dx):loc.getX()+rng.nextDouble(-4,4);
                double b=wallX?loc.getZ()+rng.nextDouble(-4,4):z+Math.copySign(r,dz);
                p.spawnParticle(Particle.DUST,a,loc.getY()+rng.nextDouble(0,4),b,1,0,0,0,0,dust);
            }
        }
    }
    void tick(double minimumTPS){
        if(++ticks%10==0)visuals();
        if(!pregen || ticks%interval!=0 || Bukkit.getTPS()[0]<minimumTPS)return;
        for(var iter=work.entrySet().iterator();iter.hasNext();){
            var next=iter.next();World w=Bukkit.getWorld(next.getKey());if(w==null||!host.controls(w)){iter.remove();continue;}
            if(pending.contains(next.getKey()))continue;
            int[] coords=next.getValue().next();
            if(coords==null){iter.remove();continue;}
            pending.add(w.getUID());
            w.getChunkAtAsync(coords[0],coords[1],true,false).whenComplete((chunk,err)->{
                if(host.isEnabled())Bukkit.getScheduler().runTask(host,()->{pending.remove(w.getUID());if(err!=null)host.getLogger().warning("区块预生成失败 "+err.getMessage());});
            });
        }
    }
    private static boolean safeCell(Location at){
        var w=at.getWorld();int x=at.getBlockX(),y=at.getBlockY(),z=at.getBlockZ();
        if(y<=w.getMinHeight()||y+1>=w.getMaxHeight()||!w.isChunkLoaded(x>>4,z>>4)||!w.getWorldBorder().isInside(at))return false;
        Material floor=w.getBlockAt(x,y-1,z).getType();
        if(!floor.isSolid()||floor==Material.MAGMA_BLOCK||floor==Material.CACTUS||floor==Material.CAMPFIRE||floor==Material.SOUL_CAMPFIRE)return false;
        return w.getBlockAt(x,y,z).getType().isAir() && w.getBlockAt(x,y+1,z).getType().isAir();
    }
    private Location nearestSafe(Player player,Location to){
        World w=to.getWorld();var b=w.getWorldBorder();Location center=b.getCenter();
        double half=Math.max(0,b.getSize()/2-0.51);
        int cx=(int)Math.floor(Math.clamp(to.getX(),center.getX()-half,center.getX()+half));
        int cz=(int)Math.floor(Math.clamp(to.getZ(),center.getZ()-half,center.getZ()+half));
        var last=player.getLocation();Location best=last.getWorld()==w&&safeCell(last)?last:null;
        double distance=best==null?Double.POSITIVE_INFINITY:best.distanceSquared(to);
        for(int x=cx-safeRange;x<=cx+safeRange;x++)for(int z=cz-safeRange;z<=cz+safeRange;z++)
            for(int dy=-safeRange;dy<=safeRange;dy++){
                Location candidate=new Location(w,x+0.5,to.getBlockY()+dy,z+0.5,to.getYaw(),to.getPitch());
                double d=candidate.distanceSquared(to);if(d<distance&&safeCell(candidate)){best=candidate;distance=d;}
            }
        if(best!=null)return best;
        Location spawn=w.getSpawnLocation();return safeCell(spawn)?spawn:null;
    }
    void move(Player player, Location to){
        var w=to.getWorld();var b=w.getWorldBorder();
        if(mode.equals("teleport")&&!b.isInside(to)){
            if(returning.contains(player.getUniqueId()))return;
            Location safe=nearestSafe(player,to);
            if(safe!=null){
                UUID id=player.getUniqueId();returning.add(id);
                player.teleportAsync(safe).whenComplete((ok,err)->{if(host.isEnabled())Bukkit.getScheduler().runTask(host,()->returning.remove(id));});
            }
            return;
        }
        if(rewards.isEmpty()&&frontierMessage.isEmpty())return;
        var data=w.getPersistentDataContainer();
        double inner=data.getOrDefault(previousKey,PersistentDataType.DOUBLE,-1d);
        double d=Math.max(Math.abs(to.getX()-centerX(w.getName())),Math.abs(to.getZ()-centerZ(w.getName())));
        if(inner<0||d<=inner||!b.isInside(to))return;
        String key="frontier:"+w.getName()+":"+inner+":"+data.getOrDefault(targetKey,PersistentDataType.DOUBLE,0d);
        String local=player.getUniqueId()+key;if(!awards.add(local))return;
        host.once(key,player.getUniqueId(),first->{if(!first)return;
            for(String cmd:rewards)Bukkit.dispatchCommand(Bukkit.getConsoleSender(),cmd.replace("{player}",player.getName()));
            if(!frontierMessage.isBlank())Bukkit.broadcastMessage(frontierMessage.replace("{player}",player.getName()));
        });
    }
}
