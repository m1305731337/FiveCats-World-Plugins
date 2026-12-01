package dev.worldcontrol;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.*;
import java.util.*;
import org.bukkit.*;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.*;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.BoundingBox;

/** Live entity actions run on the server thread. State changes in SQLite run on the journal writer. */
final class StructuresEntityReplay implements Listener {
    private static final NamespacedKey OWNER=Objects.requireNonNull(NamespacedKey.fromString("worldcontrol:journal_owner"));
    private static final NamespacedKey DIRTY=Objects.requireNonNull(NamespacedKey.fromString("worldcontrol:journal_interacted"));
    static final int PRESENT=0, REMOVING=1, REMOVED=2, SPAWNING=3;
    private static final String[] FIELDS={"custom_name","CustomName","Owner","owner","Tame","tame","equipment",
        "ArmorItems","HandItems","body_armor_item","SaddleItem","Items","items","Inventory","inventory","Offers","offers",
        "Xp","xp","VillagerData","villager_data","BukkitValues","Tags","tags","NoAI","PersistenceRequired","Variant","variant"};
    private final Method parse,get;
    StructuresEntityReplay() {
        Method p=null,g=null;
        try {
            p=Class.forName("net.minecraft.nbt.TagParser").getMethod("parseCompoundFully",String.class);
            g=Class.forName("net.minecraft.nbt.CompoundTag").getMethod("get",String.class);
        } catch(ReflectiveOperationException unavailable) {p=null;g=null;}
        parse=p;get=g;
    }
    static void schema(Statement s) throws SQLException {
        // Older mobs rows have UUIDs but no provenance fingerprint. Leave these intact and unmanaged.
        s.execute("CREATE TABLE IF NOT EXISTS mob_replay (id TEXT NOT NULL,uuid TEXT NOT NULL,signature TEXT NOT NULL,state INTEGER NOT NULL DEFAULT 0,payload BLOB,px REAL,py REAL,pz REAL,yaw REAL,pitch REAL,operation TEXT,PRIMARY KEY(id,uuid))");
        boolean migrated=false;
        try(var columns=s.executeQuery("PRAGMA table_info(mob_replay)")){while(columns.next())if("operation".equals(columns.getString("name")))migrated=true;}
        if(!migrated)s.execute("ALTER TABLE mob_replay ADD COLUMN operation TEXT");
    }
    private static boolean protectedMob(Entity e) {
        return !(e instanceof LivingEntity l) || e instanceof Player || e instanceof ArmorStand ||
            e.customName()!=null || e.isInsideVehicle() || !e.getPassengers().isEmpty() || l.isLeashed() ||
            e instanceof Tameable t && t.isTamed() || e instanceof Villager v && (v.getVillagerExperience()>0 || v.getVillagerLevel()>1) ||
            e.getPersistentDataContainer().has(DIRTY);
    }
    private String fingerprint(Entity e) {
        if(parse==null) return null;
        try {
            String snbt=e.getAsString();
            if(snbt==null || snbt.length()>1_000_000) return null;
            Object tag=parse.invoke(null,snbt);MessageDigest d=MessageDigest.getInstance("SHA-256");
            for(String key:FIELDS) {
                Object field=get.invoke(tag,key);
                if(field!=null) {d.update(key.getBytes(StandardCharsets.UTF_8));d.update((byte)0);
                    d.update(field.toString().getBytes(StandardCharsets.UTF_8));d.update((byte)0);}
            }
            return HexFormat.of().formatHex(d.digest());
        } catch(ReflectiveOperationException | NoSuchAlgorithmException | RuntimeException ex){return null;}
    }
    String capture(String owner,Entity e) {
        if(protectedMob(e)) return null;
        var data=e.getPersistentDataContainer();
        String other=data.get(OWNER,PersistentDataType.STRING);
        if(other!=null && !other.equals(owner)) return null;
        data.set(OWNER,PersistentDataType.STRING,owner);
        String fp=fingerprint(e);
        if(fp==null)data.remove(OWNER);
        return fp;
    }
    private void dirty(Entity e) {
        if(e.getPersistentDataContainer().has(OWNER,PersistentDataType.STRING))
            e.getPersistentDataContainer().set(DIRTY,PersistentDataType.BYTE,(byte)1);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void interact(PlayerInteractEntityEvent e){dirty(e.getRightClicked());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void tame(EntityTameEvent e){dirty(e.getEntity());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void leash(PlayerLeashEntityEvent e){dirty(e.getEntity());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void mount(EntityMountEvent e){if(e.getEntity() instanceof Player)dirty(e.getMount());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void inventory(InventoryOpenEvent e){
        if(e.getInventory().getHolder() instanceof Entity mob)dirty(mob);
        if(e.getInventory() instanceof org.bukkit.inventory.MerchantInventory i && i.getMerchant() instanceof Entity mob)dirty(mob);
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void damage(EntityDamageByEntityEvent e){
        if(e.getDamager() instanceof Player || e.getDamager() instanceof Projectile p && p.getShooter() instanceof Player)dirty(e.getEntity());
    }
    record Row(long key,UUID uuid,String signature,int state,byte[] payload,double x,double y,double z,float yaw,float pitch,String operation) {
        Row stable(int next) {return new Row(key,uuid,signature,next,payload,x,y,z,yaw,pitch,operation);}
    }
    record Prepared(Row row,byte[] bytes,Location at,String token) {}
    private static final String COLUMNS="rowid,uuid,signature,state,payload,px,py,pz,yaw,pitch,operation";
    private static Row read(ResultSet q) throws SQLException {
        if(!q.next())return null;
        return new Row(q.getLong(1),UUID.fromString(q.getString(2)),q.getString(3),q.getInt(4),q.getBytes(5),
                q.getDouble(6),q.getDouble(7),q.getDouble(8),q.getFloat(9),q.getFloat(10),q.getString(11));
    }
    static Row pending(Connection db,String owner,UUID uuid) throws SQLException {
        try(var s=db.prepareStatement("SELECT "+COLUMNS+" FROM mob_replay WHERE id=? AND uuid=? AND state IN (1,3)")){
            s.setString(1,owner);s.setString(2,uuid.toString());try(var q=s.executeQuery()){return read(q);}
        }
    }
    static List<String> pendingInfo(Connection db,String owner,int page) throws SQLException {
        List<String> lines=new ArrayList<>();
        try(var s=db.prepareStatement("SELECT uuid,state,px,py,pz FROM mob_replay WHERE id=? AND state IN (1,3) ORDER BY uuid LIMIT 16 OFFSET ?")){
            s.setString(1,owner);s.setLong(2,(long)(page-1)*15);
            try(var q=s.executeQuery()){while(q.next()){
                if(lines.size()==15){lines.add("还有记录，查询 info 的下一页。");break;}
                lines.add(q.getString(1)+" · "+(q.getInt(2)==REMOVING?"REMOVING":"SPAWNING")+" · "+q.getInt(3)+" "+q.getInt(4)+" "+q.getInt(5));
            }}
        }
        return lines;
    }
    static Row next(Connection db,String owner,long last,boolean regen) throws SQLException {
        String sql="SELECT "+COLUMNS+" FROM mob_replay WHERE id=? AND rowid>? AND state IN (?,1,3) ORDER BY rowid LIMIT 1";
        try(var s=db.prepareStatement(sql)) {
            s.setString(1,owner);s.setLong(2,last);s.setInt(3,regen?REMOVED:PRESENT);
            try(var q=s.executeQuery()){return read(q);}
        }
    }
    private Entity eligible(World w,String owner,BoundingBox box,Row row) {
        Entity e=w.getEntity(row.uuid());if(e==null || !e.isValid() || e.isDead() || protectedMob(e) ||
            !owner.equals(e.getPersistentDataContainer().get(OWNER,PersistentDataType.STRING))) return null;
        Location l=e.getLocation();
        if(!inside(box,l) || !row.signature().equals(fingerprint(e)))return null;
        return e;
    }
    private static boolean inside(BoundingBox box,Location l) {
        return l.getBlockX()>=box.getMinX() && l.getBlockX()<=box.getMaxX() && l.getBlockY()>=box.getMinY()
            && l.getBlockY()<=box.getMaxY() && l.getBlockZ()>=box.getMinZ() && l.getBlockZ()<=box.getMaxZ();
    }
    Prepared prepareRemoval(World w,String owner,BoundingBox box,Row row) {
        Entity e=eligible(w,owner,box,row);
        if(e==null)return null;
        byte[] bytes=Bukkit.getUnsafe().serializeEntity(e);
        if(bytes.length==0 || bytes.length>1024*1024)return null;
        return new Prepared(row,bytes,e.getLocation(),UUID.randomUUID().toString());
    }
    static void reserveRemoval(Connection db,Prepared p) throws SQLException {
        try(var s=db.prepareStatement("UPDATE mob_replay SET state=1,payload=?,px=?,py=?,pz=?,yaw=?,pitch=?,operation=? WHERE rowid=? AND state=0")) {
            Location l=p.at();s.setBytes(1,p.bytes());s.setDouble(2,l.getX());s.setDouble(3,l.getY());s.setDouble(4,l.getZ());
            s.setFloat(5,l.getYaw());s.setFloat(6,l.getPitch());s.setString(7,p.token());s.setLong(8,p.row().key());
            if(s.executeUpdate()!=1)throw new SQLException("实体移除状态已变化");
        }
    }
    boolean remove(World w,String owner,BoundingBox box,Prepared p) {
        Entity e=eligible(w,owner,box,p.row()); if(e==null || e.getLocation().distanceSquared(p.at())>1)return false;
        if(e.getLocation().getBlockX()>>4 != p.at().getBlockX()>>4 || e.getLocation().getBlockZ()>>4 != p.at().getBlockZ()>>4)return false;
        e.remove();
        if(e.isValid() && !e.isDead())return false;
        receipt(p.at(),p.row().uuid(),"removed/"+p.token());return true;
    }
    private static NamespacedKey receiptKey(UUID uuid){return new NamespacedKey("worldcontrol","journal_receipt/"+uuid);}
    private static void receipt(Location at,UUID uuid,String value) {
        at.getChunk().getPersistentDataContainer().set(receiptKey(uuid),PersistentDataType.STRING,value);
    }
    int reconcile(World w,String owner,BoundingBox box,Row row) {
        int live=existing(w,owner,row);
        if(live==1)return PRESENT;
        if(live!=0 || row.operation()==null || !available(w,box,row))return -1;
        var pdc=new Location(w,row.x(),row.y(),row.z()).getChunk().getPersistentDataContainer();
        String receipt=pdc.get(receiptKey(row.uuid()),PersistentDataType.STRING);
        if(row.state()==REMOVING && ("removed/"+row.operation()).equals(receipt))return REMOVED;
        if(row.state()==SPAWNING && ("spawned/"+row.operation()).equals(receipt))return PRESENT;
        return -1;
    }
    static String reserveSpawn(Connection db,Row row) throws SQLException {
        String token=UUID.randomUUID().toString();
        try(var s=db.prepareStatement("UPDATE mob_replay SET state=3,operation=? WHERE rowid=? AND state=2")) {
            s.setString(1,token);s.setLong(2,row.key());if(s.executeUpdate()!=1)throw new SQLException("实体再生状态已变化");
        }
        return token;
    }
    static void state(Connection db,long key,int from,int to) throws SQLException {
        try(var s=db.prepareStatement("UPDATE mob_replay SET state=? WHERE rowid=? AND state=?")) {
            s.setInt(1,to);s.setLong(2,key);s.setInt(3,from);
            if(s.executeUpdate()!=1)throw new SQLException("实体回放状态已变化");
        }
    }
    // If a server stops between reserving and spawning, never assume an absent UUID is safe to spawn again.
    int existing(World w,String owner,Row row) {
        Entity e=Bukkit.getEntity(row.uuid());
        if(e==null)return 0;
        return e.getWorld()==w && owner.equals(e.getPersistentDataContainer().get(OWNER,PersistentDataType.STRING)) ? 1 : -1;
    }
    boolean available(World w,BoundingBox box,Row row) {
        Location l=new Location(w,row.x(),row.y(),row.z());
        return inside(box,l) && l.isChunkLoaded() && l.getChunk().isEntitiesLoaded();
    }
    boolean regen(World w,String owner,BoundingBox box,Row row,String token) {
        if(existing(w,owner,row)!=0 || row.payload()==null || !available(w,box,row))return false;
        Entity entity=Bukkit.getUnsafe().deserializeEntity(row.payload(),w,true,false);
        if(!entity.getUniqueId().equals(row.uuid()) || !owner.equals(entity.getPersistentDataContainer().get(OWNER,PersistentDataType.STRING)))return false;
        Location at=new Location(w,row.x(),row.y(),row.z(),row.yaw(),row.pitch());
        if(!entity.spawnAt(at,CreatureSpawnEvent.SpawnReason.CUSTOM) || !entity.isValid())return false;
        receipt(at,row.uuid(),"spawned/"+token);return true;
    }
}
