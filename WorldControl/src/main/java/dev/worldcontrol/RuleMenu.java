package dev.worldcontrol;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

final class RuleMenu implements Listener {
    private final WorldControl plugin;
    private final NamespacedKey wandKey;
    private final Map<UUID,Screen> searching = new ConcurrentHashMap<>();
    private final Map<UUID,Selection> marks = new HashMap<>();
    private static final List<Material> ICONS = List.of(Material.GRASS_BLOCK, Material.ZOMBIE_HEAD, Material.CHISELED_STONE_BRICKS);
    private static final int PAGE = 36;
    private record Point(int x,int y,int z) { }
    private record Selection(UUID world,Point first,Point second) { }
    private static final class Screen implements InventoryHolder {
        final String world, group, query;
        final int page;
        final RuleBook version;
        final Map<Integer,Object> entries = new HashMap<>();
        final Inventory inventory;
        Screen(String world,String group,int page,String query,RuleBook version) {
            this.world = world; this.group = group; this.page = page; this.query = query; this.version = version;
            String title = world == null ? "世界规则 · 世界列表" : world + " · " + RuleBook.label(group);
            inventory = Bukkit.createInventory(this,54,Component.text(title));
        }
        @Override public Inventory getInventory() { return inventory; }
    }
    RuleMenu(WorldControl plugin) { this.plugin = plugin; wandKey = new NamespacedKey(plugin,"selection_wand"); }
    private static ItemStack item(Material material,String name,String... lines) {
        ItemStack stack = new ItemStack(material);
        ItemMeta meta = stack.getItemMeta();
        meta.displayName(Component.text(name));
        List<Component> lore = new ArrayList<>();
        for(String line : lines) if(!line.isBlank()) lore.add(Component.text(line));
        meta.lore(lore);
        stack.setItemMeta(meta);
        return stack;
    }
    void worlds(Player p,int requestedPage) {
        Set<String> names = new TreeSet<>(plugin.book().names());
        Bukkit.getWorlds().forEach(w -> names.add(w.getName()));
        int page = page(requestedPage,names.size());
        var s = new Screen(null,"blocks",page,"",plugin.book());
        int i = 0;
        for (String name : names.stream().skip((long)page*PAGE).limit(PAGE).toList()) {
            s.entries.put(i,name);
            s.inventory.setItem(i++, item(Material.COMPASS,name,plugin.view(name).summary()));
        }
        navigation(s,names.size());
        p.openInventory(s.inventory);
    }
    private static int page(int want,int size) { return Math.max(0,Math.min(want,Math.max(0,(size-1)/PAGE))); }
    private static void navigation(Screen s,int total) {
        if(s.page>0) s.inventory.setItem(45,item(Material.ARROW,"上一页"));
        s.inventory.setItem(49,item(Material.PAPER,"第 " + (s.page+1) + " / " + (Math.max(0,total-1)/PAGE+1) + " 页"));
        if((s.page+1)*PAGE < total) s.inventory.setItem(53,item(Material.ARROW,"下一页"));
    }
    void panel(Player p,String world,String group,int requestedPage,String query) {
        String needle = query.toLowerCase(Locale.ROOT);
        var entries = plugin.view(world).rows().stream().filter(r -> r.group().equals(group) && (needle.isEmpty() || r.searchable().contains(needle))).toList();
        int page = page(requestedPage,entries.size());
        var s = new Screen(world,group,page,query,plugin.book());
        int i=0;
        for (RuleBook.Row row : entries.stream().skip((long)page*PAGE).limit(PAGE).toList()) {
            s.entries.put(i,row);
            String origin = row.spec().global() ? "继承全局" : "世界专属";
            if (row.switched()) origin += " · 本世界 GUI 开关";
            var data = row.spec().data();
            String target = List.of("source","entity","category","structure","target","action").stream()
                        .filter(data::contains).map(k -> String.valueOf(data.get(k))).reduce((a,b)->a+" / "+b).orElse("");
            s.inventory.setItem(i++,item(row.active() ? Material.LIME_DYE : Material.GRAY_DYE,row.spec().id(),
                (row.active() ? "启用" : "已禁用") + " · " + origin, data.getString("kind","") + " " + target,
                "左键切换启用状态", "Shift + 右键恢复 YAML 设置"));
        }
        for(int n=0;n<3;n++) s.inventory.setItem(36+n,item(ICONS.get(n),RuleBook.label(RuleBook.GROUPS.get(n))));
        s.inventory.setItem(40,item(Material.SPYGLASS,"搜索方块、生物、结构或规则 ID",query.isEmpty() ? "点击后在聊天栏输入关键词" : "当前：" + query,"右键清除过滤"));
        s.inventory.setItem(42,item(Material.REPEATER,"从磁盘重载配置","等同 /wc reload"));
        s.inventory.setItem(44,item(Material.COMPASS,"世界列表"));
        navigation(s,entries.size());
        p.openInventory(s.inventory);
    }
    private void render(Player p,Screen s,int page) {
        if(s.world == null) worlds(p,page); else panel(p,s.world,s.group,page,s.query);
    }
    void refresh() {
        for(Player p: Bukkit.getOnlinePlayers())
            if(p.getOpenInventory().getTopInventory().getHolder() instanceof Screen s) render(p,s,s.page);
    }
    void stop() {
        for(Player p:Bukkit.getOnlinePlayers())
            if(p.getOpenInventory().getTopInventory().getHolder() instanceof Screen) p.closeInventory();
        searching.clear(); marks.clear();
    }
    @EventHandler public void click(InventoryClickEvent e) {
        if(!(e.getView().getTopInventory().getHolder() instanceof Screen s)) return;
        e.setCancelled(true);
        if(!(e.getWhoClicked() instanceof Player p) || !p.hasPermission("worldcontrol.admin")) return;
        int slot=e.getRawSlot();
        if(slot<0 || slot>=54 || s.inventory.getItem(slot)==null) return;
        ClickType click=e.getClick();
        if(click!=ClickType.LEFT && click!=ClickType.RIGHT && click!=ClickType.SHIFT_RIGHT) return;
        Bukkit.getScheduler().runTask(plugin,() -> {
            if(!p.isOnline() || !p.hasPermission("worldcontrol.admin") || p.getOpenInventory().getTopInventory().getHolder()!=s) return;
            if(s.version!=plugin.book()) { render(p,s,s.page); return; }
            if(slot==45 || slot==53) { render(p,s,s.page+(slot==45?-1:1)); return; }
            Object entry=s.entries.get(slot);
            if(entry instanceof String world) { panel(p,world,"blocks",0,""); return; }
            if(entry instanceof RuleBook.Row row) {
                if (click==ClickType.LEFT || click==ClickType.SHIFT_RIGHT) plugin.toggle(p,s.world,row,click==ClickType.SHIFT_RIGHT);
                return;
            }
            if(s.world==null) return;
            if(slot>=36 && slot<=38) panel(p,s.world,RuleBook.GROUPS.get(slot-36),0,s.query);
            if(slot==44) worlds(p,0);
            if(slot==42) plugin.reload(p);
            if(slot==40 && click==ClickType.RIGHT) panel(p,s.world,s.group,0,"");
            if(slot==40 && click==ClickType.LEFT) {
                searching.put(p.getUniqueId(),s); p.closeInventory(); p.sendMessage("请输入搜索词，输入 - 清除过滤，输入 cancel 返回。");
            }
        });
    }
    @EventHandler public void drag(InventoryDragEvent e) {
        if(e.getView().getTopInventory().getHolder() instanceof Screen) e.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.LOWEST) public void chat(AsyncChatEvent e) {
        Player p=e.getPlayer(); Screen s=searching.remove(p.getUniqueId());
        if(s==null) return;
        e.setCancelled(true);
        String text=PlainTextComponentSerializer.plainText().serialize(e.message()).strip();
        Bukkit.getScheduler().runTask(plugin,()-> {
            if(!p.isOnline() || !p.hasPermission("worldcontrol.admin")) return;
            String q=text.equals("-")?"":text.equalsIgnoreCase("cancel")?s.query:text;
            panel(p,s.world,s.group,0,q.substring(0,Math.min(100,q.length())));
        });
    }
    void giveWand(Player p) {
        ItemStack wand=item(Material.BLAZE_ROD,"区域选择法杖","左键选起点，右键选终点");
        wand.editMeta(m -> m.getPersistentDataContainer().set(wandKey,PersistentDataType.BYTE,(byte)1));
        if(!p.getInventory().addItem(wand).isEmpty()) p.sendMessage("背包空间不足。");
    }
    @EventHandler(priority=EventPriority.LOWEST) public void select(PlayerInteractEvent e) {
        var b=e.getClickedBlock(); var stack=e.getItem(); var p=e.getPlayer();
        if(b==null || stack==null || e.getHand()!=EquipmentSlot.HAND || !p.hasPermission("worldcontrol.admin")
           || !stack.hasItemMeta() || !stack.getItemMeta().getPersistentDataContainer().has(wandKey,PersistentDataType.BYTE)) return;
        boolean first=e.getAction()==Action.LEFT_CLICK_BLOCK;
        if(!first && e.getAction()!=Action.RIGHT_CLICK_BLOCK) return;
        e.setCancelled(true);
        var here=new Point(b.getX(),b.getY(),b.getZ()); var id=b.getWorld().getUID();
        var old=marks.get(p.getUniqueId());
        if(old==null || !id.equals(old.world)) old=new Selection(id,null,null);
        var next=first?new Selection(id,here,old.second):new Selection(id,old.first,here);
        marks.put(p.getUniqueId(),next);
        p.sendMessage((first?"起点 ":"终点 ") + here.x + " " + here.y + " " + here.z);
        if(next.first!=null && next.second!=null) {
            Point a=next.first,c=next.second;
            String bounds="[" + Math.min(a.x,c.x) + ", " + Math.min(a.y,c.y) + ", " + Math.min(a.z,c.z)
                 + ", " + Math.max(a.x,c.x) + ", " + Math.max(a.y,c.y) + ", " + Math.max(a.z,c.z) + "]";
            p.sendMessage(Component.text(b.getWorld().getName() + " · " + bounds + "（点击复制）")
                    .clickEvent(net.kyori.adventure.text.event.ClickEvent.copyToClipboard(bounds)));
        }
    }
    @EventHandler public void quit(PlayerQuitEvent e) { searching.remove(e.getPlayer().getUniqueId()); marks.remove(e.getPlayer().getUniqueId()); }
}
