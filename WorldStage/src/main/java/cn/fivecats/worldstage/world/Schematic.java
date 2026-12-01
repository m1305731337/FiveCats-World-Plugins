package cn.fivecats.worldstage.world;

import org.bukkit.Location;
import java.io.*;
import java.lang.reflect.*;
import java.util.*;

/** WorldEdit is optional. Preserve block entities via its Clipboard/PasteBuilder. */
final class Schematic {
    final int width,height,length;
    private final List<Object> clips=new ArrayList<>();
    private static Class<?> type(String simple)throws ClassNotFoundException{return Class.forName("com.sk89q.worldedit."+simple);}
    Schematic(File file,boolean rotate)throws Exception{
        var format=type("extent.clipboard.io.ClipboardFormats").getMethod("findByFile",File.class).invoke(null,file);
        if(format==null)throw new IOException("WorldEdit 无法识别 "+file.getName());
        var fmt=type("extent.clipboard.io.ClipboardFormat");var cl=type("extent.clipboard.Clipboard");
        Object clipboard;try(var in=new FileInputStream(file);
            var reader=(AutoCloseable)fmt.getMethod("getReader",InputStream.class).invoke(format,in)){
            clipboard=type("extent.clipboard.io.ClipboardReader").getMethod("read").invoke(reader);
        }
        var vec=type("math.BlockVector3");Object size=cl.getMethod("getDimensions").invoke(clipboard);
        width=(int)vec.getMethod("x").invoke(size);height=(int)vec.getMethod("y").invoke(size);length=(int)vec.getMethod("z").invoke(size);
        if(width>16||length>16||height>32||Math.min(Math.min(width,length),height)<1)throw new IOException("遗迹模板最大 16×32×16");
        var count=rotate?(width==length?4:2):1;
        for(int i=0;i<count;i++){
            Object clip=clipboard;
            if(i>0){
                var affine=type("math.transform.AffineTransform");
                Object tr=affine.getMethod("rotateY",double.class).invoke(affine.getConstructor().newInstance(),360d*i/count);
                clip=cl.getMethod("transform",type("math.transform.Transform")).invoke(clipboard,tr);
            }
            Object region=cl.getMethod("getRegion").invoke(clip);
            Object min=type("regions.Region").getMethod("getMinimumPoint").invoke(region);
            cl.getMethod("setOrigin",vec).invoke(clip,min);clips.add(clip);
        }
    }
    void place(Location loc){
        try{
            var core=type("WorldEdit");Object we=core.getMethod("getInstance").invoke(null);
            Object world=type("bukkit.BukkitAdapter").getMethod("adapt",org.bukkit.World.class).invoke(null,loc.getWorld());
            try(var session=(AutoCloseable)core.getMethod("newEditSession",type("world.World")).invoke(we,world)){
                var holder=type("session.ClipboardHolder");
                Object h=holder.getConstructor(type("extent.clipboard.Clipboard")).newInstance(clips.get(java.util.concurrent.ThreadLocalRandom.current().nextInt(clips.size())));
                Object paste=holder.getMethod("createPaste",type("extent.Extent")).invoke(h,session);
                var pb=type("session.PasteBuilder");var vec=type("math.BlockVector3");
                Object at=vec.getMethod("at",int.class,int.class,int.class).invoke(null,loc.getBlockX(),loc.getBlockY(),loc.getBlockZ());
                pb.getMethod("to",vec).invoke(paste,at);pb.getMethod("ignoreAirBlocks",boolean.class).invoke(paste,true);
                pb.getMethod("copyEntities",boolean.class).invoke(paste,false);pb.getMethod("copyBiomes",boolean.class).invoke(paste,false);
                Object op=pb.getMethod("build").invoke(paste);
                type("function.operation.Operations").getMethod("complete",type("function.operation.Operation")).invoke(null,op);
            }
        }catch(Exception failure){throw new IllegalStateException("WorldEdit 结构粘贴失败 "+failure,failure);}
    }
}
