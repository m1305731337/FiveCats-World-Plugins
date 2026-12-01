package dev.worldcontrol;

import java.util.*;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.player.*;
import org.bukkit.scoreboard.Team;

/** Immutable, per-world spatial snapshot for restrictions evaluated on generation workers. */
final class PlayerContexts implements Listener {
    record Filter(double radius,String permission,String team,GameMode mode,Boolean op) {
        private static final Filter ANY=new Filter(-1,null,null,null,null);
        static Filter from(ConfigurationSection section) {
            ConfigurationSection p=RuleBook.section(section,"near-player");
            if(p==null) return ANY;
            for(String key:p.getKeys(false)) if(!Set.of("radius","permission","team","game-mode","op").contains(key))
                throw new IllegalArgumentException(p.getCurrentPath() + " 未知 " + key);
            Object raw=p.get("radius",32);
            if(!(raw instanceof Number n) || !Double.isFinite(n.doubleValue()) || n.doubleValue()<0 || n.doubleValue()>128)
                throw new IllegalArgumentException(p.getCurrentPath() + ".radius 需要 0..128");
            if(p.contains("op") && !p.isBoolean("op")) throw new IllegalArgumentException("near-player.op 需要 true/false");
            return new Filter(n.doubleValue(),p.getString("permission"),p.getString("team"),
                p.contains("game-mode")?GameMode.valueOf(p.getString("game-mode","").toUpperCase(Locale.ROOT)):null,
                p.isBoolean("op")?p.getBoolean("op"):null);
        }
        boolean matches(String world,int x,int y,int z) {
            if(this==ANY) return true;
            var cells=snapshot.get(world);
            if(cells==null) return false;
            int left=((int)Math.floor(x-radius))>>4, right=((int)Math.floor(x+radius))>>4;
            int top=((int)Math.floor(z-radius))>>4, bottom=((int)Math.floor(z+radius))>>4;
            for(int cx=left;cx<=right;cx++) for(int cz=top;cz<=bottom;cz++) {
                List<Person> people=cells.get(Chunk.getChunkKey(cx,cz));
                if(people==null) continue;
                for(Person person:people) {
                    double dx=person.x-x, dy=person.y-y, dz=person.z-z;
                    if(dx*dx+dy*dy+dz*dz>radius*radius) continue;
                    if((op==null || op==person.op) && (mode==null || mode==person.mode) &&
                       (team==null || team.equals(person.team)) && (permission==null || person.permissions.contains(permission))) return true;
                }
            }
            return false;
        }
    }
    private record Person(double x,double y,double z,boolean op,GameMode mode,String team,Set<String> permissions) { }
    private static volatile Map<String,Map<Long,List<Person>>> snapshot=Map.of();
    private final WorldControl plugin;
    private boolean needed;
    private Set<String> relevant=Set.of();
    private Set<String> configured=Set.of();
    private boolean global;
    PlayerContexts(WorldControl plugin) {this.plugin=plugin;}
    void start() {
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin,()->{
            if(!snapshotRequired()) return;
            Bukkit.getScheduler().runTask(plugin,this::capture);
        },20L,20L);
    }
    private volatile boolean sampling;
    private boolean snapshotRequired(){return sampling;}
    void update(RuleBook book) {
        Set<String> perms=new HashSet<>(), worlds=new HashSet<>();
        global=false;
        for(RuleBook.Row row:book.defaults().rows()) if(row.active() && row.spec().data().contains("near-player")) {
            collect(row,perms); global=true;
        }
        for(String world:book.names()) for(RuleBook.Row row:book.view(world).rows()) if(row.active() && row.spec().data().contains("near-player")) {
            worlds.add(world); collect(row,perms);
        }
        relevant=Set.copyOf(perms); configured=Set.copyOf(worlds);
        needed=global || !worlds.isEmpty(); sampling=needed;
        capture();
    }
    private static void collect(RuleBook.Row row,Set<String> perms) {
        String perm=Filter.from(row.spec().data()).permission();
        if(perm!=null) perms.add(perm);
    }
    private void capture() {
        if (!needed) {snapshot=Map.of(); return;}
        Map<String,Map<Long,List<Person>>> result=new HashMap<>();
        for(Player p:Bukkit.getOnlinePlayers()) {
            String world=p.getWorld().getName();
            if(!global && !configured.contains(world)) continue;
            Location l=p.getLocation();Set<String> perms=new HashSet<>();
            for(String permission:relevant) if(p.hasPermission(permission)) perms.add(permission);
            Team team=p.getScoreboard().getEntryTeam(p.getName());
            var person=new Person(l.getX(),l.getY(),l.getZ(),p.isOp(),p.getGameMode(),team==null?null:team.getName(),Set.copyOf(perms));
            result.computeIfAbsent(world,unused->new HashMap<>()).computeIfAbsent(
                    Chunk.getChunkKey(l.getBlockX()>>4,l.getBlockZ()>>4),unused->new ArrayList<>()).add(person);
        }
        // Maps and lists are constructed afresh and never mutated after publication.
        snapshot=result;
    }
    @EventHandler public void join(PlayerJoinEvent e) {if(needed) capture();}
    @EventHandler public void leave(PlayerQuitEvent e) {if(needed) Bukkit.getScheduler().runTask(plugin,this::capture);}
    @EventHandler public void changed(PlayerChangedWorldEvent e) {if(needed) capture();}
    void stop(){sampling=false; needed=false; snapshot=Map.of();}
}
