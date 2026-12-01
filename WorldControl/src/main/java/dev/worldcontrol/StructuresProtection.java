package dev.worldcontrol;

import java.lang.reflect.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.event.*;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.util.BoundingBox;

/** Optional WorldGuard 7 region API. The region manager supports concurrent spatial queries. */
final class StructuresProtection implements Listener {
    private final WorldControl plugin;
    private volatile Bridge bridge;
    private final java.util.concurrent.ConcurrentMap<java.util.UUID,Object> worlds=new java.util.concurrent.ConcurrentHashMap<>();
    private volatile boolean present;
    private final AtomicBoolean reported=new AtomicBoolean();
    StructuresProtection(WorldControl plugin) {
        this.plugin=plugin;
        Plugin wg=Bukkit.getPluginManager().getPlugin("WorldGuard");
        present=wg!=null;
        if (wg!=null && wg.isEnabled()) connect(wg);
    }
    @EventHandler public void enable(PluginEnableEvent e) {
        if (e.getPlugin().getName().equals("WorldGuard")) connect(e.getPlugin());
    }
    @EventHandler public void disable(PluginDisableEvent e) {
        if (e.getPlugin().getName().equals("WorldGuard")) {present=true; bridge=null;}
    }
    private void connect(Plugin wg) {
        present=true;
        try { bridge=new Bridge(wg.getClass().getClassLoader());reported.set(false);for(World w:Bukkit.getWorlds()) remember(w); }
        catch (ReflectiveOperationException | LinkageError ex) { warn(ex); }
    }
    private void warn(Throwable ex) {
        if (reported.compareAndSet(false,true)) plugin.getLogger().warning(
            "WorldGuard 区域查询暂不可用。启用了 check-worldguard 的遗迹暂停生成。"+ex);
    }
    void remember(World w) {
        Bridge b=bridge;
        if(b!=null) try {worlds.put(w.getUID(),b.adapt.invoke(null,w));}catch(ReflectiveOperationException ex){warn(ex);}
    }
    void forget(World w){worlds.remove(w.getUID());}
    boolean overlaps(World w,BoundingBox box) {
        if (!present) return false;
        Bridge b=bridge;
        if (b==null) return true;
        Object adapter=worlds.get(w.getUID());
        if(adapter==null) return true;
        try { return b.overlaps(adapter,box); }
        catch (ReflectiveOperationException | RuntimeException ex) {warn(ex); return true;}
    }
    private static final class Bridge {
        private final Object regions;
        private final Method adapt,getManager,at,query,size;
        private final Constructor<?> cuboid;
        Bridge(ClassLoader loader) throws ReflectiveOperationException {
            Class<?> wg=loader.loadClass("com.sk89q.worldguard.WorldGuard");
            Object inst=wg.getMethod("getInstance").invoke(null);
            Object platform=wg.getMethod("getPlatform").invoke(inst);
            regions=loader.loadClass("com.sk89q.worldguard.internal.platform.WorldGuardPlatform").getMethod("getRegionContainer").invoke(platform);
            Class<?> editWorld=loader.loadClass("com.sk89q.worldedit.world.World");
            adapt=loader.loadClass("com.sk89q.worldedit.bukkit.BukkitAdapter").getMethod("adapt",World.class);
            getManager=loader.loadClass("com.sk89q.worldguard.protection.regions.RegionContainer").getMethod("get",editWorld);
            Class<?> vector=loader.loadClass("com.sk89q.worldedit.math.BlockVector3");
            at=vector.getMethod("at",int.class,int.class,int.class);
            cuboid=loader.loadClass("com.sk89q.worldguard.protection.regions.ProtectedCuboidRegion").getConstructor(String.class,vector,vector);
            Class<?> region=loader.loadClass("com.sk89q.worldguard.protection.regions.ProtectedRegion");
            query=loader.loadClass("com.sk89q.worldguard.protection.managers.RegionManager").getMethod("getApplicableRegions",region);
            size=loader.loadClass("com.sk89q.worldguard.protection.ApplicableRegionSet").getMethod("size");
        }
        boolean overlaps(Object adapter,BoundingBox b) throws ReflectiveOperationException {
            Object manager=getManager.invoke(regions,adapter);
            if (manager==null) return true;
            Object lo=at.invoke(null,(int)Math.floor(b.getMinX()),(int)Math.floor(b.getMinY()),(int)Math.floor(b.getMinZ()));
            Object hi=at.invoke(null,(int)Math.floor(b.getMaxX()),(int)Math.floor(b.getMaxY()),(int)Math.floor(b.getMaxZ()));
            Object result=query.invoke(manager,cuboid.newInstance("wc_query",lo,hi));
            return ((Number)size.invoke(result)).intValue()>0;
        }
    }
}
