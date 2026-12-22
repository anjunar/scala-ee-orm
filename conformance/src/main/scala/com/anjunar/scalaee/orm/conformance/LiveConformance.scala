package com.anjunar.scalaee.orm.conformance

import java.util.UUID

import scala.concurrent.duration.*

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.Background
import com.anjunar.scalaee.orm.spi.{ConnectionSource, Dialect, Waits}

/** Live queries on every runtime (docs/ARCHITECTURE.md 8.5), after [[Conformance.run]] in its schema. A step works as a
  * request would, on a turn of its own; what a live query shows afterwards is waited for without blocking, since on
  * JavaScript nothing may.
  */
object LiveConformance:
  /** Calls `done` when it is over; the lines that belong to `conformance/golden.txt` go to `out`. */
  def run(source: ConnectionSource, out: String => Unit, dialect: Dialect = Dialect.postgresql)(done: () => Unit): Unit =
    val db = new Database(source, dialect = dialect)
    db.liveSettings = LiveSettings(report = t => out(s"live: FAILED ${t.getClass.getSimpleName}: ${t.getMessage}"))

    @volatile var titles = ""
    @volatile var tags   = ""
    var all, one: LiveQuery = null
    var x, y: UUID          = null

    def tag(name: String)(using s: Session): Ref[CTag] = Ref.of(s.query[CTag].where(_.name === name).list.head)
    def article(title: String, tags: String*)(using s: Session): UUID =
      val a = CArticle(); a.title.set(title); tags.foreach(t => a.tags.add(tag(t))); s.save(a); a.id.get
    def edit(id: UUID)(change: Session ?=> CArticle => Unit)(using s: Session): Unit =
      val a = s.get[CArticle](id); change(a); s.save(a): Unit

    follow(out, done,
      Step("two queries", db.session { x = article("live a", "red"); y = article("live b") }, true, ""),
      Step("the first run", {
        all = db.live { titles = Session.current.query[CArticle].where(_.title.like("live%")).orderBy(_.title.asc).list.map(_.title.get).mkString(",") }
        one = db.live { tags = Session.current.get[CArticle](x).tags.snapshot.map(_.get.name.get).sorted.mkString(",") }
      }, all.runs == 1 && one.runs == 1, s"live: shows $titles; tags of the first $tags"),
      Step("an insert", db.session { article("live c"): Unit }, titles.endsWith("live c"), s"live: an insert shows $titles"),
      Step("another aggregate", db.session(edit(y)(_.title.set("live bb"))), titles.contains("live bb"), s"live: an update shows $titles"),
      Rest("the query by id", (), s"live: the query by an id slept through both ${one.runs == 1}"),
      Step("a link", db.session(edit(x)(_.tags.add(tag("green")))), tags.contains("green"), s"live: a link shows $tags"),
      Rest("a rollback",
        db.session(try Session.current.transaction { article("live no"); throw new IllegalStateException("no") } catch case _: IllegalStateException => ()),
        s"live: a rollback shows $titles"),
      Step("a transaction", db.session(Session.current.transaction { article("live d"); edit(y)(_.title.set("live b")) }),
        titles.endsWith("live d"), s"live: a transaction shows $titles"),
      Step("a bulk update", db.session { Session.current.update[CArticle].set(_.title := "live z").where(_.title === "live d").execute(): Unit },
        titles.endsWith("live z"), s"live: a bulk update shows $titles"),
      Step("a delete", db.session { val s = Session.current; s.delete(s.get[CArticle](y)) }, !titles.contains("live b"), s"live: a delete shows $titles"),
      Rest("closed", { all.close(); one.close(); db.session(article("live late"): Unit) }, s"live: closed, it still shows $titles")
    )

  /** `work`, then waiting until `reached`, then `says` (nothing where it is empty). */
  final class Step(val what: String, work: => Unit, reached: => Boolean, says: => String):
    def begin(): Unit    = work
    def there: Boolean   = reached
    def line: String     = says

  /** `work`, then a while in which a run that nobody needs would come, then `says`. */
  private def Rest(what: String, work: => Unit, says: => String): Step =
    var from = 0L
    new Step(what, { work; from = System.nanoTime() }, System.nanoTime() - from > 200.millis.toNanos, says)

  def follow(out: String => Unit, done: () => Unit, steps: Step*): Unit = steps.headOption match
    case None => done()
    case Some(step) =>
      def next(): Unit = follow(out, done, steps.tail*)
      def wait(until: Long): Unit =
        if step.there then
          if step.line.nonEmpty then out(step.line)
          next()
        else if System.nanoTime() > until then
          out(s"live: ${step.what}: FAILED, not there after 10 s")
          next()
        else Background.after(10.millis)(() => wait(until))
      Background.after(Duration.Zero)(() => Waits.start { () =>
        try
          step.begin()
          wait(System.nanoTime() + 10.seconds.toNanos)
        catch case t: Throwable =>
          out(s"live: ${step.what}: FAILED ${t.getClass.getSimpleName}: ${t.getMessage}")
          next()
      })
