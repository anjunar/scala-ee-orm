package com.anjunar.scalaee.orm.policy

import scala.collection.mutable

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.orm.core.{Codec, EntityMapping, Mapping, Statements}
import com.anjunar.scalaee.orm.core.Mapping.quote
import com.anjunar.scalaee.property.path.PathStep
import com.anjunar.scalaee.property.policy.{Condition, ReferenceSupport}
import com.anjunar.scalaee.reflection.{ClassDescriptor, Reflection, TypeToken}

/** The ORM's `Ref` declared to Property Policy as a reference wrapper (policy 5.8, XR-PP2): `get` is the dereferencing
  * step, and the target is answered only when the reference holds it; nothing is loaded.
  */
object OrmReferences extends ReferenceSupport:
  private val refName = "com.anjunar.scalaee.orm.Ref"
  def isReference(cls: ClassDescriptor[?]): Boolean = cls.fullName == refName
  def dereference: String                           = "get"
  def target(reference: AnyRef): AnyRef | Null = reference match
    case r: Ref[?] if r.isLoaded => r.get.asInstanceOf[AnyRef]
    case _                       => null

/** A policy's conditions as predicates of the ORM's queries (policy 9.2 to 9.4, XR-PP2).
  *
  * Each node becomes SQL that is true or false on every row, never unknown: `OwnerIs` compares the owner path's column
  * with the principal; `Shared` is the meaning of 9.2 over the store of `PolicySharings` (an `exists` for a stored
  * sharing that is for everyone or names the viewer, and for a public setting a `not exists` for none stored), with the
  * row's owner present; `And`, `Or`, `Not` and the constants as they are. An owner path is resolved over the ORM's
  * mapping of the root by its members' names: a column ends it; a reference followed by `get` and `id` is its foreign
  * key, without a join (5.8); a reference followed by more, or an owned to-one entity, a scalar subquery. An `Opaque`
  * part is refused: a consumer passes an exact condition or its `strict` form (9.2).
  */
object PolicyConditions:
  /** `condition` on the rows of the query's root `T`: `s.query[User].withPred(PolicyConditions.pred(c))`. */
  def pred[T <: Root](condition: Condition[T])(using s: Session, t: TypeToken[T]): Pred =
    Pred.Raw(fragment(s.db.mappingOf(Reflection.of[T]), "r", condition))

  /** `condition`, whose paths start at a type mapped by `root` (the ORM's class, or one with the same member names). */
  def pred(root: EntityMapping, condition: Condition[?]): Pred = Pred.Raw(fragment(root, "r", condition))

  /** A query of `T` restricted to the rows on which `condition` holds (9.3). */
  def where[T <: Root](query: Query[T], condition: Condition[T])(using Session, TypeToken[T]): Query[T] =
    query.withPred(pred(condition))

  /** `value` where `condition` holds, else NULL (9.3 point 2): a masked expression for ordering or projecting. */
  def masked[V](root: EntityMapping, condition: Condition[?], value: Fragment, sqlType: String): Expr[V] =
    val c = fragment(root, "r", condition)
    rawExpr[V](concat(Fragment(Seq("case when "), Nil), c, Fragment(Seq(" then "), Nil), value, Fragment(Seq(" end"), Nil)), sqlType)

  /** Fragments one after the other: each one's last text joined with the next one's first. */
  private def concat(fs: Fragment*): Fragment =
    fs.reduce((a, b) => Fragment(a.parts.init ++ ((a.parts.last + b.parts.head) +: b.parts.tail), a.args ++ b.args))

  /** The SQL of `condition` over the row at `alias` of `root`'s table, with its parameters. */
  def fragment(root: EntityMapping, alias: String, condition: Condition[?]): Fragment =
    val b = new FragmentBuilder
    node(b, root, alias, condition.asInstanceOf[Condition[Any]])
    b.result()

  private val sharingTable = quote("policy_sharing")

  private def node(b: FragmentBuilder, root: EntityMapping, alias: String, c: Condition[Any]): Unit = c match
    case Condition.Always() => b.text("true")
    case Condition.Never()  => b.text("false")
    case Condition.OwnerIs(owner, principal) =>
      val (o, sqlType) = ownerOf(b, root, alias, owner.steps.toList)
      b.text(s"coalesce($o = "); b.arg(principal); b.text(s"::$sqlType, false)")
    case Condition.Shared(owner, setting, viewer) =>
      val (o, _) = ownerOf(b, root, alias, owner.steps.toList)
      val ps     = b.alias("ps")
      def stored(): Unit =
        b.text(s"select 1 from $sharingTable $ps where $ps.${quote("owner")} = $o and $ps.${quote("setting")} = ")
        b.arg(setting.name); b.text("::text")
      b.text(s"($o is not null and (exists (")
      stored()
      viewer match
        case None    => b.text(s" and $ps.${quote("everyone")})")
        case Some(v) =>
          b.text(s" and ($ps.${quote("everyone")} or coalesce("); b.arg(v); b.text(s"::uuid = any($ps.${quote("principals")}), false)))")
      if setting.public then
        b.text(" or not exists (")
        stored()
        b.text(")")
      b.text("))")
    case Condition.And(parts) => junction(b, root, alias, parts, " and ")
    case Condition.Or(parts)  => junction(b, root, alias, parts, " or ")
    case Condition.Not(part) =>
      b.text("not ("); node(b, root, alias, part); b.text(")")
    case Condition.Opaque(rule) =>
      throw new IllegalArgumentException(s"[scala-ee-orm-policy] an opaque condition ($rule) has no SQL; pass its strict form (policy 9.2)")

  private def junction(b: FragmentBuilder, root: EntityMapping, alias: String, parts: Seq[Condition[Any]], op: String): Unit =
    b.text("(")
    parts.zipWithIndex.foreach { (p, i) => if i > 0 then b.text(op); node(b, root, alias, p) }
    b.text(")")

  /** The SQL of an owner path from the row at `alias` of `m`, and its column's SQL type. */
  private def ownerOf(b: FragmentBuilder, m: EntityMapping, alias: String, steps: List[PathStep],
                      via: Vector[String] = Vector.empty): (String, String) =
    def fail(why: String) = throw new MappingException(s"policy owner path at ${m.descriptor.name}: $why")
    steps match
      case PathStep.Member(n) :: rest =>
        val name = (via :+ n).mkString(".")
        m.columns.find(_.name == name) match
          case Some(col) =>
            reference(col.codec) match
              case Some(target) if rest.headOption.contains(PathStep.Member("get")) =>
                rest.tail match
                  case PathStep.Member("id") :: Nil => (s"$alias.${col.quoted}", "uuid") // the foreign key (5.8)
                  case more =>
                    val t = m.mapping.of(target)
                    val a = b.alias("po")
                    val (inner, tpe) = ownerOf(b, t, a, more)
                    (s"(select $inner from ${t.quotedTable} $a where $a.${t.id.quoted} = $alias.${col.quoted}${ofSpace(t, a)})", tpe)
              case Some(_) if rest == List(PathStep.Member("id")) =>
                (s"$alias.${col.quoted}", "uuid") // the reference's own id (`Ref.id`, 5.8): the foreign key
              case _ =>
                if rest.nonEmpty then fail(s"a step after the column ${col.column}")
                (s"$alias.${col.quoted}", col.codec.sqlType)
          case None =>
            m.collections.find(c => c.name == n && c.eager && via.isEmpty) match
              case Some(c) =>
                val e    = c.element
                val a    = b.alias("po")
                val more = if rest.headOption.contains(PathStep.Member("get")) then rest.tail else rest // Option's get
                val (inner, tpe) = ownerOf(b, e, a, more)
                (s"(select $inner from ${e.quotedTable} $a where $a.${quote(c.ownerColumn)} = $alias.${m.id.quoted}${ofSpace(e, a)})", tpe)
              case None =>
                if m.columns.exists(_.name.startsWith(name + ".")) then ownerOf(b, m, alias, rest, via :+ n) // @Embedded
                else fail(s"no mapped member $name")
      case Nil   => fail("ends at an entity, not at its id")
      case other => fail(s"${other.head} is not a step an owner path takes (policy 9.1)")

  /** A subquery's row is of the session's space, where its aggregate has one (8.1.1). */
  private def ofSpace(m: EntityMapping, alias: String): String = if m.spaceScoped then s" and ${Statements.inSpace(alias)}" else ""

  private def reference(c: Codec): Option[com.anjunar.scalaee.reflection.SymbolId] = c match
    case r: Codec.Reference => Some(r.target)
    case o: Codec.Optional  => reference(o.inner)
    case _                  => None

  /** Text with bound arguments, in the shape of a `sql"…"` fragment. */
  private final class FragmentBuilder:
    private val parts   = mutable.ArrayBuffer("")
    private val args    = mutable.ArrayBuffer.empty[Any]
    private var aliases = 0
    def text(s: String): Unit = parts(parts.size - 1) = parts.last + s
    def arg(v: Any): Unit = { args += v; parts += "" }
    def alias(prefix: String): String = { aliases += 1; s"${prefix}_$aliases" }
    def result(): Fragment = Fragment(parts.toVector, args.toVector)
