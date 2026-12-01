package cn.fivecats.worldstage.world;

import cn.fivecats.worldstage.Database;
import cn.fivecats.worldstage.WorldStagePlugin;
import java.sql.SQLException;
import java.util.concurrent.CompletableFuture;

/** Database already holds ws_storage_gate for this transaction. A season reset therefore
 * either sees this work in its snapshot or commits before the guard rejects the old work. */
final class WorldSql {
    private final WorldStagePlugin host;
    private final long season;
    final String epoch;
    WorldSql(WorldStagePlugin host){this.host=host;season=host.state().season();epoch=host.epoch();}
    <T> CompletableFuture<T> submit(Database.Work<T> work){
        return host.database().submit(c->{
            try(var q=c.createStatement();var r=q.executeQuery("SELECT season FROM ws_core WHERE id=1")){
                if(!r.next()||r.getLong(1)!=season)throw new SQLException("旧赛季世界任务已过期");
            }
            if(!host.matchesEpoch(c,epoch))throw new SQLException("旧数据库快照的任务已过期");
            return work.run(c);
        });
    }
}
