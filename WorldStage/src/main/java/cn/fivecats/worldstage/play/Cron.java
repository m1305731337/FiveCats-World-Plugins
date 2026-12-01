package cn.fivecats.worldstage.play;

import java.time.ZonedDateTime;
import java.util.BitSet;

/** Conventional five-field cron. Sunday is 0 or 7. */
public final class Cron {
  private final BitSet[] fields = new BitSet[5];
  private final boolean anyDay, anyWeekday;

  public Cron(String expression) {
    String[] tokens = expression.strip().split("\\s+");
    if (tokens.length != 5) throw new IllegalArgumentException("五段 cron 格式有误 " + expression);
    int[] low = {0, 0, 1, 1, 0}, high = {59, 23, 31, 12, 7};
    for (int i = 0; i < 5; i++) {
      BitSet set = fields[i] = new BitSet();
      for (String term : tokens[i].split(",", -1)) {
        String[] step = term.split("/", -1);
        if (step.length > 2) throw new IllegalArgumentException("cron " + term);
        int each = step.length == 2 ? Integer.parseInt(step[1]) : 1;
        int start = low[i], end = high[i];
        if (!step[0].equals("*")) {
          String[] edges = step[0].split("-", -1);
          if (edges.length > 2) throw new IllegalArgumentException("cron " + term);
          start = Integer.parseInt(edges[0]);
          end = edges.length == 2 ? Integer.parseInt(edges[1]) : step.length == 2 ? high[i] : start;
        }
        if (each < 1 || each > high[i] + 1 || start < low[i] || end > high[i] || start > end)
          throw new IllegalArgumentException("cron 超出范围 " + term);
        for (int v = start; v <= end; v += each) set.set(v);
      }
    }
    if (fields[4].get(7)) fields[4].set(0);
    anyDay = tokens[2].equals("*");
    anyWeekday = tokens[4].equals("*");
  }

  public boolean matches(ZonedDateTime t) {
    boolean dom = fields[2].get(t.getDayOfMonth()),
        dow = fields[4].get(t.getDayOfWeek().getValue() % 7);
    return fields[0].get(t.getMinute())
        && fields[1].get(t.getHour())
        && fields[3].get(t.getMonthValue())
        && (anyDay || anyWeekday ? dom && dow : dom || dow);
  }
}
