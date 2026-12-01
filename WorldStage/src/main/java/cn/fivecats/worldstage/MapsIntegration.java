package cn.fivecats.worldstage;

import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;

/** Uses the optional plugins' public API through their own class loaders. */
final class MapsIntegration {
    private static final String SET="fivecats_worldstage";
    private final WorldStagePlugin host;
    private final Map<String,Point> points=new HashMap<>();
    private final Set<String> warnings=new HashSet<>();
    private long generation;
    private boolean dirty=true;
    private record Point(String world,String site,int x,int y,int z){
        String key(){return world+"_"+x+"_"+y+"_"+z;}
    }
    MapsIntegration(WorldStagePlugin host){this.host=host;}
    static void schema(Connection c)throws SQLException{
        try(var st=c.createStatement()){
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ws_world_mapmarks (world_name VARCHAR(128) NOT NULL,site VARCHAR(96) NOT NULL,x INTEGER NOT NULL,y INTEGER NOT NULL,z INTEGER NOT NULL,PRIMARY KEY(world_name,x,y,z))");
        }
    }
    void load(){
        long version=++generation;
        points.clear();dirty=true;
        host.async(c->{var found=new ArrayList<Point>();
            try(var s=c.createStatement();var r=s.executeQuery("SELECT world_name,site,x,y,z FROM ws_world_mapmarks")){
                while(r.next())found.add(new Point(r.getString(1),r.getString(2),r.getInt(3),r.getInt(4),r.getInt(5)));
            }return found;},result->{if(version==generation){for(var p:result)points.put(p.key(),p);dirty=true;}});
    }
    void mark(String site,Location at){
        Point p=new Point(at.getWorld().getName(),site,at.getBlockX(),at.getBlockY(),at.getBlockZ());
        if(points.containsKey(p.key()))return;
        long version=generation;CoreState scope=host.state();
        host.async(c->{
            if(host.store().read(c).season()!=scope.season())return false;
            try(var s=c.prepareStatement("SELECT 1 FROM ws_world_mapmarks WHERE world_name=? AND x=? AND y=? AND z=?")){
                s.setString(1,p.world());s.setInt(2,p.x());s.setInt(3,p.y());s.setInt(4,p.z());try(var r=s.executeQuery()){if(r.next())return true;}
            }
            try(var s=c.prepareStatement("INSERT INTO ws_world_mapmarks VALUES(?,?,?,?,?)")){
                s.setString(1,p.world());s.setString(2,p.site());s.setInt(3,p.x());s.setInt(4,p.y());s.setInt(5,p.z());s.executeUpdate();
            }return true;
        },ok->{if(ok&&version==generation){points.put(p.key(),p);dirty=true;}});
    }
    void invalidate(){dirty=true;}
    private final Set<String> active=new HashSet<>();
    void sync(boolean remove){
        for(String name:List.of("dynmap","BlueMap")){
            Plugin plugin=Bukkit.getPluginManager().getPlugin(name);
            if(plugin==null||!plugin.isEnabled()){active.remove(name);continue;}
            boolean enabled=!remove&&host.getConfig().getBoolean("hooks."+name.toLowerCase(Locale.ROOT),true);
            if(enabled&&active.contains(name)&&!dirty || !enabled&&!active.contains(name))continue;
            try{
                boolean ready=name.equals("dynmap")?dynmap(plugin,enabled):blueMap(plugin,enabled);
                if(ready&&enabled)active.add(name);else active.remove(name);
            }catch(ReflectiveOperationException|LinkageError|RuntimeException ex){
                if(warnings.add(name+ex.getClass().getName()))host.getLogger().warning(name+" 地图 API："+ex);
                active.remove(name);
            }
        }
        dirty=false;
    }
    private double radius(World w){return w.getPersistentDataContainer().getOrDefault(new NamespacedKey(host,"border_radius"),PersistentDataType.DOUBLE,w.getWorldBorder().getSize()/2);}
    private boolean dynmap(Plugin plugin,boolean enabled)throws ReflectiveOperationException {
        ClassLoader cl=plugin.getClass().getClassLoader();
        Object api=cl.loadClass("org.dynmap.DynmapCommonAPI").getMethod("getMarkerAPI").invoke(plugin);
        if(api==null)return false;
        Class<?> a=cl.loadClass("org.dynmap.markers.MarkerAPI"),s=cl.loadClass("org.dynmap.markers.MarkerSet");
        Object set=a.getMethod("getMarkerSet",String.class).invoke(api,SET);
        if(set!=null)s.getMethod("deleteMarkerSet").invoke(set);
        if(!enabled)return true;
        set=a.getMethod("createMarkerSet",String.class,String.class,Set.class,boolean.class).invoke(api,SET,"世界阶段",null,false);
        Class<?> icon=cl.loadClass("org.dynmap.markers.MarkerIcon");
        Object symbol=a.getMethod("getMarkerIcon",String.class).invoke(api,"default");
        var area=s.getMethod("createAreaMarker",String.class,String.class,boolean.class,String.class,double[].class,double[].class,boolean.class);
        var poi=s.getMethod("createMarker",String.class,String.class,String.class,double.class,double.class,double.class,icon,boolean.class);
        for(World w:Bukkit.getWorlds())if(host.controls(w)){
            var o=w.getWorldBorder().getCenter();double r=radius(w),x=o.getX(),z=o.getZ();
            area.invoke(set,"border_"+w.getUID(),host.current().name(),false,w.getName(),new double[]{x-r,x+r,x+r,x-r},new double[]{z-r,z-r,z+r,z+r},false);
            for(Point point:points.values())if(point.world().equals(w.getName()))poi.invoke(set,point.key(),point.site(),point.world(),(double)point.x(),(double)point.y(),(double)point.z(),symbol,false);
        }return true;
    }
    @SuppressWarnings("unchecked")
    private boolean blueMap(Plugin plugin,boolean enabled)throws ReflectiveOperationException {
        String pkg="de.bluecolored.bluemap.api.";
        ClassLoader cl=plugin.getClass().getClassLoader();Class<?> api=cl.loadClass(pkg+"BlueMapAPI");
        Object instance=((Optional<?>)api.getMethod("getInstance").invoke(null)).orElse(null);if(instance==null)return false;
        Class<?> map=cl.loadClass(pkg+"BlueMapMap"),bWorld=cl.loadClass(pkg+"BlueMapWorld"),set=cl.loadClass(pkg+"markers.MarkerSet");
        for(Object m:(Collection<?>)api.getMethod("getMaps").invoke(instance))((Map<?,?>)map.getMethod("getMarkerSets").invoke(m)).remove(SET);
        if(!enabled)return true;
        Class<?> shape=cl.loadClass(pkg+"math.Shape"),vector=cl.loadClass("com.flowpowered.math.vector.Vector3d");
        var rect=shape.getMethod("createRect",double.class,double.class,double.class,double.class);
        var shapeMarker=cl.loadClass(pkg+"markers.ShapeMarker").getConstructor(String.class,shape,float.class);
        var marker=cl.loadClass(pkg+"markers.POIMarker").getConstructor(String.class,vector);
        var pos=vector.getConstructor(double.class,double.class,double.class);
        for(World w:Bukkit.getWorlds())if(host.controls(w)){
            Object bw=((Optional<?>)api.getMethod("getWorld",Object.class).invoke(instance,w)).orElse(null);if(bw==null)continue;
            Object group=set.getConstructor(String.class).newInstance("世界阶段");
            var marks=(Map<String,Object>)set.getMethod("getMarkers").invoke(group);
            var o=w.getWorldBorder().getCenter();double r=radius(w);
            Object outline=rect.invoke(null,o.getX()-r,o.getZ()-r,o.getX()+r,o.getZ()+r);
            marks.put("border",shapeMarker.newInstance(host.current().name(),outline,(float)w.getSeaLevel()));
            for(Point p:points.values())if(p.world().equals(w.getName()))marks.put(p.key(),marker.newInstance(p.site(),pos.newInstance((double)p.x(),(double)p.y(),(double)p.z())));
            for(Object m:(Collection<?>)bWorld.getMethod("getMaps").invoke(bw))((Map<String,Object>)map.getMethod("getMarkerSets").invoke(m)).put(SET,group);
        }return true;
    }
}

