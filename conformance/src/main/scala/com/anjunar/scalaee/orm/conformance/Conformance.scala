package com.anjunar.scalaee.orm.conformance

import java.time.Instant

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.spi.{ConnectionSource, DbConnection, Dialect}
import com.anjunar.scalaee.property.{ListProperty, Property, SetProperty}
import com.anjunar.scalaee.reflection.Reflection
import com.anjunar.scalaee.reflection.annotation.reflect

// G2 (docs/ARCHITECTURE.md 15, docs/phase4/report.md): the Order slice's operations through the same direct-style
// Session on every runtime: pgJDBC on HotSpot and in a native image, node-postgres on Node.js linked to WebAssembly
// with JSPI. The program prints what it observes, never an id or a time; the outputs of all runtimes must be equal to
// conformance/golden.txt (10.3: collection order, holder identity, statement counts, errors).

@reflect
enum CStatus:
  case Open, Paid

@BatchSize(8)
@Table("c_maker")
final class CMaker extends Root:
  val name = Property("")

@BatchSize(8)
@Table("c_product")
final class CProduct extends Root:
  val name  = Property("")
  val price = Property(BigDecimal(0))
  val maker = Property(Ref.empty[CMaker])

@Table("c_customer")
final class CCustomer extends Root:
  val name   = Property("")
  val phones = ListProperty[String]()

@Table("c_order")
final class COrder extends Root:
  val status   = Property(CStatus.Open)
  val customer = Property(Ref.empty[CCustomer])
  @BatchSize(16)
  val lines    = ListProperty[CLine]()
  val note     = Property(Option.empty[String])
  @Generated val createdAt = Property(Instant.EPOCH)
  val shipment = Property(Option.empty[CShipment])

@Table("c_line")
final class CLine extends Entity:
  @Owner val order = Property[Option[COrder]](None) // 1.1, WP6 (14.3)
  val product   = Property(Ref.empty[CProduct])
  val quantity  = Property(1)
  @BatchSize(32)
  val discounts = SetProperty[CDiscount]()

@Table("c_discount")
final class CDiscount extends Entity:
  val code    = Property("")
  val percent = Property(0)

@Table("c_shipment")
final class CShipment extends Entity:
  val carrier = Property("")

// 1.1, WP2: a localized member (jsonb by locale on PostgreSQL, JSON text on SQLite)
@Table("c_notice")
final class CNotice extends Root:
  @Localized val text = Property("")

// 1.1, WP11: a many-to-many member, its link table in the owner's aggregate
@Table("c_tag")
final class CTag extends Root:
  val name = Property("")

@Table("c_article")
final class CArticle extends Root:
  val title = Property("")
  @BatchSize(4)
  val tags  = SetProperty[Ref[CTag]]()
  // 1.1, WP11b: an ordered list of references, a position column
  @OrderColumn("rank") val ranking = ListProperty[Ref[CTag]]()

// 1.1, WP12b: a deferred value, read on access
@Table("c_blob")
final class CBlob extends Root:
  val name = Property("")
  val data = Property(Deferred.of(Array.emptyByteArray))

// 1.1, WP13: a unique key, sizes by @Column
@Table("c_key")
final class CKey extends Root:
  @Unique val code            = Property("")
  @Column(length = 8) val short        = Property("")
  @Column(precision = 6, scale = 2) val amount = Property(BigDecimal(0))

// 1.1, WP14: lifecycle callbacks
@Table("c_stamp")
final class CStamp extends Root with BeforeSave with AfterLoad:
  val title  = Property("")
  val key    = Property("")
  val saves  = Property(0)
  @Transient var loaded = false
  def beforeSave(inserting: Boolean): Unit = { key.set(title.get.toLowerCase); saves.set(saves.get + 1) }
  def afterLoad(): Unit                    = loaded = true

// 1.1, WP12: the new codecs, a converter, a JSON column, members left alone
object CSecret extends ColumnConverter[String, String]:
  def toColumn(value: String): String   = value.reverse
  def fromColumn(stored: String): String = stored.reverse

@Table("c_sample")
final class CSample extends Root:
  val at     = Property(java.time.LocalDateTime.of(2000, 1, 1, 0, 0))
  val time   = Property(java.time.LocalTime.MIDNIGHT)
  val amount = Property(java.math.BigDecimal.ZERO)
  val bytes  = Property(Array.emptyByteArray)
  @JsonColumn val doc = Property("{}")
  @Convert(CSecret) val secret = Property("")
  @Transient var cache: String = ""
  def label: String = secret.get

// 2.1: a space's aggregate (8.1.1)
@TenantScoped @SpaceScoped
@Table("c_plant")
final class CPlant extends Root:
  @Unique val name = Property("")
  val parent       = Property(Ref.empty[CPlant])
  val leaves       = ListProperty[CLeaf]()

@Table("c_leaf")
final class CLeaf extends Entity:
  val colour = Property("")

/** Counts the connections a source leases and releases (1.1, WP5, P4-F6). */
final class CountingSource(inner: ConnectionSource) extends ConnectionSource:
  var leased   = 0
  var released = 0
  var broken   = 0
  override def singleConnection: Boolean = inner.singleConnection
  def lease(): DbConnection =
    val c = inner.lease()
    leased += 1
    new DbConnection:
      def query(sql: String, parameters: Seq[String]): Vector[String | Null] = c.query(sql, parameters)
      def begin(): Unit                    = c.begin()
      override def beginReadOnly(): Unit   = c.beginReadOnly()
      def commit(): Unit                   = c.commit()
      def rollback(): Unit                 = c.rollback()
      override def serverVersion: Int      = c.serverVersion
      def release(b: Boolean): Unit =
        released += 1
        if b then broken += 1
        c.release(b)
  def open: Int = leased - released

object Conformance:

  def roots = Seq(Reflection.of[CMaker], Reflection.of[CProduct], Reflection.of[CCustomer], Reflection.of[COrder], Reflection.of[CNotice], Reflection.of[CTag], Reflection.of[CArticle], Reflection.of[CSample], Reflection.of[CBlob], Reflection.of[CStamp], Reflection.of[CKey], Reflection.of[CPlant])

  /** Runs the slice against `source` in `dialect` (14.4), in a freshly created schema, and reports each observation
    * through `out`. Each dialect has its golden file: the statement counts differ (a SQLite save is several steps).
    */
  def run(source: ConnectionSource, out: String => Unit, dialect: Dialect = Dialect.postgresql): Unit =
    val db = new Database(source, dialect = dialect)
    db.recreateSchema(roots*)
    def step(name: String)(body: => Unit): Unit =
      try body
      catch case t: Throwable => out(s"$name: FAILED ${t.getClass.getSimpleName}: ${t.getMessage}")

    // 1. insert
    var orderId: java.util.UUID = null
    var otherId: java.util.UUID = null
    step("insert"):
      db.session:
        val s      = Session.current
        val makers = Seq("Acme", "Globex").map { n => val m = CMaker(); m.name.set(n); s.save(m); m }
        val products = (1 to 10).map { i =>
          val p = CProduct(); p.name.set(s"product $i"); p.price.set(BigDecimal(i) + BigDecimal("0.99"))
          p.maker.set(Ref.of(makers(i % 2))); s.save(p); p
        }
        val c = CCustomer(); c.name.set("Ada"); c.phones.addAll(Seq("+49 1", "+49 2")); s.save(c)
        def order(lines: Int): COrder =
          val o = COrder(); o.customer.set(Ref.of(c))
          for i <- 0 until lines do
            val l = CLine(); l.product.set(Ref.of(products(i))); l.quantity.set(i + 1)
            if i == 0 then for (code, pc) <- Seq("A" -> 5, "B" -> 10) do
              val d = CDiscount(); d.code.set(code); d.percent.set(pc); l.discounts.add(d)
            o.lines.add(l)
          val sh = CShipment(); sh.carrier.set("DHL"); o.shipment.set(Some(sh))
          o
        val o = order(10); val p = order(2)
        val before = s.statementCount
        out(s"insert: saveAll ${s.saveAll(Seq(o, p))} roots in ${s.statementCount - before} statement(s); version ${o.version.get}; createdAt set ${o.createdAt.get.isAfter(Instant.EPOCH)}")
        orderId = o.id.get; otherId = p.id.get

    // 2. load on access, chunks, identity
    step("load"):
      db.session:
        val s = Session.current
        val o = s.get[COrder](orderId)
        val p = s.get[COrder](otherId)
        out(s"load: 2 roots in ${s.statementCount} statement(s); shipment ${o.shipment.get.map(_.carrier.get)}; lines loaded ${o.lines.isLoaded}")
        out(s"load: lines ${o.lines.snapshot.map(_.quantity.get).mkString(",")} after ${s.statementCount} statement(s); the other order's too: ${p.lines.isLoaded}")
        out(s"load: holder identity ${o.lines eq o.lines}; element identity ${o.lines(0) eq o.lines.snapshot.head}; a second access sends ${ { val n = s.statementCount; o.lines.size; s.statementCount - n } }")
        val names = o.lines.snapshot.map(_.product.get.get.name.get)
        out(s"load: products ${names.mkString(",")} after ${s.statementCount} statement(s) (chunks of 8)")
        out(s"load: discounts of line 0 ${o.lines(0).discounts.snapshot.map(d => d.code.get + "=" + d.percent.get).sorted.mkString(",")}; customer phones ${o.customer.get.get.phones.snapshot.mkString("|")}")
        out(s"load: one instance per id ${s.get[COrder](orderId) eq o}; statements ${s.statementCount}")

    // 3. edit and save, no-op save
    step("save"):
      db.session:
        val s = Session.current
        val o = s.get[COrder](orderId)
        o.lines(1).quantity.set(20)
        o.lines.removeAt(9)
        o.lines(0).discounts.remove(o.lines(0).discounts.snapshot.find(_.code.get == "A").get)
        val l = CLine(); l.product.set(o.lines(2).product.get); l.quantity.set(99); o.lines.add(l)
        o.note.set(Some("edited"))
        val before = s.statementCount
        out(s"save: changed ${s.save(o)} in ${s.statementCount - before} statement(s); version ${o.version.get}; again ${s.save(o)}")
      db.session:
        val s = Session.current
        val o = s.get[COrder](orderId)
        out(s"save: read back ${o.lines.snapshot.map(_.quantity.get).mkString(",")}; note ${o.note.get}; discounts ${o.lines(0).discounts.snapshot.map(_.code.get).mkString(",")}")

    // 4. stale
    step("stale"):
      val a = db.openSession(); val b = db.openSession()
      val oa = a.get[COrder](orderId); val ob = b.get[COrder](orderId)
      oa.note.set(Some("a")); ob.note.set(Some("b"))
      a.save(oa)
      try { b.save(ob); out("stale: second writer saved (wrong)") }
      catch case _: StaleAggregate => out(s"stale: the second writer gets StaleAggregate; version ${oa.version.get}")
      a.close(); b.close()

    // 5. a locking read in a transaction, rolled back
    step("transaction"):
      db.session:
        val s = Session.current
        val o = s.get[COrder](orderId)
        val v = o.version.get
        try
          s.transaction:
            val locked = s.get[COrder](orderId, lock = true)
            o.note.set(Some("rolled back")); s.save(o)
            out(s"transaction: locked the held instance ${locked eq o}; version inside ${o.version.get}")
            throw new IllegalStateException("abort")
        catch case e: IllegalStateException => out(s"transaction: ${e.getMessage}; version back to ${o.version.get == v}")
        s.transaction(s.save(o))
        out(s"transaction: committed; version ${o.version.get}")

    // 6. queries
    step("query"):
      db.session:
        val s = Session.current
        s.update[COrder].set(o => o.status := CStatus.Paid).where(o => o.note.isDefined).execute()
        val paid = s.query[COrder].where(o => o.status === CStatus.Paid).list
        out(s"query: paid ${paid.size}; count ${s.query[COrder].count}; lines loaded ${paid.head.lines.isLoaded}")
        val page = s.query[CProduct].orderBy(p => p.name.asc).page(4)
        out(s"query: first page ${page.items.map(_.name.get).mkString(",")}; more ${page.next.isDefined}")
        val n = s.query[CProduct].where(p => p.price > BigDecimal(5)).select(p => p.name.col).list
        out(s"query: projection ${n.sorted.mkString(",")}")
        // 1.1, D3: a window function, the same on both databases
        val w = s.query[CProduct].where(p => p.price > BigDecimal(5)).select(p => tuple(p.name.col, rowNumber.orderBy(p.price.desc)))
          .orderBy(_.price.desc).list
        out(s"query: window ${w.map((name, r) => s"$r=$name").mkString(",")}")

    // 1.1, WP6 (14.3): the owner pointer, kept by Property's containment hook on every runtime
    step("owner"):
      db.session:
        val s = Session.current
        val o = s.get[COrder](orderId)
        out(s"owner: set on load ${o.lines.snapshot.forall(_.order.get.exists(_ eq o))}")
        val l = CLine()
        var inBatch = false
        Property.batch { o.lines.add(l); inBatch = l.order.get.exists(_ eq o) }
        out(s"owner: set at add inside Property.batch $inBatch")
        o.lines.remove(l)
        out(s"owner: unset on remove ${l.order.get.isEmpty}")

    // 1.1, WP2: the fallback chain (D-I3), the exact-locale editor and query terms on every runtime
    step("i18n"):
      def in(l: String) = SessionScope(locale = Some(l))
      def notice(texts: (String, String)*): java.util.UUID =
        val id = db.sessionIn(in(texts.head._1)) { val n = CNotice(); n.text.set(texts.head._2); Session.current.save(n); n.id.get }
        for (l, t) <- texts.tail do db.sessionIn(in(l)) { val s = Session.current; val n = s.get[CNotice](id); n.text.set(t); s.save(n) }
        id
      def read(id: java.util.UUID, l: String) = db.sessionIn(in(l))(Session.current.get[CNotice](id).text.get)
      val both = notice("de" -> "Hallo", "en" -> "Hello")
      val fr   = notice("fr" -> "Bonjour")
      out(s"i18n: de-AT reads ${read(both, "de-AT")}; de reads ${read(both, "de")}; a value only in fr read in de-AT: ${read(fr, "de-AT")}")
      db.sessionIn(in("en")):
        val s = Session.current
        val n = s.get[CNotice](both)
        val v = n.version.get
        s.translations(n).set("text", "it", "Ciao")
        out(s"i18n: an edit of it alone saves ${s.save(n)}; version moved ${n.version.get == v + 1}; en still ${n.text.get}")
      db.sessionIn(in("en")):
        val s = Session.current
        val t = s.translations(s.get[CNotice](both))
        out(s"i18n: read back ${t.texts("text").toVector.sorted.map((l, x) => s"$l=$x").mkString(",")}")
        val de      = s.query[CNotice].where(c => c.text.in("de") === "Hallo").count
        val noIt    = s.query[CNotice].where(c => c.text.missing("it")).count
        out(s"i18n: in(de) = Hallo $de; missing(it) $noIt; exact Hello ${s.query[CNotice].where(c => c.text.exact === "Hello").count}")

    // 1.1, WP11: links written with the aggregate, loaded on access in chunks, the difference under the version, queried
    step("links"):
      val tags = db.session { val s = Session.current; Seq("red", "green", "blue").map { n => val g = CTag(); g.name.set(n); s.save(g); g.id.get } }
      def tag(i: Int) = Ref[CTag](tags(i))
      db.session:
        val s = Session.current
        for (title, ts) <- Seq("a" -> Seq(0, 1), "b" -> Seq(1), "c" -> Nil) do
          val a = CArticle(); a.title.set(title); ts.foreach(i => a.tags.add(tag(i))); s.save(a)
      db.session:
        val s   = Session.current
        val all = s.query[CArticle].orderBy(_.title.asc).list
        val n0  = s.statementCount
        val a   = all.head
        val loaded = a.tags.isLoaded
        val refs   = a.tags.snapshot
        out(s"links: loaded $loaded; on access statements ${s.statementCount - n0}; the chunk ${all.forall(_.tags.isLoaded)}; ${refs.map(_.get.name.get).sorted.mkString(",")}")
        val v = a.version.get
        a.tags.remove(tag(0)); a.tags.add(tag(2))
        val n1 = s.statementCount
        val ch = s.saveChanges(a)
        out(s"links: change ${ch.flatMap(_.properties.map(_.property)).mkString(",")}; version moved ${a.version.get == v + 1}; statements ${s.statementCount - n1}; again ${s.save(a)}")
      db.session:
        val s = Session.current
        def titles(q: Query[CArticle]) = q.orderBy(_.title.asc).list.map(_.title.get).mkString(",")
        out(s"links: includes blue ${titles(s.query[CArticle].where(_.tags.includesId(tags(2))))}; hasNone ${titles(s.query[CArticle].where(_.tags.hasNone))}; exists green ${titles(s.query[CArticle].where(a => exists(a.tags.each.get.name === "green")))}")
        try { s.delete(s.get[CTag](tags(1))); out("links: a linked tag deleted (wrong)") }
        catch case _: StillReferenced => out("links: a linked tag is StillReferenced")

    // 1.1, WP11b: an ordered list of references, its order kept through moves, removals and duplicates
    step("lists"):
      val tags = db.session(Session.current.query[CTag].list.map(t => t.name.get -> t.id.get).toMap)
      def tag(n: String) = Ref[CTag](tags(n))
      val id = db.session:
        val s = Session.current
        val a = CArticle(); a.title.set("ranked"); Seq("blue", "red", "green").foreach(n => a.ranking.add(tag(n)))
        val n0 = s.statementCount
        s.save(a)
        out(s"lists: insert statements ${s.statementCount - n0}")
        a.id.get
      def names(a: CArticle) = a.ranking.snapshot.map(_.get.name.get).mkString(",")
      db.session:
        val s = Session.current
        val a = s.get[CArticle](id)
        out(s"lists: stored ${names(a)}")
        a.ranking.move(0, 2); a.ranking.add(tag("red")); a.ranking.removeAt(0)
        val n1 = s.statementCount
        val ch = s.saveChanges(a)
        out(s"lists: change ${ch.flatMap(_.properties.map(_.property)).mkString(",")}; statements ${s.statementCount - n1}; again ${s.save(a)}")
      db.session:
        val s = Session.current
        out(s"lists: read back ${names(s.get[CArticle](id))}; includes red ${s.query[CArticle].where(_.ranking.includesId(tags("red"))).list.map(_.title.get).mkString(",")}")
    // 1.1, WP12b: a deferred value is not read with its row, read once on access, written only when set
    step("deferred"):
      val id = db.session:
        val b = CBlob(); b.name.set("b"); b.data.set(Deferred.of(Array[Byte](0, 1, 127, -128, -1))); Session.current.save(b); b.id.get
      db.session:
        val s  = Session.current
        val b  = s.get[CBlob](id)
        val n0 = s.statementCount
        val loaded = b.data.get.isLoaded
        val bytes  = b.data.get.get.mkString(",")
        b.data.get.get
        out(s"deferred: loaded $loaded; read $bytes in ${s.statementCount - n0}; again ${s.save(b)}")
        b.name.set("c")
        val renamed = s.saveChanges(b).flatMap(_.properties.map(_.property)).mkString(",")
        b.data.set(Deferred.of(Array[Byte](9)))
        val set = s.saveChanges(b).flatMap(_.properties.map(_.property)).mkString(",")
        out(s"deferred: rename changes $renamed; set changes $set")
      db.session(out(s"deferred: read back ${Session.current.get[CBlob](id).data.get.get.mkString(",")}"))

    // 1.1, WP13: a violated unique key is named, on every database; sized columns round-trip
    step("keys"):
      def key(code: String): Unit = db.session:
        val k = CKey(); k.code.set(code); k.short.set("abcdefgh"); k.amount.set(BigDecimal("1234.56")); Session.current.save(k)
      key("a")
      val violated = try { key("a"); "none" } catch case e: UniqueViolation => e.constraint
      val back     = db.session(Session.current.query[CKey].list.head)
      out(s"keys: violated $violated; short ${back.short.get}; amount ${back.amount.get}")

    // 1.1, WP14: lifecycle callbacks before a save and after a load
    step("callbacks"):
      val id = db.session:
        val c = CStamp(); c.title.set("Hello"); Session.current.save(c); c.id.get
      db.session:
        val s = Session.current
        val c = s.get[CStamp](id)
        val loaded = c.loaded
        val again  = s.save(c)
        c.title.set("World"); s.save(c)
        out(s"callbacks: loaded $loaded; key ${c.key.get}; unchanged saves $again; saves ${c.saves.get}")

    // 1.1, WP15: a locking query and a locking load; the locks, then the load
    step("locks"):
      db.session:
        val s = Session.current
        val refused = try { s.query[COrder].forUpdate.list; "no" } catch case _: IllegalStateException => "yes"
        s.transaction:
          val n0    = s.statementCount
          val taken = s.query[COrder].where(o => o.id === orderId).limit(1).skipLocked.list
          val n1    = s.statementCount
          val again = s.query[COrder].where(o => o.id === orderId).forUpdate.list
          val n2    = s.statementCount
          val found = s.find[COrder](orderId, LockWait.NoWait)
          out(s"locks: outside a transaction refused $refused; took ${taken.size} in ${n1 - n0}; again in ${n2 - n1}, " +
            s"the same instance ${again.head eq taken.head}; noWait finds ${found.exists(_ eq taken.head)}")

    // 1.1, WP5 (P4-F6): one leased connection per transaction, released on success and on failure
    step("leases"):
      val counting = new CountingSource(source)
      val ldb      = new Database(counting, dialect = dialect)
      val ok = ldb.session:
        val s = Session.current
        s.transaction:
          val o = s.get[COrder](orderId)
          val n = s.query[COrder].count
          o.lines.size
          (counting.leased, counting.open, n > 0)
      val afterOk = (counting.leased, counting.open)
      val failed = try
        ldb.session:
          val s = Session.current
          s.transaction:
            s.get[COrder](orderId).lines.size
            throw new IllegalStateException("abort")
        "no"
      catch case _: IllegalStateException => "yes"
      out(s"leases: a transaction of three statements on ${ok._1} lease(s), open inside ${ok._2}, after ${afterOk._2}; " +
        s"a failed one thrown $failed, on ${counting.leased - afterOk._1} lease(s), open after ${counting.open}")

    // 1.1, WP12: round trips of the new codecs, the converter's stored form, a query on each kind
    step("codecs"):
      val at = java.time.LocalDateTime.of(2026, 12, 8, 9, 30, 15, 123456000)
      val id = db.session:
        val c = CSample(); c.at.set(at); c.time.set(java.time.LocalTime.of(23, 59, 58)); c.amount.set(new java.math.BigDecimal("1234567890.0123456789"))
        c.bytes.set(Array[Byte](0, 1, 127, -128, -1)); c.doc.set("""{"a": [1, {"b": null}]}"""); c.secret.set("sesame"); c.cache = "x"
        Session.current.save(c); c.id.get
      db.session:
        val s = Session.current
        val c = s.get[CSample](id)
        out(s"codecs: at ${c.at.get}; time ${c.time.get}; amount ${c.amount.get.toPlainString}; bytes ${c.bytes.get.mkString(",")}")
        out(s"codecs: doc ${com.anjunar.scalaee.json.Json.parse(c.doc.get).render}; secret ${c.secret.get}; label ${c.label}; cache '${c.cache}'; unchanged saves ${s.save(c)}")
        val stored = s.rows(sql"select secret from c_sample").map(r => r.fields.collectFirst { case ("secret", com.anjunar.scalaee.json.Json.Str(v)) => v }.getOrElse("?"))
        val found = Seq(
          s.query[CSample].where(_.at === at).count, s.query[CSample].where(_.time > java.time.LocalTime.NOON).count,
          s.query[CSample].where(_.amount === new java.math.BigDecimal("1234567890.0123456789")).count,
          s.query[CSample].where(_.bytes === Array[Byte](0, 1, 127, -128, -1)).count, s.query[CSample].where(_.secret === "sesame").count)
        out(s"codecs: stored secret ${stored.mkString}; queries ${found.mkString(",")}")

    // 2.1 (8.1.1): two spaces of a tenant, the read mode across them, what is refused
    step("spaces"):
      val (g, h) = (new java.util.UUID(1, 1), new java.util.UUID(2, 2))
      def in(space: java.util.UUID) = SessionScope(tenant = Some("t"), space = Some(space))
      def plant(name: String, parent: Option[java.util.UUID] = None)(using s: Session): java.util.UUID =
        val p = CPlant(); p.name.set(name); parent.foreach(x => p.parent.set(Ref(x)))
        val l = CLeaf(); l.colour.set(s"$name's green"); p.leaves.add(l); s.save(p); p.id.get
      val names = (s: Session) => s.query[CPlant].orderBy(_.name.asc).orderBy(_.id.asc).list.map(_.name.get).mkString(",")
      val rose  = db.sessionIn(in(g)) { plant("rose") }
      db.sessionIn(in(h)) { plant("rose"); plant("tulip") }
      db.sessionIn(SessionScope(tenant = Some("u"), space = Some(g))) { plant("fern") }
      def refused(work: => Any): String = try { work; "no" } catch { case _: IllegalStateException => "yes"; case _: UniqueViolation => "unique"; case _: DatabaseError => "key" }
      out(s"spaces: one ${db.sessionIn(in(g))(names(Session.current))}; the other ${db.sessionIn(in(h))(names(Session.current))}; " +
        s"found there ${db.sessionIn(in(h))(Session.current.find[CPlant](rose).isDefined)}")
      out(s"spaces: a second rose ${refused(db.sessionIn(in(g)) { plant("rose") })}; a parent of the other ${refused(db.sessionIn(in(h)) { plant("moss", Some(rose)) })}; " +
        s"none named ${refused(db.sessionIn(SessionScope(tenant = Some("t")))(names(Session.current)))}")
      db.sessionIn(SessionScope.everySpace("t")):
        val s = Session.current
        val p = s.get[CPlant](rose)
        val each = s.query[CPlant].select(x => tuple(x.space, count)).groupBy(_.space).list.sortBy(_._1.toString).map((x, n) => s"${x.getMostSignificantBits}:$n")
        val raw  = s.rows(sql"select count(*) as n from c_leaf".from[CPlant]).head.render
        out(s"spaces: every one ${names(s)}; ${each.mkString(",")}; leaves ${p.leaves.snapshot.map(_.colour.get).mkString(",")} in ${s.spaceOf(p) == Some(g)}; " +
          s"by hand $raw; saving refused ${refused { p.name.set("x"); s.save(p) }}")

    // 7. rules: LoadInBatch, NotLoaded after close, delete
    step("rules"):
      val s = db.openSession()
      val o = s.get[COrder](otherId)
      try { Property.batch(o.lines.size); out("rules: loaded inside a batch (wrong)") }
      catch case _: LoadInBatch => out(s"rules: LoadInBatch inside Property.batch; still not loaded ${!o.lines.isLoaded}")
      s.close()
      try { o.lines.size; out("rules: loaded after close (wrong)") }
      catch case _: NotLoaded => out("rules: NotLoaded after close")
      db.session:
        val s2 = Session.current
        s2.delete(s2.get[COrder](otherId))
        out(s"rules: deleted; find ${s2.find[COrder](otherId)}")
