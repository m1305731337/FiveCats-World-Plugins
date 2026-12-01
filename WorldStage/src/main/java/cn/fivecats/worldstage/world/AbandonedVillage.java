package cn.fivecats.worldstage.world;

import org.bukkit.Bukkit;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;

/** A 13x6x8 native template: two damaged houses, a broken lane, and an exposed smithy chest. */
final class AbandonedVillage {
    record Cell(int x,int y,int z){}
    static void install(File folder)throws IOException{
        Path output=folder.toPath().resolve("abandoned_village.nbt");
        if(Files.exists(output))return;
        Files.createDirectories(output.getParent());Map<Cell,String> blocks=new LinkedHashMap<>();
        for(int x=0;x<13;x++)for(int z=0;z<8;z++){
            if(z==6||z==7)blocks.put(new Cell(x,0,z),(x+z)%3==0?"coarse_dirt":"gravel");
        }
        for(int left:new int[]{0,8}){
            for(int dx=0;dx<5;dx++)for(int dz=0;dz<5;dz++){
                int x=left+dx;
                blocks.put(new Cell(x,0,dz),"mossy_cobblestone");
                if(dx==0||dx==4||dz==0||dz==4){
                    if(dz==4&&dx==2)continue;
                    boolean corner=(dx==0||dx==4)&&(dz==0||dz==4);
                    int height=corner?3:1+(x+dz)%2;
                    for(int y=1;y<=height;y++)blocks.put(new Cell(x,y,dz),corner?"oak_log":"oak_planks");
                    if(corner&&dz==0)blocks.put(new Cell(x,4,dz),"spruce_slab");
                }
                if(dz<2&&dx!=2)blocks.put(new Cell(x,4,dz),"spruce_slab");
            }
        }
        blocks.put(new Cell(1,1,1),"chest");blocks.put(new Cell(3,2,1),"cobweb");
        blocks.put(new Cell(10,1,1),"furnace");blocks.put(new Cell(8,2,3),"cobweb");blocks.put(new Cell(6,1,6),"oak_fence");
        Path tmp=Files.createTempFile(output.getParent(),"village-",".nbt");
        try{
            try(var out=new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(tmp)))){
                tag(out,10,"");tag(out,3,"DataVersion");out.writeInt(Bukkit.getUnsafe().getDataVersion());
                coords(out,"size",13,6,8);var palette=blocks.values().stream().distinct().toList();list(out,"palette",10,palette.size());
                for(String b:palette){tag(out,8,"Name");out.writeUTF("minecraft:"+b);out.writeByte(0);}
                list(out,"blocks",10,blocks.size());
                for(var row:blocks.entrySet()){
                    Cell c=row.getKey();String material=row.getValue();coords(out,"pos",c.x,c.y,c.z);tag(out,3,"state");out.writeInt(palette.indexOf(material));
                    if(material.equals("chest")||material.equals("furnace")){tag(out,10,"nbt");tag(out,8,"id");out.writeUTF("minecraft:"+material);list(out,"Items",10,0);out.writeByte(0);}
                    out.writeByte(0);
                }
                list(out,"entities",10,0);out.writeByte(0);
            }
            try{Files.move(tmp,output);}catch(FileAlreadyExistsException ignored){}
        }finally{Files.deleteIfExists(tmp);}
    }
    private static void tag(DataOutputStream out,int type,String name)throws IOException{out.writeByte(type);out.writeUTF(name);}
    private static void list(DataOutputStream out,String name,int type,int length)throws IOException{tag(out,9,name);out.writeByte(type);out.writeInt(length);}
    private static void coords(DataOutputStream out,String name,int x,int y,int z)throws IOException{list(out,name,3,3);out.writeInt(x);out.writeInt(y);out.writeInt(z);}
}
