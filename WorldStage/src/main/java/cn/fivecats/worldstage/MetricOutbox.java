package cn.fivecats.worldstage;

import java.io.*;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/** Local durable delivery batches. The SQL receipt and every increment commit together. */
final class MetricOutbox {
    record Event(CoreState scope,long entry,String epoch,String condition,UUID player,String name){}
    private final WorldStagePlugin host;
    private final Path folder;
    private final ExecutorService io=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"WorldStage-progress-journal");t.setDaemon(true);return t;});
    private final Set<Path> delivering=ConcurrentHashMap.newKeySet();
    private volatile boolean searching;
    MetricOutbox(WorldStagePlugin host)throws IOException{
        this.host=host;folder=host.getDataFolder().toPath().resolve("pending-progress");Files.createDirectories(folder);
    }
    static void schema(Connection c)throws SQLException{
        try(var s=c.createStatement()){s.executeUpdate("CREATE TABLE IF NOT EXISTS ws_metric_receipts (receipt VARCHAR(40) PRIMARY KEY, written BIGINT NOT NULL)");}
    }
    void offer(Map<Event,Double> batch){
        Path file=folder.resolve(UUID.randomUUID()+".batch");
        var durable=CompletableFuture.runAsync(()->{
            try {
                Path part=folder.resolve(file.getFileName()+".part");
                try(var f=new FileOutputStream(part.toFile());var o=new DataOutputStream(new BufferedOutputStream(f))){
                    o.writeInt(batch.size());
                    for(var e:batch.entrySet()){
                        Event event=e.getKey();CoreState s=event.scope();
                        o.writeLong(s.season());o.writeInt(s.stage());o.writeLong(event.entry());o.writeUTF(event.epoch());o.writeUTF(event.condition());
                        o.writeUTF(event.player()==null?"":event.player().toString());o.writeUTF(event.name());o.writeDouble(e.getValue());
                    }
                    o.flush();f.getChannel().force(true);
                }
                Files.move(part,file,StandardCopyOption.ATOMIC_MOVE);
            }catch(IOException ex){throw new UncheckedIOException(ex);}
        },io);
        deliver(file,durable);
    }
    void retry(){
        if(searching)return;searching=true;
        io.execute(()->{
            try(var paths=Files.list(folder)){
                paths.filter(p->p.getFileName().toString().endsWith(".batch")).filter(p->!delivering.contains(p)).limit(50)
                    .forEach(p->deliver(p,CompletableFuture.completedFuture(null)));
            }catch(IOException ex){host.error(ex);}finally{searching=false;}
        });
    }
    private void deliver(Path file,CompletableFuture<Void> durable){
        if(!delivering.add(file))return;
        // Queue the SQL job immediately, preserving ordering with subsequent stage transitions.
        host.database().submit(c->{
            durable.join();String id=file.getFileName().toString().replace(".batch","");
            try(var s=c.prepareStatement("SELECT 1 FROM ws_metric_receipts WHERE receipt=?")){
                s.setString(1,id);try(var r=s.executeQuery()){if(r.next())return true;}
            }
            String epoch=Extras.epoch(c);
            try(var in=new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))){
                int count=in.readInt();for(int i=0;i<count;i++){
                    long season=in.readLong();int stage=in.readInt();long entry=in.readLong();String originalEpoch=in.readUTF();
                    String key=in.readUTF(),user=in.readUTF(),name=in.readUTF();double value=in.readDouble();
                    if(epoch.equals(originalEpoch)) host.store().deliverMetric(c,season,entry,stage,key,value,user.isEmpty()?null:UUID.fromString(user),name);
                }
            }
            try(var s=c.prepareStatement("INSERT INTO ws_metric_receipts VALUES(?,?)")){
                s.setString(1,id);s.setLong(2,System.currentTimeMillis());s.executeUpdate();
            }return true;
        }).whenComplete((ok,err)->{
            try{if(err==null)Files.deleteIfExists(file);else host.error(err);}
            catch(IOException e){host.error(e);}
            finally{delivering.remove(file);}
        });
    }
    void finish(){io.shutdown();try{if(!io.awaitTermination(30,TimeUnit.SECONDS))host.getLogger().warning("本地进度写入仍在结束");}catch(InterruptedException e){Thread.currentThread().interrupt();}}
}
