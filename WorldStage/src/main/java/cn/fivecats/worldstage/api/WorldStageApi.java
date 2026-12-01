package cn.fivecats.worldstage.api;

import cn.fivecats.worldstage.Stage;
import java.util.List;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/** Bukkit ServicesManager service. Call gameplay methods on the server thread. */
public interface WorldStageApi {
    Stage current();
    List<Stage> stages();
    Stage personal(Player player);
    double progress(String condition);
    boolean mayObtain(Player player, ItemStack item);
    void record(String type,String target,double amount,UUID player);

    interface LevelProvider { int level(Player player); }
    interface EconomyProvider {
        boolean withdraw(Player player,double amount);
        boolean deposit(Player player,double amount);
    }
    /** Absolute value. Return zero for unknown targets. Called on the main thread. */
    interface ConditionProvider { double value(String target,Stage stage); }
}

