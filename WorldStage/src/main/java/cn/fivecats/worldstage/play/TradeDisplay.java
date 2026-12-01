package cn.fivecats.worldstage.play;

import java.lang.reflect.*;
import java.util.*;
import org.bukkit.Bukkit;
import org.bukkit.entity.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.view.MerchantView;
import org.bukkit.plugin.Plugin;

/**
 * Optional ProtocolLib view filter. The entity's recipe list, price modifiers and use counts remain
 * native.
 */
final class TradeDisplay {
  private final PlayModule play;
  private final Map<UUID, List<Integer>> selections = new HashMap<>();
  private final Object protocol, listener;
  private final Class<?> listenerType;
  private final Method player, packet, setPacket, copy, getRecipes, getNumbers, read, write, cancel;
  private boolean failed;

  static TradeDisplay install(PlayModule play) {
    Plugin lib = Bukkit.getPluginManager().getPlugin("ProtocolLib");
    if (lib == null || !lib.isEnabled()) return null;
    try {
      return new TradeDisplay(play, lib);
    } catch (ReflectiveOperationException | LinkageError ex) {
      play.host.getLogger().warning("交易界面过滤未接通，服务端交易检测继续生效 " + ex.getMessage());
      return null;
    }
  }

  private TradeDisplay(PlayModule play, Plugin lib) throws ReflectiveOperationException {
    this.play = play;
    ClassLoader loader = lib.getClass().getClassLoader();
    Class<?> packetEvent = loader.loadClass("com.comphenix.protocol.events.PacketEvent");
    Class<?> packetContainer = loader.loadClass("com.comphenix.protocol.events.PacketContainer");
    Class<?> manager = loader.loadClass("com.comphenix.protocol.ProtocolManager");
    Class<?> modifier = loader.loadClass("com.comphenix.protocol.reflect.StructureModifier");
    listenerType = loader.loadClass("com.comphenix.protocol.events.PacketListener");
    player = packetEvent.getMethod("getPlayer");
    packet = packetEvent.getMethod("getPacket");
    setPacket = packetEvent.getMethod("setPacket", packetContainer);
    cancel = packetEvent.getMethod("setCancelled", boolean.class);
    copy = packetContainer.getMethod("shallowClone");
    getRecipes = packetContainer.getMethod("getMerchantRecipeLists");
    getNumbers = packetContainer.getMethod("getIntegers");
    read = modifier.getMethod("read", int.class);
    write = modifier.getMethod("write", int.class, Object.class);
    var incoming = whitelist(loader, "Client", "TR_SEL");
    var outgoing = whitelist(loader, "Server", "OPEN_WINDOW_MERCHANT");
    protocol =
        loader
            .loadClass("com.comphenix.protocol.ProtocolLibrary")
            .getMethod("getProtocolManager")
            .invoke(null);
    listener =
        Proxy.newProxyInstance(
            loader,
            new Class<?>[] {listenerType},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "getPlugin" -> play.host;
                  case "getReceivingWhitelist" -> incoming;
                  case "getSendingWhitelist" -> outgoing;
                  case "onPacketSending", "onPacketReceiving" -> {
                    filter(args[0], method.getName().equals("onPacketSending"));
                    yield null;
                  }
                  case "hashCode" -> System.identityHashCode(proxy);
                  case "equals" -> proxy == args[0];
                  case "toString" -> "WorldStage merchant offers";
                  default -> throw new UnsupportedOperationException(method.getName());
                });
    manager.getMethod("addPacketListener", listenerType).invoke(protocol, listener);
  }

  private static Object whitelist(ClassLoader loader, String direction, String field)
      throws ReflectiveOperationException {
    Object type =
        loader
            .loadClass("com.comphenix.protocol.PacketType$Play$" + direction)
            .getField(field)
            .get(null);
    Object sync =
        loader
            .loadClass("com.comphenix.protocol.events.ListenerOptions")
            .getField("SYNC")
            .get(null);
    Object builder =
        loader
            .loadClass("com.comphenix.protocol.events.ListeningWhitelist")
            .getMethod("newBuilder")
            .invoke(null);
    Class<?> b = builder.getClass();
    b.getMethod("high").invoke(builder);
    b.getMethod("options", Set.class).invoke(builder, Set.of(sync));
    b.getMethod("types", Collection.class).invoke(builder, List.of(type));
    return b.getMethod("build").invoke(builder);
  }

  @SuppressWarnings("unchecked")
  private void filter(Object event, boolean outbound) {
    if (failed || !Bukkit.isPrimaryThread()) return;
    try {
      Player p = (Player) player.invoke(event);
      Object pkt = packet.invoke(event);
      if (outbound) {
        clear(p);
        if (!play.cfg.hideTrades
            || !play.active(p)
            || !(p.getOpenInventory() instanceof MerchantView view)) return;
        if (!(view.getMerchant() instanceof AbstractVillager villager)) return;
        if (!play.channel(villager instanceof WanderingTrader ? "wandering-traders" : "villagers"))
          return;
        List<MerchantRecipe> offers = (List<MerchantRecipe>) read.invoke(getRecipes.invoke(pkt), 0);
        List<MerchantRecipe> visible = new ArrayList<>();
        List<Integer> mapping = new ArrayList<>();
        for (int i = 0; i < offers.size(); i++)
          if (play.allowed(p, offers.get(i).getResult())) {
            visible.add(offers.get(i));
            mapping.add(i);
          }
        if (mapping.size() == offers.size()) return;
        Object filtered = copy.invoke(pkt);
        write.invoke(getRecipes.invoke(filtered), 0, visible);
        setPacket.invoke(event, filtered);
        selections.put(p.getUniqueId(), List.copyOf(mapping));
        return;
      }
      var mapping = selections.get(p.getUniqueId());
      if (mapping == null) return;
      int slot = (int) read.invoke(getNumbers.invoke(pkt), 0);
      if (slot < 0 || slot >= mapping.size()) {
        cancel.invoke(event, true);
        return;
      }
      if (mapping.get(slot) != slot) {
        Object translated = copy.invoke(pkt);
        write.invoke(getNumbers.invoke(translated), 0, mapping.get(slot));
        setPacket.invoke(event, translated);
      }
    } catch (ReflectiveOperationException | RuntimeException ex) {
      failed = true;
      play.host.getLogger().warning("已关闭交易界面过滤，服务端交易检测仍生效 " + ex.getMessage());
      for (UUID id : List.copyOf(selections.keySet())) {
        Player p = Bukkit.getPlayer(id);
        if (p != null) Bukkit.getScheduler().runTask(play.host, () -> p.closeInventory());
      }
      selections.clear();
    }
  }

  void clear(Player p) {
    selections.remove(p.getUniqueId());
  }

  void close() {
    selections.clear();
    try {
      listenerType
          .getClassLoader()
          .loadClass("com.comphenix.protocol.ProtocolManager")
          .getMethod("removePacketListener", listenerType)
          .invoke(protocol, listener);
    } catch (ReflectiveOperationException e) {
      play.host.getLogger().warning("交易监听注销 " + e.getMessage());
    }
  }
}
