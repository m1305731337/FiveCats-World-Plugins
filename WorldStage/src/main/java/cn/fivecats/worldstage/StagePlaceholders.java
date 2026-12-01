package cn.fivecats.worldstage;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import java.util.Locale;

final class StagePlaceholders extends PlaceholderExpansion {
    private final WorldStagePlugin host;
    StagePlaceholders(WorldStagePlugin host){this.host=host;}
    public String getIdentifier(){return "ws";}
    public String getAuthor(){return "FiveCats";}
    public String getVersion(){return host.getPluginMeta().getVersion();}
    public boolean persist(){return true;}
    public String onRequest(OfflinePlayer viewer,String id){
        // External level/custom providers and Player access must run on the primary thread.
        if(!org.bukkit.Bukkit.isPrimaryThread())return host.cachedPlaceholder(viewer==null?null:viewer.getUniqueId(),id);
        Player p=viewer==null?null:viewer.getPlayer();
        return resolve(host,p,id);
    }
    static String resolve(WorldStagePlugin host,Player p,String id){
        var s=host.current();
        if(id.startsWith("condition_"))return WorldStagePlugin.fmt(host.progress(id.substring(10)));
        return switch(id.toLowerCase(Locale.ROOT)){
            case "stage_id"->s.id();
            case "stage_name"->s.name();
            case "level_cap"->Integer.toString(s.cap());
            case "personal_stage"->p==null?"":host.personal(p).id();
            case "progress_percent"->WorldStagePlugin.fmt(host.percent());
            case "fallback_days"->host.fallbackSeconds()<0?"-":Long.toString((host.fallbackSeconds()+86399)/86400);
            case "border_radius"->WorldStagePlugin.fmt(s.radius());
            case "donate_total"->p==null?"0":WorldStagePlugin.fmt(host.donated(p.getUniqueId()));
            case "donate_rank"->p==null?"0":Integer.toString(host.rank(p.getUniqueId()));
            case "next_stage_name"->host.stage()>=host.stages().size()?"—":host.stages().get(host.stage()).name();
            case "season_days_left"->String.valueOf(host.seasonDaysLeft());
            default->null;
        };
    }
}

