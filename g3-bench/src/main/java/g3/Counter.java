package g3;

import java.util.concurrent.atomic.AtomicLong;
import org.hibernate.resource.jdbc.spi.StatementInspector;

/** Counts the statements Hibernate prepares (G3: round trips). */
public class Counter implements StatementInspector {
  public static final AtomicLong statements = new AtomicLong();
  @Override public String inspect(String sql) { statements.incrementAndGet(); return sql; }
}
