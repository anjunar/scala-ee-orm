import java.security.SecureRandom;
import java.sql.*;
import java.util.*;

/**
 * E-O5b: where does the one-statement save spend its time, and is the pipelined form atomic?
 *
 *   ONE-JSON   the statement of E-O5 (JSON parameters), plan_cache_mode auto / force_generic_plan / force_custom_plan
 *   ONE-ARR    the same statement shape with array parameters (unnest) instead of JSON
 *   PIPE-ERR   five plain statements in one execute; the LAST one fails: is the first one rolled back?
 *   ONE-ERR    the one-statement save with a failing insert: is the guard's version bump rolled back?
 */
public class WriteBench2 {
  static final String URL = "jdbc:postgresql://127.0.0.1:54329/lab";

  static final String ONE_JSON = """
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

  static final String ONE_ARR = """
      with guard as (
        update orders o set version = o.version + 1, status = x.status
        from unnest(?::uuid[], ?::int[], ?::text[]) as x(id, expected, status)
        where o.id = x.id and o.version = x.expected
        returning o.id, o.version
      ), del as (
        delete from order_lines l using guard g, unnest(?::uuid[]) d(id)
        where l.order_id = g.id and l.id = d.id returning 1
      ), upd as (
        update order_lines l set quantity = x.quantity
        from guard g, unnest(?::uuid[], ?::int[]) as x(id, quantity)
        where l.order_id = g.id and l.id = x.id returning 1
      ), ins as (
        insert into order_lines (id, order_id, position, product_id, quantity)
        select x.id, g.id, x.position, x.product_id, x.quantity
        from guard g, unnest(?::uuid[], ?::int[], ?::uuid[], ?::int[]) as x(id, position, product_id, quantity)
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
  static UUID uuidV7() {
    long ms = System.currentTimeMillis();
    return new UUID((ms << 16) | 0x7000L | (RND.nextInt() & 0x0FFFL), (RND.nextLong() & 0x3FFFFFFFFFFFFFFFL) | 0x8000000000000000L);
  }

  static final class Agg { UUID id; int version; UUID[] lines = new UUID[8]; }
  static List<Agg> aggs = new ArrayList<>();
  static UUID product;

  interface Variant { void save(Connection c, Agg a, int i) throws SQLException; }

  static void check(ResultSet rs) throws SQLException {
    rs.next();
    if (rs.getInt(1) != 1 || rs.getInt(2) != 1 || rs.getInt(3) != 2 || rs.getInt(4) != 1) throw new SQLException("unexpected counts");
  }

  static void oneJson(Connection c, Agg a, int i) throws SQLException {
    UUID fresh = uuidV7(); int q = 1 + i % 50;
    try (PreparedStatement ps = c.prepareStatement(ONE_JSON)) {
      ps.setString(1, "[{\"id\":\"" + a.id + "\",\"expected\":" + a.version + ",\"status\":\"s" + (i % 7) + "\"}]");
      ps.setString(2, "[\"" + a.lines[7] + "\"]");
      ps.setString(3, "[{\"id\":\"" + a.lines[1] + "\",\"quantity\":" + q + "},{\"id\":\"" + a.lines[2] + "\",\"quantity\":" + (q + 1) + "}]");
      ps.setString(4, "[{\"id\":\"" + fresh + "\",\"position\":7,\"product_id\":\"" + product + "\",\"quantity\":" + (q + 2) + "}]");
      try (ResultSet rs = ps.executeQuery()) { check(rs); }
    }
    a.version++; a.lines[7] = fresh;
  }

  static void oneArr(Connection c, Agg a, int i) throws SQLException {
    UUID fresh = uuidV7(); int q = 1 + i % 50;
    try (PreparedStatement ps = c.prepareStatement(ONE_ARR)) {
      ps.setString(1, "{" + a.id + "}"); ps.setString(2, "{" + a.version + "}"); ps.setString(3, "{s" + (i % 7) + "}");
      ps.setString(4, "{" + a.lines[7] + "}");
      ps.setString(5, "{" + a.lines[1] + "," + a.lines[2] + "}"); ps.setString(6, "{" + q + "," + (q + 1) + "}");
      ps.setString(7, "{" + fresh + "}"); ps.setString(8, "{7}"); ps.setString(9, "{" + product + "}"); ps.setString(10, "{" + (q + 2) + "}");
      try (ResultSet rs = ps.executeQuery()) { check(rs); }
    }
    a.version++; a.lines[7] = fresh;
  }

  static Connection open(String planMode) throws SQLException {
    Connection c = DriverManager.getConnection(URL, "postgres", "");
    try (Statement s = c.createStatement()) {
      s.execute("set synchronous_commit = off");
      s.execute("set plan_cache_mode = " + planMode);
    }
    return c;
  }

  static void latency(String name, Variant v, String planMode) throws Exception {
    int warm = 3000, n = 20000;
    try (Connection c = open(planMode)) {
      for (int i = 0; i < warm; i++) v.save(c, aggs.get(i % aggs.size()), i);
      long[] t = new long[n];
      long start = System.nanoTime();
      for (int i = 0; i < n; i++) { long t0 = System.nanoTime(); v.save(c, aggs.get(i % aggs.size()), i); t[i] = System.nanoTime() - t0; }
      long total = System.nanoTime() - start;
      Arrays.sort(t);
      System.out.printf(Locale.ROOT, "%-9s plan_cache_mode=%-19s: mean %6.1f us  p50 %6.1f us  p99 %7.1f us%n",
          name, planMode, total / 1e3 / n, t[n / 2] / 1e3, t[(int) (n * 0.99)] / 1e3);
    }
  }

  static String state(Connection c, Agg a) throws SQLException {
    try (PreparedStatement ps = c.prepareStatement(
        "select version, status, (select count(*) from order_lines l where l.order_id = o.id) from orders o where id = ?")) {
      ps.setObject(1, a.id);
      try (ResultSet rs = ps.executeQuery()) { rs.next(); return "version=" + rs.getInt(1) + " status=" + rs.getString(2) + " lines=" + rs.getInt(3); }
    }
  }

  public static void main(String[] args) throws Exception {
    try (Connection c = open("auto"); Statement s = c.createStatement()) {
      try (ResultSet rs = s.executeQuery("select id from products order by id limit 1")) { rs.next(); product = rs.getObject(1, UUID.class); }
      Map<UUID, Agg> byId = new LinkedHashMap<>();
      try (ResultSet rs = s.executeQuery("select id, version from orders order by id offset 30000 limit 2000")) {
        while (rs.next()) { Agg a = new Agg(); a.id = rs.getObject(1, UUID.class); a.version = rs.getInt(2); byId.put(a.id, a); }
      }
      try (ResultSet rs = s.executeQuery("select order_id, position, id from order_lines where order_id in (select id from orders order by id offset 30000 limit 2000)")) {
        while (rs.next()) byId.get(rs.getObject(1, UUID.class)).lines[rs.getInt(2)] = rs.getObject(3, UUID.class);
      }
      aggs.addAll(byId.values());
    }
    System.out.println("synchronous_commit off in every run; 1 connection; 20,000 saves after 3,000 warm-up saves");
    latency("ONE-JSON", WriteBench2::oneJson, "auto");
    latency("ONE-JSON", WriteBench2::oneJson, "force_generic_plan");
    latency("ONE-JSON", WriteBench2::oneJson, "force_custom_plan");
    latency("ONE-ARR", WriteBench2::oneArr, "auto");
    latency("ONE-ARR", WriteBench2::oneArr, "force_generic_plan");

    // --- atomicity on error -------------------------------------------------------------------------------
    Agg a = aggs.get(0);
    UUID noSuchProduct = uuidV7();
    try (Connection c = open("auto")) {            // autocommit is on
      System.out.println();
      System.out.println("PIPE-ERR before: " + state(c, a));
      try (PreparedStatement ps = c.prepareStatement(PIPE)) {
        ps.setString(1, "PIPE-ERR"); ps.setObject(2, a.id); ps.setInt(3, a.version);
        ps.setObject(4, a.lines[7]); ps.setObject(5, a.id);
        ps.setInt(6, 1); ps.setObject(7, a.lines[1]); ps.setObject(8, a.id);
        ps.setInt(9, 1); ps.setObject(10, a.lines[2]); ps.setObject(11, a.id);
        ps.setObject(12, uuidV7()); ps.setObject(13, a.id); ps.setInt(14, 7); ps.setObject(15, noSuchProduct); ps.setInt(16, 1);
        ps.execute();
        System.out.println("PIPE-ERR: no error?!");
      } catch (SQLException e) {
        System.out.println("PIPE-ERR error: SQLSTATE " + e.getSQLState() + " " + e.getMessage().lines().findFirst().orElse(""));
      }
      System.out.println("PIPE-ERR after:  " + state(c, a) + "   (unchanged = the driver's single Sync made the five statements one transaction)");

      System.out.println("ONE-ERR before:  " + state(c, a));
      try (PreparedStatement ps = c.prepareStatement(ONE_JSON)) {
        ps.setString(1, "[{\"id\":\"" + a.id + "\",\"expected\":" + a.version + ",\"status\":\"ONE-ERR\"}]");
        ps.setString(2, "[\"" + a.lines[7] + "\"]");
        ps.setString(3, "[]");
        ps.setString(4, "[{\"id\":\"" + uuidV7() + "\",\"position\":7,\"product_id\":\"" + noSuchProduct + "\",\"quantity\":1}]");
        ps.executeQuery();
        System.out.println("ONE-ERR: no error?!");
      } catch (SQLException e) {
        System.out.println("ONE-ERR error:  SQLSTATE " + e.getSQLState() + " " + e.getMessage().lines().findFirst().orElse(""));
      }
      System.out.println("ONE-ERR after:   " + state(c, a));
    }
  }
}
