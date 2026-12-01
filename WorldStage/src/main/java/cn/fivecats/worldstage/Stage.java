package cn.fivecats.worldstage;

import org.bukkit.Difficulty;
import org.bukkit.Material;
import java.util.List;
import java.util.Map;

public record Stage(int number, String id, String name, Material icon, String description,
                    int cap, int minLevel, double radius, List<String> tags, boolean manualEntry,
                    long fallbackMillis, String fallbackMode, long noticeMillis, String mode,
                    int required, List<Condition> conditions, Map<String,String> gamerules,
                    Difficulty difficulty, List<String> commands) {
    public Stage {
        tags = List.copyOf(tags);
        conditions = List.copyOf(conditions);
        gamerules = Map.copyOf(gamerules);
        commands = List.copyOf(commands);
    }
    public boolean ready(java.util.function.ToDoubleFunction<Condition> progress) {
        return !conditions.isEmpty() && conditions.stream().filter(c -> progress.applyAsDouble(c) >= c.goal()).count() >= required;
    }
}

