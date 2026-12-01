package cn.fivecats.worldstage.world;

import org.bukkit.*;
import java.lang.reflect.*;
import java.util.*;
import cn.fivecats.worldstage.WorldStagePlugin;

final class Protection {
    private final WorldStagePlugin host;
    private final List<Rules.Box> excludes;
        private final boolean enableGuard,enableCloud;
    private final String metaKey,metaValue;
    private boolean guard,cloud;
    private Method ready,meta;
    private volatile Set<String> generationBlocked=Set.of(); private final boolean awaitProviders; private volatile boolean initialized;
    private Object query,container;
    private Method adapt,applicable,size,virtual;
    private boolean warned;
    Protection(WorldStagePlugin host,List<Rules.Box> excludes,boolean enableGuard,boolean enableCloud,String metaKey,String metaValue) {
        this.host=host; this.excludes=List.copyOf(excludes);this.enableGuard=enableGuard;this.enableCloud=enableCloud;this.metaKey=metaKey;this.metaValue=metaValue;awaitProviders=(enableGuard&&Bukkit.getPluginManager().getPlugin("WorldGuard")!=null)||(enableCloud&&Bukkit.getPluginManager().getPlugin("CloudWorlds")!=null);
    }
    void initialize(){
        guard=enableGuard&&Bukkit.getPluginManager().isPluginEnabled("WorldGuard");
                var plugin=Bukkit.getPluginManager().getPlugin("CloudWorlds");
        cloud=enableCloud&&!metaKey.isBlank()&&plugin!=null&&plugin.isEnabled();
        if(cloud)try{
            Class<?> api=Class.forName("dev.cloudplugins.worlds.api.CloudWorldsAPI",true,plugin.getClass().getClassLoader());
            ready=api.getMethod("isReady");meta=api.getMethod("meta",World.class,String.class);
        }catch(ReflectiveOperationException|LinkageError failure){warn(failure.toString());}
        if (!guard){refreshGeneration();return;}
        try {
            Object wg=Class.forName("com.sk89q.worldguard.WorldGuard").getMethod("getInstance").invoke(null);
            Object platform=wg.getClass().getMethod("getPlatform").invoke(wg);
            container=Class.forName("com.sk89q.worldguard.internal.platform.WorldGuardPlatform").getMethod("getRegionContainer").invoke(platform);
            query=container.getClass().getMethod("createQuery").invoke(container);
            adapt=Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter").getMethod("adapt",Location.class);
            applicable=query.getClass().getMethod("getApplicableRegions",Class.forName("com.sk89q.worldedit.util.Location"));
            virtual=Class.forName("com.sk89q.worldguard.protection.ApplicableRegionSet").getMethod("isVirtual");
            size=Class.forName("com.sk89q.worldguard.protection.ApplicableRegionSet").getMethod("size");
        } catch(ReflectiveOperationException | LinkageError e) { warn(e.toString()); }
        refreshGeneration();
    }
    void refreshGeneration(){
        Set<String> blocks=new HashSet<>();
        boolean hasClaimsSPI=!Bukkit.getServicesManager().getRegistrations(WildernessProtection.class).isEmpty();
        for(World w:Bukkit.getWorlds()){
            if(!host.controls(w))continue;
            if(cloudProtected(w)||hasClaimsSPI){blocks.add(w.getName());continue;}
            if(guard){
                try{
                    Object we=Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter").getMethod("adapt",World.class).invoke(null,w);
                    Object manager=container.getClass().getMethod("get",Class.forName("com.sk89q.worldedit.world.World")).invoke(container,we);
                    if(manager==null||!((Map<?,?>)manager.getClass().getMethod("getRegions").invoke(manager)).isEmpty())blocks.add(w.getName());
                }catch(ReflectiveOperationException|RuntimeException|LinkageError e){blocks.add(w.getName());}
            }
        }
        generationBlocked=Set.copyOf(blocks);initialized=true;
    }
    boolean generationAllowed(String world,int cx,int cz){
        if((awaitProviders&&!initialized)||generationBlocked.contains(world))return false;
        for(var box:excludes)if(box.world().equals(world)&&cx*16<=box.x2()&&cx*16+15>=box.x1()&&cz*16<=box.z2()&&cz*16+15>=box.z1())return false;
        return true;
    }
    private void warn(String reason) {
        if(!warned) host.getLogger().warning("领地查询不可用，自动地形写入暂停。"+reason);
        warned=true;
    }
    List<String> outside(World w,double x,double z,double radius){
        Set<String> result=new LinkedHashSet<>();
        for(var area:excludes)if(area.world().equals(w.getName())&&(area.x1()<x-radius||area.x2()>x+radius||area.z1()<z-radius||area.z2()>z+radius))result.add("config_"+area.x1()+"_"+area.z1());
        for(var s:Bukkit.getServicesManager().getRegistrations(WildernessProtection.class))result.addAll(s.getProvider().outside(w,x,z,radius));
        if(guard)try{
            Object we=Class.forName("com.sk89q.worldedit.bukkit.BukkitAdapter").getMethod("adapt",World.class).invoke(null,w);
            Object manager=container.getClass().getMethod("get",Class.forName("com.sk89q.worldedit.world.World")).invoke(container,we);
            if(manager==null)throw new IllegalStateException("WorldGuard 无区域管理器");
            Map<?,?> map=(Map<?,?>)manager.getClass().getMethod("getRegions").invoke(manager);
            var point=Class.forName("com.sk89q.worldedit.math.BlockVector3");var px=point.getMethod("x");var pz=point.getMethod("z");
            for(var row:map.entrySet()){
                if(row.getKey().equals("__global__"))continue;Object region=row.getValue();
                Object min=region.getClass().getMethod("getMinimumPoint").invoke(region),max=region.getClass().getMethod("getMaximumPoint").invoke(region);
                if((int)px.invoke(min)<x-radius||(int)px.invoke(max)>x+radius||(int)pz.invoke(min)<z-radius||(int)pz.invoke(max)>z+radius)result.add(row.getKey().toString());
            }
        }catch(ReflectiveOperationException|RuntimeException|LinkageError e){warn(e.toString());throw new IllegalStateException("领地列表不可读，暂停本地边界收缩",e);}
        if(cloudProtected(w))result.add("cloudworlds_"+w.getName());
        return List.copyOf(result);
    }
    boolean cloudProtected(World world){
        if(!cloud)return false;
        try{return ready==null||meta==null||!Boolean.TRUE.equals(ready.invoke(null))||metaValue.equalsIgnoreCase(Objects.toString(meta.invoke(null,world,metaKey),""));}
        catch(ReflectiveOperationException|RuntimeException|LinkageError e){warn(e.toString());return true;}
    }
    boolean claimed(Location l) {
        for(var b:excludes) if(b.contains(l)) return true;
        var services=Bukkit.getServicesManager().getRegistrations(WildernessProtection.class);
        if(cloudProtected(l.getWorld()))return true;
        try {
            for(var s:services) if(s.getProvider().isClaimed(l)) return true;
            if(!guard) return false;
            if(query==null||size==null) return true;
            Object set=applicable.invoke(query,adapt.invoke(null,l));
            if((boolean)virtual.invoke(set)) return true;
            return (int)size.invoke(set)>0;
        } catch(ReflectiveOperationException|RuntimeException|LinkageError e) { warn(e.toString());return true; }
    }
}
