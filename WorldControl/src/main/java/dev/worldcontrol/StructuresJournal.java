package dev.worldcontrol;

import java.io.File;
import java.lang.reflect.Method;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.*;
import org.bukkit.block.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.*;
import org.bukkit.event.player.*;
import org.bukkit.event.world.*;
import org.bukkit.util.BoundingBox;

/** Write-ahead structure observations. Live world reads and mutations are confined to server tasks. */
final class StructuresJournal implements Listener {
    record Key(UUID world,String type,int cx,int cz) {
        String id() { return world+"/"+type+"/"+cx+"/"+cz; }
    }
    record Bucket(UUID world,long chunk) {}
    record Meta(Key key,BoundingBox box,int rate) {}
    record Pos(int x,int y,int z) {}
    record Image(String data,String nbt) {}
    record Change(String id,Pos p,Image before,Image after) {}
    record Mark(String id,Pos p) {}
    record Mob(String id,UUID entity,String type,Pos p,String signature) {}
    private final StructuresEntityReplay entities=new StructuresEntityReplay();
    record Row(long n,Pos pos,Image before,Image after) {}
    private final WorldControl plugin;
    private final ConcurrentMap<Key,Meta> metadata=new ConcurrentHashMap<>();
    private final ConcurrentMap<Bucket,CopyOnWriteArrayList<Meta>> spatial=new ConcurrentHashMap<>();
    private final Set<UUID> activeWorlds=ConcurrentHashMap.newKeySet();
    private final ConcurrentLinkedQueue<Object> pending=new ConcurrentLinkedQueue<>();
    private final Set<Key> running=new HashSet<>();
    private final Map<String,Set<Pos>> touchedDuringReplay=new HashMap<>();
    private record Frame(Replay job,List<Row> page) {}
    private final ArrayDeque<Frame> ready=new ArrayDeque<>();
    private boolean scheduled;
    private void enqueue(Replay job,List<Row> page) {
        ready.addLast(new Frame(job,page));
        if(!scheduled) {
            scheduled=true;
            Bukkit.getScheduler().runTask(plugin,this::runReady);
        }
    }
    private void runReady() {
        scheduled=false;
        if(ready.isEmpty() || stopped) return;
        // Whole-server budget, shared between all worlds and all administrative replay jobs.
        int allowed=16;
        for(Frame frame:ready) allowed=Math.min(allowed,frame.job().meta.rate());
        long deadline=System.nanoTime()+2_000_000L;
        for(int i=0;i<allowed && !ready.isEmpty();i++) {
            Frame f=ready.removeFirst(); f.job().apply(f.page());
            if(System.nanoTime()>=deadline) break;
        }
        if(!ready.isEmpty()) {scheduled=true;Bukkit.getScheduler().runTask(plugin,this::runReady);}
    }
    private void finish(Key key) {running.remove(key);touchedDuringReplay.remove(key.id());}
    private final ExecutorService io=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"WorldControl-structure-journal");t.setDaemon(false);return t;});
    private final java.util.concurrent.atomic.AtomicInteger backlog=new java.util.concurrent.atomic.AtomicInteger();
    private final CountDownLatch closed=new CountDownLatch(1);
    private Thread shutdownHook;
    private final AtomicBoolean queued=new AtomicBoolean();
    private volatile boolean stopped;
    private volatile Throwable failure;
    private Connection db;
    private Method readNbt,parseNbt,applyNbt,removeTag;
    private final JournalLease lease;
    private final AtomicBoolean opening=new AtomicBoolean();
    private volatile boolean writable;
    StructuresJournal(WorldControl plugin) {
        this.plugin=plugin;
        lease=new JournalLease(plugin.getDataFolder().toPath().resolve("structures.writer.lock"));
    }
    private void openStorage() {
        try {
            if (!lease.acquire()) return;
            if (new File(plugin.getDataFolder(),"structures.sqlite").isFile()) {connect();loadMetadata();}
            writable=true;
        } catch(Exception ex) {fail(ex);}
    }
    private void maintenance() {
        if (stopped || failure!=null) return;
        if (writable) {flushSoon();return;}
        if (opening.compareAndSet(false,true)) {
            try {io.execute(()->{try {if(!stopped) openStorage();} finally {opening.set(false);}});}
            catch(RejectedExecutionException closedExecutor) {opening.set(false);}
        }
    }
    void start() {
        Bukkit.getPluginManager().registerEvents(entities,plugin);
        try {
            openStorage();
            if (!writable && failure==null) plugin.getLogger().warning("上一个结构写入器仍在提交，记录将在取得独占锁后自动恢复。");
            Class<?> cb=Class.forName("org.bukkit.craftbukkit.block.CraftBlockEntityState");
            Class<?> tag=Class.forName("net.minecraft.nbt.CompoundTag");
            readNbt=cb.getMethod("getSnapshotNBT"); applyNbt=cb.getMethod("loadData",tag);
            parseNbt=Class.forName("net.minecraft.nbt.TagParser").getMethod("parseCompoundFully",String.class);
            removeTag=tag.getMethod("remove",String.class);
        } catch (ReflectiveOperationException ex) {
            plugin.getLogger().warning("当前核心缺少方块实体快照接口；回放时保留相关方块。");
        }
        shutdownHook=new Thread(()->{
            try {closeWriter();closed.await();}catch(InterruptedException ex){Thread.currentThread().interrupt();}
        },"WorldControl-structure-durability");
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        Bukkit.getScheduler().runTaskTimerAsynchronously(plugin,this::maintenance,20L,20L);
    }
    private void connect() throws SQLException {
        if (!lease.held()) throw new SQLException("结构数据库需要独占写入租约");
        if (db!=null) return;
        try {Class.forName("org.sqlite.JDBC");} catch(ClassNotFoundException ex) {throw new SQLException("Paper SQLite driver unavailable",ex);}
        db=DriverManager.getConnection("jdbc:sqlite:"+new File(plugin.getDataFolder(),"structures.sqlite").getAbsolutePath());
        try (Statement s=db.createStatement()) {
            s.execute("PRAGMA busy_timeout=5000");s.execute("PRAGMA journal_mode=WAL");s.execute("PRAGMA synchronous=NORMAL");
            s.execute("CREATE TABLE IF NOT EXISTS starts (id TEXT PRIMARY KEY, world TEXT,type TEXT,cx INTEGER,cz INTEGER,x0 REAL,y0 REAL,z0 REAL,x1 REAL,y1 REAL,z1 REAL,rate INTEGER)");
            s.execute("CREATE TABLE IF NOT EXISTS blocks (id TEXT,x INTEGER,y INTEGER,z INTEGER,b TEXT,bn TEXT,a TEXT,an TEXT,dirty INTEGER DEFAULT 0,removed INTEGER DEFAULT 0,PRIMARY KEY(id,x,y,z))");
            s.execute("CREATE TABLE IF NOT EXISTS mobs (id TEXT,uuid TEXT,type TEXT,x INTEGER,y INTEGER,z INTEGER,PRIMARY KEY(id,uuid))");
            StructuresEntityReplay.schema(s);
            s.execute("CREATE TABLE IF NOT EXISTS touched (id TEXT,x INTEGER,y INTEGER,z INTEGER,PRIMARY KEY(id,x,y,z))");
        }
    }
    private void loadMetadata() throws SQLException {
        try (Statement s=db.createStatement();ResultSet r=s.executeQuery("SELECT world,type,cx,cz,x0,y0,z0,x1,y1,z1,rate FROM starts")) {
            while(r.next()) add(new Meta(new Key(UUID.fromString(r.getString(1)),r.getString(2),r.getInt(3),r.getInt(4)),
                new BoundingBox(r.getDouble(5),r.getDouble(6),r.getDouble(7),r.getDouble(8),r.getDouble(9),r.getDouble(10)),r.getInt(11)));
        }
    }
    private boolean add(Meta m) {
        if(metadata.putIfAbsent(m.key(),m)!=null) return false;
        activeWorlds.add(m.key().world());
        BoundingBox b=m.box();
        for (int x=((int)Math.floor(b.getMinX())>>4);x<=((int)Math.floor(b.getMaxX())>>4);x++)
            for (int z=((int)Math.floor(b.getMinZ())>>4);z<=((int)Math.floor(b.getMaxZ())>>4);z++)
                spatial.computeIfAbsent(new Bucket(m.key().world(),Chunk.getChunkKey(x,z)),ignore->new CopyOnWriteArrayList<>()).add(m);
        return true;
    }
    void begin(World w,String type,int cx,int cz,BoundingBox b,int rate) {
        if (stopped || !writable || failure!=null) return;
        Meta m=new Meta(new Key(w.getUID(),type,cx,cz),b.clone(),rate);
        if (add(m)) enqueueWrite(m);
    }
    private List<Meta> near(UUID world,int x,int z) {
        if (!activeWorlds.contains(world)) return List.of();
        return spatial.getOrDefault(new Bucket(world,Chunk.getChunkKey(x>>4,z>>4)),EMPTY);
    }
    private static final CopyOnWriteArrayList<Meta> EMPTY=new CopyOnWriteArrayList<>();
    private static boolean contains(BoundingBox b,int x,int y,int z) {
        return x>=b.getMinX() && x<=b.getMaxX() && y>=b.getMinY() && y<=b.getMaxY() && z>=b.getMinZ() && z<=b.getMaxZ();
    }
    private String owner(UUID w,String type,int x,int y,int z) {
        String id=null;
        for(Meta m:near(w,x,z)) if(m.key().type().equals(type) && contains(m.box(),x,y,z)) {
            if(id!=null) return null; // An overlapping pair of starts cannot be safely attributed.
            id=m.key().id();
        }
        return id;
    }
    private Image snapshot(BlockState state) {
        String nbt=null;
        if (state instanceof TileState) try {
            if (readNbt==null) return new Image(state.getBlockData().getAsString(),"?");
            Object tag=readNbt.invoke(state);
            removeTag.invoke(tag,"x");removeTag.invoke(tag,"y");removeTag.invoke(tag,"z");
            nbt=tag.toString();
        } catch (ReflectiveOperationException ex) {nbt="?";}
        return new Image(state.getBlockData().getAsString(),nbt);
    }
    void block(UUID w,String type,int x,int y,int z,BlockState before,BlockState after) {
        if (stopped || !writable || failure!=null) return;
        String id=owner(w,type,x,y,z);
        if(id==null) return;
        Image a=snapshot(before),b=snapshot(after);
        if(!a.equals(b)) enqueueWrite(new Change(id,new Pos(x,y,z),a,b));
    }
    void entity(UUID w,String type,int x,int y,int z,Entity entity) {
        if (stopped || !writable || failure!=null) return;
        String id=owner(w,type,x,y,z);
        if(id!=null) enqueueWrite(new Mob(id,entity.getUniqueId(),entity.getType().getKey().toString(),new Pos(x,y,z),entities.capture(id,entity)));
    }
    private void touched(Block block) {
        if(stopped || failure!=null) return;
        int x=block.getX(),y=block.getY(),z=block.getZ();
        for(Meta m:near(block.getWorld().getUID(),x,z)) if(contains(m.box(),x,y,z)) {
            String id=m.key().id();
            Pos pos=new Pos(x,y,z);
            Set<Pos> active=touchedDuringReplay.get(id);
            if(active!=null) active.add(pos);
            enqueueWrite(new Mark(id,pos));
        }
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void place(BlockPlaceEvent e) {
        if(e instanceof BlockMultiPlaceEvent multi) for(BlockState b:multi.getReplacedBlockStates()) touched(b.getBlock());
        else touched(e.getBlockPlaced());
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void broken(BlockBreakEvent e) {touched(e.getBlock());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void bucket(PlayerBucketEmptyEvent e) {touched(e.getBlock());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void fill(PlayerBucketFillEvent e) {touched(e.getBlock());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void sign(SignChangeEvent e) {touched(e.getBlock());}
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void push(BlockPistonExtendEvent e) {
        if(!activeWorlds.contains(e.getBlock().getWorld().getUID())) return;
        for(Block b:e.getBlocks()) {touched(b);touched(b.getRelative(e.getDirection()));}
    }
    @EventHandler(priority=EventPriority.MONITOR,ignoreCancelled=true) public void pull(BlockPistonRetractEvent e) {
        if(!activeWorlds.contains(e.getBlock().getWorld().getUID())) return;
        for(Block b:e.getBlocks()) {touched(b);touched(b.getRelative(e.getDirection()));}
    }
    private void fail(Throwable ex) {
        if(failure==null) plugin.getLogger().severe("结构记录已暂停："+ex);
        failure=ex;
    }
    private synchronized void enqueueWrite(Object op) {
        if(stopped || failure!=null) return;
        pending.add(op);
        if(backlog.incrementAndGet()>=4096) flushSoon();
    }
    private void flushSoon() {
        if (stopped || !writable || failure!=null || pending.isEmpty() || !queued.compareAndSet(false,true)) return;
        try {io.execute(()->{try {flush(16384);} catch(Exception ex) {fail(ex);} finally {
            queued.set(false);if(backlog.get()>4096) flushSoon();
        }});}
        catch(RejectedExecutionException ex){queued.set(false);}
    }
    private void flush(int limit) throws SQLException {
        if(pending.isEmpty()) return;
        connect(); db.setAutoCommit(false);
        try(var start=db.prepareStatement("INSERT OR IGNORE INTO starts VALUES(?,?,?,?,?,?,?,?,?,?,?,?)");
            var block=db.prepareStatement("INSERT INTO blocks(id,x,y,z,b,bn,a,an) VALUES(?,?,?,?,?,?,?,?) ON CONFLICT(id,x,y,z) DO UPDATE SET a=excluded.a,an=excluded.an");
            var mark=db.prepareStatement("INSERT OR IGNORE INTO touched VALUES(?,?,?,?)");
            var mob=db.prepareStatement("INSERT OR IGNORE INTO mobs VALUES(?,?,?,?,?,?)");
            var replay=db.prepareStatement("INSERT OR IGNORE INTO mob_replay(id,uuid,signature) VALUES(?,?,?)")) {
            for(int i=0;i<limit;i++) {
                Object o=pending.poll();
                if(o==null) break;
                backlog.decrementAndGet();
                if (o instanceof Meta m) {
                    Key k=m.key();BoundingBox b=m.box(); bind(start,k.id(),k.world().toString(),k.type(),k.cx(),k.cz(),
                        b.getMinX(),b.getMinY(),b.getMinZ(),b.getMaxX(),b.getMaxY(),b.getMaxZ(),m.rate()); start.addBatch();
                } else if(o instanceof Change c) {
                    Pos p=c.p();bind(block,c.id(),p.x(),p.y(),p.z(),c.before().data(),c.before().nbt(),c.after().data(),c.after().nbt());block.addBatch();
                } else if(o instanceof Mark m) {
                    bind(mark,m.id(),m.p().x(),m.p().y(),m.p().z());mark.addBatch();
                } else if(o instanceof Mob m) {
                    bind(mob,m.id(),m.entity().toString(),m.type(),m.p().x(),m.p().y(),m.p().z());mob.addBatch();
                    if(m.signature()!=null){bind(replay,m.id(),m.entity().toString(),m.signature());replay.addBatch();}
                }
            }
            start.executeBatch();block.executeBatch();mark.executeBatch();mob.executeBatch();replay.executeBatch();db.commit();
        } catch(SQLException ex) {db.rollback();throw ex;}
        finally {db.setAutoCommit(true);}
    }
    private static void bind(PreparedStatement s,Object... values) throws SQLException {
        for(int i=0;i<values.length;i++) s.setObject(i+1,values[i]);
    }
    private synchronized void closeWriter() {
        if(stopped) return;
        stopped=true;
        io.execute(()->{try {
            if(failure==null) while(!pending.isEmpty()) flush(16384);
            if(db!=null) db.close();
        } catch(Exception ex){fail(ex);} finally {
            try {if(db!=null && !db.isClosed()) db.close();} catch(SQLException ex){fail(ex);}
            try {lease.close();} catch(java.io.IOException ex){fail(ex);}
            writable=false;
            closed.countDown();
            try {Runtime.getRuntime().removeShutdownHook(shutdownHook);}catch(IllegalStateException ignored){}
        }});
        io.shutdown();
    }
    void stop() {
        closeWriter();
        // World threads never wait on a large database drain. The shutdown hook and non-daemon writer
        // complete accepted writes before a normal JVM exit.
        try {closed.await(150,TimeUnit.MILLISECONDS);}catch(InterruptedException ex){Thread.currentThread().interrupt();}
    }
    void command(CommandSender sender,String[] args) {
        if(!writable && failure==null){sender.sendMessage("结构记录正在等待上一写入器关闭，请稍后重试。");return;}
        if(failure!=null){sender.sendMessage("§c结构记录库不可用，请检查控制台。");return;}
        if(args.length<2) {usage(sender);return;}
        if(args[1].equalsIgnoreCase("list")) {
            World w=args.length>2?Bukkit.getWorld(args[2]):sender instanceof Player p?p.getWorld():null;
            if(w==null){usage(sender);return;}
            int limit=0;
            for(Meta m:metadata.values()) if(m.key().world().equals(w.getUID())) {
                if(++limit<=30) sender.sendMessage(m.key().type()+" "+m.key().cx()+" "+m.key().cz()+" "+m.box());
            }
            sender.sendMessage("已记录 "+limit+" 个结构起点，最多显示 30 个。");return;
        }
        boolean info=args[1].equals("info"), resolve=args[1].equals("resolve");
        if(!(info && (args.length==6 || args.length==7) || resolve && args.length==8 ||
                (args[1].equals("remove") || args[1].equals("regen")) && args.length==6)) {usage(sender);return;}
        World w=Bukkit.getWorld(args[2]);
        if(w==null){sender.sendMessage("§c世界未加载。");return;}
        Key k;
        try{k=new Key(w.getUID(),Structures.key(args[3]).toString(),Integer.parseInt(args[4]),Integer.parseInt(args[5]));}
        catch(IllegalArgumentException ex){usage(sender);return;}
        Meta m=metadata.get(k);
        if(m==null){sender.sendMessage("§c此起点没有生成前快照。");return;}
        if(!running.add(k)) {sender.sendMessage("§e此结构已有任务。");return;}
        if(resolve) {resolve(sender,m,args[6],args[7]);return;}
        if(info){
            int page;
            try {page=args.length==7?Integer.parseInt(args[6]):1;if(page<1)throw new NumberFormatException();}
            catch(NumberFormatException ex){finish(k);sender.sendMessage("页码必须为正整数。");return;}
            io.execute(()->{try {flush(Integer.MAX_VALUE);int b=count("blocks",k),n=count("mobs",k),d=count("touched",k);
                var pending=StructuresEntityReplay.pendingInfo(db,k.id(),page);
                sync(()->{finish(k);
                    sender.sendMessage("起点 "+k.cx()+","+k.cz()+"；边界 "+m.box()+"；方块 "+b+"，实体 "+n+"，玩家改动位置 "+d);
                    if(!pending.isEmpty()){sender.sendMessage("待核对的实体，第 "+page+" 页。先在原位置执行 regen 自动核对回执：");pending.forEach(sender::sendMessage);}
                });
            } catch(Exception ex){error(sender,k,ex);}});return;
        }
        touchedDuringReplay.put(k.id(),new HashSet<>());
        new Replay(sender,m,args[1].equals("regen")).next();
    }
    private void resolve(CommandSender sender,Meta m,String input,String decision) {
        Key k=m.key();UUID uuid;
        try {uuid=UUID.fromString(input);if(!Set.of("present","confirm-removed").contains(decision))throw new IllegalArgumentException();}
        catch(IllegalArgumentException ex){finish(k);usage(sender);return;}
        boolean removed=decision.equals("confirm-removed");
        io.execute(()->{try {
            var row=StructuresEntityReplay.pending(db,k.id(),uuid);
            sync(()->{
                World w=Bukkit.getWorld(k.world());
                if(row==null || w==null){finish(k);sender.sendMessage("没有此 UUID 的中断记录，或世界已卸载。");return;}
                if(removed && (entities.existing(w,k.id(),row)!=0 || !entities.available(w,m.box(),row) || row.payload()==null)){
                    finish(k);sender.sendMessage("请加载原实体区块并核查实际去向；已存在的 UUID 不能确认移除。");return;
                }
                io.execute(()->{try {
                    StructuresEntityReplay.state(db,row.key(),row.state(),removed?StructuresEntityReplay.REMOVED:StructuresEntityReplay.PRESENT);
                    sync(()->{finish(k);String message="管理员 "+sender.getName()+" 已将 "+uuid+" 核定为 "+(removed?"REMOVED，可再生":"PRESENT，本次不再生");
                        plugin.getLogger().info(message);sender.sendMessage(message);});
                }catch(Exception ex){error(sender,k,ex);}});
            });
        }catch(Exception ex){error(sender,k,ex);}});
    }
    private int count(String table,Key k) throws SQLException {
        try(var s=db.prepareStatement("SELECT count(*) FROM "+table+" WHERE id=?")) {
            bind(s,k.id());try(var r=s.executeQuery()){return r.next()?r.getInt(1):0;}
        }
    }
    private void usage(CommandSender s) {s.sendMessage("/wc structure list [世界] 或 /wc structure <info|remove|regen> <世界> <结构ID> <起点区块X> <起点区块Z>（info 末尾可加页码）。单条中断记录：/wc structure resolve <世界> <结构ID> <起点区块X> <起点区块Z> <UUID> <present|confirm-removed>");}
    private void sync(Runnable r) {if(!stopped && plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin,r);}
    private void error(CommandSender sender,Key k,Exception ex) {
        plugin.getLogger().warning("结构管理任务失败："+ex);
        sync(()->{finish(k);sender.sendMessage("§c任务停止，请查看日志。");});
    }
    @FunctionalInterface private interface RunnableSql { void run() throws SQLException; }
    private final class Replay {
        private final CommandSender sender;
        private final Meta meta;
        private final boolean regen;
        private long last;
        private int done,skipped,mobsDone,mobsSkipped,unresolved;
        private long mobCursor;
        Replay(CommandSender sender,Meta m,boolean regen){this.sender=sender;this.meta=m;this.regen=regen;}
        void complete() {
            finish(meta.key());
            if(unresolved>0)sender.sendMessage("有 "+unresolved+" 条中断记录待核对，请用 /wc structure info 查看 UUID。");
            sender.sendMessage("结构任务结束。还原/再生 "+done+" 格、"+mobsDone+" 个实体；跳过未加载、玩家改动或状态变化的方块 "+skipped+" 格、实体 "+mobsSkipped+" 个。");
        }
        void write(RunnableSql action) {
            if(stopped)return;
            try { io.execute(()->{try {action.run();}catch(Exception ex){error(sender,meta.key(),ex);}}); }
            catch(RejectedExecutionException ex){if(!stopped)error(sender,meta.key(),ex);}
        }
        void nextEntity() {
            write(()->{
                var row=StructuresEntityReplay.next(db,meta.key().id(),mobCursor,regen);
                sync(()->{
                    if(row==null){complete();return;}
                    mobCursor=row.key();
                    World w=Bukkit.getWorld(meta.key().world());
                    if(w==null){complete();return;}
                    try {
                        processEntity(w,row);
                    } catch(RuntimeException ex){error(sender,meta.key(),ex);}
                });
            });
        }
        void processEntity(World w,StructuresEntityReplay.Row row) {
            if(row.state()==StructuresEntityReplay.REMOVING || row.state()==StructuresEntityReplay.SPAWNING) {
                int confirmed=entities.reconcile(w,meta.key().id(),meta.box(),row);
                if(confirmed<0){unresolved++;skipEntity();return;}
                write(()->{StructuresEntityReplay.state(db,row.key(),row.state(),confirmed);
                    sync(()->{if(w!=Bukkit.getWorld(meta.key().world())){complete();return;}
                        try {processEntity(w,row.stable(confirmed));}catch(RuntimeException ex){error(sender,meta.key(),ex);}
                    });});return;
            }
            if(regen && row.state()==StructuresEntityReplay.REMOVED)restoreEntity(w,row);
            else if(!regen && row.state()==StructuresEntityReplay.PRESENT)removeEntity(w,row);
            else nextEntity();
        }
        void skipEntity(){mobsSkipped++;nextEntity();}
        void recordEntity(long key,int from,int to,boolean changed) {
            write(()->{StructuresEntityReplay.state(db,key,from,to);sync(()->{
                if(changed)mobsDone++;else mobsSkipped++;
                nextEntity();
            });});
        }
        void removeEntity(World w,StructuresEntityReplay.Row row) {
            String owner=meta.key().id();
            var p=entities.prepareRemoval(w,owner,meta.box(),row);
            if(p==null){skipEntity();return;}
            write(()->{
                StructuresEntityReplay.reserveRemoval(db,p);
                sync(()->{
                    try {
                        boolean removed=w==Bukkit.getWorld(meta.key().world()) && entities.remove(w,owner,meta.box(),p);
                        recordEntity(row.key(),StructuresEntityReplay.REMOVING,removed?StructuresEntityReplay.REMOVED:StructuresEntityReplay.PRESENT,removed);
                    } catch(RuntimeException ex){error(sender,meta.key(),ex);}
                });
            });
        }
        void restoreEntity(World w,StructuresEntityReplay.Row row) {
            String owner=meta.key().id();
            int exists=entities.existing(w,owner,row);
            if(exists==1){recordEntity(row.key(),row.state(),StructuresEntityReplay.PRESENT,false);return;}
            if(exists!=0 || row.state()==StructuresEntityReplay.SPAWNING || !entities.available(w,meta.box(),row)){skipEntity();return;}
            write(()->{
                String token=StructuresEntityReplay.reserveSpawn(db,row);
                sync(()->{
                    try {
                        boolean spawned=w==Bukkit.getWorld(meta.key().world()) && entities.regen(w,owner,meta.box(),row,token);
                        recordEntity(row.key(),StructuresEntityReplay.SPAWNING,spawned?StructuresEntityReplay.PRESENT:StructuresEntityReplay.REMOVED,spawned);
                    } catch(RuntimeException ex){error(sender,meta.key(),ex);}
                });
            });
        }
        void next() {
            io.execute(()->{
                try {
                    flush(Integer.MAX_VALUE);connect();
                    List<Row> page=new ArrayList<>(128);
                    try(var s=db.prepareStatement("SELECT rowid,x,y,z,b,bn,a,an FROM blocks b WHERE id=? AND rowid>? AND removed=? AND NOT EXISTS(SELECT 1 FROM touched t WHERE t.id=b.id AND t.x=b.x AND t.y=b.y AND t.z=b.z) ORDER BY rowid LIMIT 128")) {
                        bind(s,meta.key().id(),last,regen?1:0);
                        try(var r=s.executeQuery()){while(r.next()) page.add(new Row(r.getLong(1),new Pos(r.getInt(2),r.getInt(3),r.getInt(4)),
                                new Image(r.getString(5),r.getString(6)),new Image(r.getString(7),r.getString(8))));}
                    }
                    sync(()->enqueue(this,page));
                } catch(Exception ex){error(sender,meta.key(),ex);}
            });
        }
        void apply(List<Row> page) {
            World w=Bukkit.getWorld(meta.key().world());
            if(w==null || page.isEmpty()) {
                if(w!=null) nextEntity(); else complete();
                return;
            }
            List<Long> accepted=new ArrayList<>();
            for(Row r:page) {
                last=r.n();Pos p=r.pos();
                if(touchedDuringReplay.get(meta.key().id()).contains(p) || !w.isChunkLoaded(p.x()>>4,p.z()>>4)) {skipped++;continue;}
                Block b=w.getBlockAt(p.x(),p.y(),p.z());
                Image expected=regen?r.before():r.after(),target=regen?r.after():r.before();
                if("?".equals(expected.nbt()) || "?".equals(target.nbt()) || !snapshot(b.getState()).equals(expected)) {skipped++;continue;}
                try {
                    // Prepare state before writing to the world so tile payload failure cannot leave a partial replacement.
                    BlockState replacement=Bukkit.createBlockData(target.data()).createBlockState().copy(b.getLocation());
                    if(target.nbt()!=null) applyNbt.invoke(replacement,parseNbt.invoke(null,target.nbt()));
                    if(replacement.update(true,false) && snapshot(b.getState()).equals(target)) {accepted.add(last);done++;} else skipped++;
                } catch(ReflectiveOperationException | RuntimeException ex){skipped++;}
            }
            io.execute(()->{try {
                db.setAutoCommit(false);
                try(var s=db.prepareStatement("UPDATE blocks SET removed=? WHERE rowid=?")){
                    for(long row:accepted){bind(s,regen?0:1,row);s.addBatch();} s.executeBatch();db.commit();
                } catch(SQLException ex){db.rollback();throw ex;} finally {db.setAutoCommit(true);}
                if(!stopped) sync(this::next);
            } catch(Exception ex){error(sender,meta.key(),ex);}});
        }
    }
}
