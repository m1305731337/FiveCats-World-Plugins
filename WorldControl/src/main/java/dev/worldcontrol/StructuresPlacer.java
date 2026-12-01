package dev.worldcontrol;

import java.lang.reflect.*;
import java.util.*;
import java.util.function.Predicate;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.event.world.AsyncStructureGenerateEvent;
import org.bukkit.generator.structure.Structure;
import org.bukkit.util.BoundingBox;

/** Main-thread /place queue. Build a vanilla StructureStart once and validate its actual footprint before placement. */
final class StructuresPlacer {
    private record Request(CommandSender sender,UUID world,Structure type,int x,int y,int z) {}
    private final ArrayDeque<Request> queue=new ArrayDeque<>();
    private final WorldControl plugin;
    private final Structures owner;
    private boolean scheduled;
    private Access access;
    StructuresPlacer(WorldControl p,Structures s){plugin=p;owner=s;}
    void stop(){queue.clear();}
    void enqueue(CommandSender sender,String[] args) {
        if(args.length!=7){sender.sendMessage("/wc structure place <世界> <结构ID> <x> <y> <z>");return;}
        World w=Bukkit.getWorld(args[2]);
        if(w==null){sender.sendMessage("§c世界未加载。");return;}
        try {
            Structure t=Registry.STRUCTURE.get(Structures.key(args[3]));
            int x=Integer.parseInt(args[4]),y=Integer.parseInt(args[5]),z=Integer.parseInt(args[6]);
            if(t==null || x < -29999984 || x>29999984 || z < -29999984 || z>29999984 || y<w.getMinHeight() || y>=w.getMaxHeight())
                throw new IllegalArgumentException("结构 ID 或坐标无效");
            if(!w.isChunkLoaded(x>>4,z>>4)) throw new IllegalArgumentException("目标区块未加载");
            queue.addLast(new Request(sender,w.getUID(),t,x,y,z));
            sender.sendMessage("§7已排入结构放置队列，第 "+queue.size()+" 个。");schedule();
        } catch(IllegalArgumentException ex){sender.sendMessage("§c"+ex.getMessage());}
    }
    private void schedule(){if(!scheduled){scheduled=true;Bukkit.getScheduler().runTask(plugin,this::run);}}
    private void run() {
        scheduled=false;
        int considered=queue.size(),used=0;long deadline=System.nanoTime()+2_000_000L;
        Map<String,Integer> counts=new HashMap<>(),caps=new HashMap<>();
        while(considered-->0 && used<4 && !queue.isEmpty()) {
            Request r=queue.removeFirst(); World w=Bukkit.getWorld(r.world());
            String key=r.world()+"/"+Registry.STRUCTURE.getKeyOrThrow(r.type());
            if(counts.getOrDefault(key,0)>=caps.getOrDefault(key,16)){
                queue.addLast(r);if(System.nanoTime()>=deadline)break;continue;
            }
            try {
                if(!r.sender().hasPermission("worldcontrol.admin") || (r.sender() instanceof org.bukkit.entity.Player p && !p.isOnline()))
                    throw new IllegalArgumentException("请求的管理员已离线或权限发生变化");
                if(w==null || !w.isChunkLoaded(r.x()>>4,r.z()>>4)) throw new IllegalArgumentException("目标区块未加载");
                if(access==null) access=new Access();
                Plan plan=access.plan(w,r.type(),r.x()>>4,r.z()>>4);
                int cap=owner.allowance(w,r.type(),r.x()>>4,r.z()>>4,plan.box());
                if(cap==0) throw new IllegalArgumentException("生成规则或保护区域禁止在这里放置结构");
                caps.merge(key,cap,Math::min);
                if(counts.getOrDefault(key,0)>=cap) {queue.addLast(r);if(System.nanoTime()>=deadline)break;continue;}
                plan.requireLoaded(w);
                access.place(plan,w);
                counts.merge(key,1,Integer::sum);used++;
                r.sender().sendMessage("§a已放置 "+Registry.STRUCTURE.getKeyOrThrow(r.type())+" 起点区块 "+(r.x()>>4)+","+(r.z()>>4));
            } catch(IllegalArgumentException ex) {r.sender().sendMessage("§c"+ex.getMessage());}
            catch(ReflectiveOperationException | LinkageError ex) {
                plugin.getLogger().warning("结构放置接口："+ex);
                r.sender().sendMessage("§c核心未能完成结构放置，请检查日志。");
            }
            if(System.nanoTime()>=deadline) break;
        }
        if(!queue.isEmpty()) schedule();
    }
    private record Plan(Object level,Object generator,Object start,BoundingBox box) {
        void requireLoaded(World w) {
            for(int i=(int)box.getMinX()>>4;i<=((int)box.getMaxX()>>4);i++)
                for(int j=(int)box.getMinZ()>>4;j<=((int)box.getMaxZ()>>4);j++)
                    if(!w.isChunkLoaded(i,j)) throw new IllegalArgumentException("边界覆盖的区块 "+i+","+j+" 尚未加载");
        }
    }
    /** Kept here so other modules can target the public Paper API exclusively. */
    private static final class Access {
        final Method handle,holder,toNative,source,generator,biome,randomState,dimension,registry,templates,generate,
                valid,bounds,manager,random,place;
        final Method[] coordinates;
        final Constructor<?> pos,box;
        final Field cause;
        Access() throws ReflectiveOperationException {
            var world=cl("net.minecraft.server.level.ServerLevel");
            var craft=cl("org.bukkit.craftbukkit.generator.structure.CraftStructure");
            var cache=cl("net.minecraft.server.level.ServerChunkCache");
            var cg=cl("net.minecraft.world.level.chunk.ChunkGenerator");
            var start=cl("net.minecraft.world.level.levelgen.structure.StructureStart");
            var boundsClass=cl("net.minecraft.world.level.levelgen.structure.BoundingBox");
            var chunkPos=cl("net.minecraft.world.level.ChunkPos");
            handle=cl("org.bukkit.craftbukkit.CraftWorld").getMethod("getHandle");
            holder=craft.getMethod("bukkitToMinecraftHolder",Structure.class);toNative=craft.getMethod("bukkitToMinecraft",Structure.class);
            source=world.getMethod("getChunkSource");generator=cache.getMethod("getGenerator");randomState=cache.getMethod("randomState");
            biome=cg.getMethod("getBiomeSource");dimension=world.getMethod("dimension");registry=world.getMethod("registryAccess");
            templates=world.getMethod("getStructureManager");manager=world.getMethod("structureManager");random=world.getMethod("getRandom");
            generate=cl("net.minecraft.world.level.levelgen.structure.Structure").getMethod("generate",cl("net.minecraft.core.Holder"),
                cl("net.minecraft.resources.ResourceKey"),cl("net.minecraft.core.RegistryAccess"),cg,cl("net.minecraft.world.level.biome.BiomeSource"),
                cl("net.minecraft.world.level.levelgen.RandomState"),cl("net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager"),
                long.class,chunkPos,int.class,cl("net.minecraft.world.level.LevelHeightAccessor"),Predicate.class);
            valid=start.getMethod("isValid");bounds=start.getMethod("getBoundingBox");cause=start.getField("generationEventCause");
            coordinates=new Method[6];int n=0;
            for(String name:List.of("minX","minY","minZ","maxX","maxY","maxZ"))coordinates[n++]=boundsClass.getMethod(name);
            pos=chunkPos.getConstructor(int.class,int.class);
            box=boundsClass.getConstructor(int.class,int.class,int.class,int.class,int.class,int.class);
            place=start.getMethod("placeInChunk",cl("net.minecraft.world.level.WorldGenLevel"),cl("net.minecraft.world.level.StructureManager"),
                cg,cl("net.minecraft.util.RandomSource"),boundsClass,chunkPos);
        }
        static Class<?> cl(String name) throws ClassNotFoundException {return Class.forName(name);}
        Plan plan(World w,Structure t,int cx,int cz) throws ReflectiveOperationException {
            Object level=handle.invoke(w),cache=source.invoke(level),gen=generator.invoke(cache);
            Object start=generate.invoke(toNative.invoke(null,t),holder.invoke(null,t),dimension.invoke(level),registry.invoke(level),
                gen,biome.invoke(gen),randomState.invoke(cache),templates.invoke(level),w.getSeed(),pos.newInstance(cx,cz),0,level,(Predicate<Object>)any->true);
            if(!((Boolean)valid.invoke(start))) throw new IllegalArgumentException("这个地点无法构建该结构");
            Object bb=bounds.invoke(start);int[] v=new int[6];
            for(int i=0;i<v.length;i++) v[i]=(Integer)coordinates[i].invoke(bb);
            return new Plan(level,gen,start,new BoundingBox(v[0],v[1],v[2],v[3],v[4],v[5]));
        }
        void place(Plan p,World w) throws ReflectiveOperationException {
            cause.set(p.start(),AsyncStructureGenerateEvent.Cause.COMMAND);
            Object structures=manager.invoke(p.level()),rng=random.invoke(p.level());
            for(int i=(int)p.box().getMinX()>>4;i<=((int)p.box().getMaxX()>>4);i++) {
                for(int j=(int)p.box().getMinZ()>>4;j<=((int)p.box().getMaxZ()>>4);j++) {
                    Object slice=box.newInstance(i*16,w.getMinHeight(),j*16,i*16+15,w.getMaxHeight(),j*16+15);
                    place.invoke(p.start(),p.level(),structures,p.generator(),rng,slice,pos.newInstance(i,j));
                }
            }
        }
    }
}
