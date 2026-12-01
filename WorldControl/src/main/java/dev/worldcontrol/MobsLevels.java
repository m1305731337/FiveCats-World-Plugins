package dev.worldcontrol;

import org.bukkit.command.CommandSender;
import java.lang.reflect.Method;

/** 1.21.11 no longer represents operator level with a field on Bukkit Player. Ask
 * the vanilla command source for its actual command permissions (also covers console). */
final class MobsLevels {
    private final Method listener, permissions, has;
    private final Object[] thresholds=new Object[5];
    private MobsLevels() throws ReflectiveOperationException {
        Class<?> wrapper=Class.forName("org.bukkit.craftbukkit.command.VanillaCommandWrapper");
        listener=wrapper.getMethod("getListener",CommandSender.class);
        permissions=listener.getReturnType().getMethod("permissions");
        Class<?> permission=Class.forName("net.minecraft.server.permissions.Permission");
        has=permissions.getReturnType().getMethod("hasPermission",permission);
        Class<?> constants=Class.forName("net.minecraft.server.permissions.Permissions");
        String[] fields={"","MODERATOR","GAMEMASTER","ADMIN","OWNER"};
        for(int i=1;i<=4;i++)thresholds[i]=constants.getField("COMMANDS_"+fields[i]).get(null);
    }
    private static volatile MobsLevels access;
    static synchronized void prepare() {
        if(access!=null)return;
        try {access=new MobsLevels();}
        catch(ReflectiveOperationException ex){throw new IllegalArgumentException("此服务端无法读取 1.21.11 的原版权限等级",ex);}
    }
    static int level(CommandSender sender) {
        MobsLevels impl=access;
        try {
            Object set=impl.permissions.invoke(impl.listener.invoke(null,sender));
            for(int i=4;i>0;i--)if((boolean)impl.has.invoke(set,impl.thresholds[i]))return i;
            return 0;
        } catch(ReflectiveOperationException ex) {throw new IllegalStateException("无法读取命令执行者权限",ex);}
    }
}

