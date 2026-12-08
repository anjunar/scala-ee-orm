import java.security.SecureRandom;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;

/**
 * E-O5: one typical aggregate save through the real JDBC driver, three ways.
 *
 * The save: root status change with an optimistic version guard, two line updates, one line deleted,
 * one line inserted.
 *
 *   ONE      one statement (data-modifying CTEs, four JSON parameters), autocommit: 1 round trip
 *   CLASSIC  five statements and COMMIT in an explicit transaction: 6 round trips
 *   PIPE     the same five statements in ONE execute (the driver sends them with a single Sync, so they
 *            are one implicit transaction): 1 round trip, no guard propagation - the lower bound of a
 *            pipelined design
 */
public class WriteBench {
  static final String URL = "jdbc:postgresql://127.0.0.1:54329/lab";

  static final String ONE = """
      with guard as (
        update orders o set version = o.version + 1, status = x.status
        from jsonb_to_recordset(?::jsonb) as x(id uuid, expected int, status text)
        where o.id = x.id and o.version = x.expected
        returning o.id, o.version
      ), del as (
        delete from order_lines l using guard g, jsonb_array_elements_text(?::jsonb) d(id)
        where l.order_id = g.id and l.id = d.id::uuid returning 1
      ), upd as (
        update order_lines l set quantity = x.quantity
        from guard g, jsonb_to_recordset(?::jsonb) as x(id uuid, quantity int)
        where l.order_id = g.id and l.id = x.id returning 1
      ), ins as (
        insert into order_lines (id, order_id, position, product_id, quantity)
        select x.id, g.id, x.position, x.product_id, x.quantity
        from guard g, jsonb_to_recordset(?::jsonb) as x(id uuid, position int, product_id uuid, quantity int)
        returning 1
      )
      select (select count(*) from guard), (select count(*) from del),
             (select count(*) from upd), (select count(*) from ins)""";

  static final String U_ROOT = "update orders set version = version + 1, status = ? where id = ? and version = ?";
  static final String D_LINE = "delete from order_lines where id = ? and order_id = ?";
  static final String U_LINE = "update order_lines set quantity = ? where id = ? and order_id = ?";
  static final String I_LINE = "insert into order_lines (id, order_id, position, product_id, quantity) values (?, ?, ?, ?, ?)";
  static final String PIPE = U_ROOT + ";" + D_LINE + ";" + U_LINE + ";" + U_LINE + ";" + I_LINE;

  static final SecureRandom RND = new SecureRandom();

  /** Client-assigned UUID version 7: 48 bits of milliseconds, then random bits. */
  static UUID uuidV7() {
    long ms = System.currentTimeMillis();
    long hi = (ms << 16) | 0x7000L | (RND.nextInt() & 0x0FFFL);
    long lo = (RND.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L;
    return new UUID(hi, lo);
  }

  static final class Agg {
    UUID id; int version; UUID[] lines = new UUID[8];
  }

  static List<Agg> aggs = new ArrayList<>();
  static UUID product;

  interface Variant { void save(Connection c, Agg a, int i) throws SQLException; }

  static void one(Connection c, Agg a, int i) throws SQLException {
    UUID fresh = uuidV7();
    int q = 1 + i % 50;
    try (PreparedStatement ps = c.prepareStatement(ONE)) {
      ps.setString(1, "[{\"id\":\"" + a.id + "\",\"expected\":" + a.version + ",\"status\":\"s" + (i % 7) + "\"}]");
      ps.setString(2, "[\"" + a.lines[7] + "\"]");
      ps.setString(3, "[{\"id\":\"" + a.lines[1] + "\",\"quantity\":" + q + "},{\"id\":\"" + a.lines[2] + "\",\"quantity\":" + (q + 1) + "}]");
      ps.setString(4, "[{\"id\":\"" + fresh + "\",\"position\":7,\"product_id\":\"" + product + "\",\"quantity\":" + (q + 2) + "}]");
      try (ResultSet rs = ps.executeQuery()) {
        rs.next();
        if (rs.getInt(1) != 1 || rs.getInt(2) != 1 || rs.getInt(3) != 2 || rs.getInt(4) != 1)
          throw new SQLException("unexpected counts " + rs.getInt(1) + "/" + rs.getInt(2) + "/" + rs.getInt(3) + "/" + rs.getInt(4));
      }
    }
    a.version++; a.lines[7] = fresh;
  }

  static void classic(Connection c, Agg a, int i) throws SQLException {
    UUID fresh = uuidV7();
    int q = 1 + i % 50;
    try (PreparedStatement ps = c.prepareStatement(U_ROOT)) {
      ps.setString(1, "s" + (i % 7)); ps.setObject(2, a.id); ps.setInt(3, a.version);
      if (ps.executeUpdate() != 1) { c.rollback(); throw new SQLException("stale"); }
    }
    try (PreparedStatement ps = c.prepareStatement(D_LINE)) {
      ps.setObject(1, a.lines[7]); ps.setObject(2, a.id); ps.executeUpdate();
    }
    try (PreparedStatement ps = c.prepareStatement(U_LINE)) {
      ps.setInt(1, q); ps.setObject(2, a.lines[1]); ps.setObject(3, a.id); ps.executeUpdate();
      ps.setInt(1, q + 1); ps.setObject(2, a.lines[2]); ps.setObject(3, a.id); ps.executeUpdate();
    }
    try (PreparedStatement ps = c.prepareStatement(I_LINE)) {
      ps.setObject(1, fresh); ps.setObject(2, a.id); ps.setInt(3, 7); ps.setObject(4, product); ps.setInt(5, q + 2);
      ps.executeUpdate();
    }
    c.commit();
    a.version++; a.lines[7] = fresh;
  }

  static void pipe(Connection c, Agg a, int i) throws SQLException {
    UUID fresh = uuidV7();
    int q = 1 + i % 50;
    try (PreparedStatement ps = c.prepareStatement(PIPE)) {
      ps.setString(1, "s" + (i % 7)); ps.setObject(2, a.id); ps.setInt(3, a.version);
      ps.setObject(4, a.lines[7]); ps.setObject(5, a.id);
      ps.setInt(6, q); ps.setObject(7, a.lines[1]); ps.setObject(8, a.id);
      ps.setInt(9, q + 1); ps.setObject(10, a.lines[2]); ps.setObject(11, a.id);
      ps.setObject(12, fresh); ps.setObject(13, a.id); ps.setInt(14, 7); ps.setObject(15, product); ps.setInt(16, q + 2);
      ps.execute();
      int n = 0, total = 0;
      do { int u = ps.getUpdateCount(); if (u >= 0) { total += u; n++; } } while (ps.getMoreResults() || ps.getUpdateCount() != -1);
      if (n != 5 || total != 5) throw new SQLException("unexpected pipeline result " + n + "/" + total);
    }
    a.version++; a.lines[7] = fresh;
  }

  static Connection open(boolean autocommit, String syncCommit) throws SQLException {
    Connection c = DriverManager.getConnection(URL, "postgres", "");
    try (Statement s = c.createStatement()) { s.execute("set synchronous_commit = " + syncCommit); }
    c.setAutoCommit(autocommit);
    return c;
  }

  static void latency(String name, Variant v, boolean autocommit, String sync, int warm, int n) throws Exception {
    try (Connection c = open(autocommit, sync)) {
      for (int i = 0; i < warm; i++) v.save(c, aggs.get(i % aggs.size()), i);
      long[] t = new long[n];
      long start = System.nanoTime();
      for (int i = 0; i < n; i++) {
        long t0 = System.nanoTime();
        v.save(c, aggs.get(i % aggs.size()), i);
        t[i] = System.nanoTime() - t0;
      }
      long total = System.nanoTime() - start;
      Arrays.sort(t);
      System.out.printf(Locale.ROOT, "%-8s sync_commit=%-3s 1 conn : mean %6.1f us  p50 %6.1f us  p99 %7.1f us  %7.0f saves/s%n",
          name, sync, total / 1e3 / n, t[n / 2] / 1e3, t[(int) (n * 0.99)] / 1e3, n * 1e9 / total);
    }
  }

  static void throughput(String name, Variant v, boolean autocommit, String sync, int threads, int perThread) throws Exception {
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    List<Future<?>> fs = new ArrayList<>();
    CountDownLatch go = new CountDownLatch(1);
    for (int t = 0; t < threads; t++) {
      final int tt = t;
      fs.add(pool.submit(() -> {
        try (Connection c = open(autocommit, sync)) {
          List<Agg> mine = new ArrayList<>();
          for (int k = tt; k < aggs.size(); k += threads) mine.add(aggs.get(k));
          for (int i = 0; i < 300; i++) v.save(c, mine.get(i % mine.size()), i);
          go.await();
          for (int i = 0; i < perThread; i++) v.save(c, mine.get(i % mine.size()), i);
        }
        return null;
      }));
    }
    Thread.sleep(1500);
    long start = System.nanoTime();
    go.countDown();
    for (Future<?> f : fs) f.get();
    long total = System.nanoTime() - start;
    pool.shutdown();
    System.out.printf(Locale.ROOT, "%-8s sync_commit=%-3s %d conns: %7.0f saves/s%n", name, sync, threads, threads * (double) perThread * 1e9 / total);
  }

  public static void main(String[] args) throws Exception {
    try (Connection c = open(true, "on"); Statement s = c.createStatement()) {
      try (ResultSet rs = s.executeQuery("select id from products order by id limit 1")) { rs.next(); product = rs.getObject(1, UUID.class); }
      Map<UUID, Agg> byId = new LinkedHashMap<>();
      try (ResultSet rs = s.executeQuery("select id, version from orders order by id offset 20000 limit 2000")) {
        while (rs.next()) { Agg a = new Agg(); a.id = rs.getObject(1, UUID.class); a.version = rs.getInt(2); byId.put(a.id, a); }
      }
      try (ResultSet rs = s.executeQuery("select order_id, position, id from order_lines where order_id in (select id from orders order by id offset 20000 limit 2000)")) {
        while (rs.next()) byId.get(rs.getObject(1, UUID.class)).lines[rs.getInt(2)] = rs.getObject(3, UUID.class);
      }
      aggs.addAll(byId.values());
      try (ResultSet rs = s.executeQuery("select current_setting('server_version'), current_setting('fsync'), current_setting('wal_sync_method')")) {
        rs.next();
        System.out.println("server " + rs.getString(1) + ", fsync " + rs.getString(2) + ", wal_sync_method " + rs.getString(3)
            + ", driver " + c.getMetaData().getDriverVersion() + ", java " + System.getProperty("java.version"));
      }
    }
    System.out.println("aggregates: " + aggs.size() + ", save = root update with version guard + 2 line updates + 1 line delete + 1 line insert");
    for (String sync : new String[] {"on", "off"}) {
      latency("ONE", WriteBench::one, true, sync, 3000, 20000);
      latency("CLASSIC", WriteBench::classic, false, sync, 3000, 20000);
      latency("PIPE", WriteBench::pipe, true, sync, 3000, 20000);
    }
    for (String sync : new String[] {"on", "off"}) {
      throughput("ONE", WriteBench::one, true, sync, 8, 5000);
      throughput("CLASSIC", WriteBench::classic, false, sync, 8, 5000);
      throughput("PIPE", WriteBench::pipe, true, sync, 8, 5000);
    }
    try (Connection c = open(true, "on"); Statement s = c.createStatement()) {
      long expected = 0; for (Agg a : aggs) expected += a.version;
      try (ResultSet rs = s.executeQuery(
          "select sum(version), count(*) filter (where (select count(*) from order_lines l where l.order_id = o.id) <> 8),"
          + " count(*) filter (where (select count(distinct position) from order_lines l where l.order_id = o.id) <> 8)"
          + " from orders o where o.id in (select id from orders order by id offset 20000 limit 2000)")) {
        rs.next();
        System.out.println("check: sum(version) in database " + rs.getLong(1) + " = client " + expected
            + "; aggregates without exactly 8 lines: " + rs.getInt(2) + "; with a position gap or duplicate: " + rs.getInt(3));
      }
    }
  }
}
