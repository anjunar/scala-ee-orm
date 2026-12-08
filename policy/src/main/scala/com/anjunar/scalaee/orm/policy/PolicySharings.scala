package com.anjunar.scalaee.orm.policy

import java.nio.charset.StandardCharsets
import java.util.UUID

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.{Property, SetProperty}
import com.anjunar.scalaee.property.policy.{FactLoader, Sharing, SharingKey}
import com.anjunar.scalaee.reflection.Reflection

/** One stored sharing of Property Policy (policy 8.1, 8.3; XR-PP2): an owner's decision for one managed setting. The id
  * is derived from the owner and the setting's name (`PolicySharings.idOf`), so there is at most one row per owner and
  * setting without a unique constraint of its own, and a question is answered by primary key. Not tenant-scoped: owners
  * are client-assigned UUIDs, unique across tenants, and a question names the owner (8.1).
  */
@Table("policy_sharing")
final class SharingRow extends Root:
  @Index val owner = Property(new UUID(0L, 0L))
  val setting      = Property("")
  val everyone     = Property(false)
  val principals   = SetProperty[UUID]()            // uuid[] (3.4)

/** The ORM's store of sharings (policy 8.3): the loader of the fact `sharing` and the writes an owner's settings page
  * and the deletion of a principal need.
  */
object PolicySharings:
  /** The row id of an owner's sharing of `setting`: an RFC 4122 name-based (version 3) UUID of `owner` and the name, the
    * same on every platform.
    */
  def idOf(owner: UUID, setting: String): UUID = Md5.nameUuid(s"scala-ee-orm-policy:$owner:$setting".getBytes(StandardCharsets.UTF_8))

  /** The loader of the vocabulary's fact `sharing`: every question of one `prepare` in one statement, by primary key
    * (policy 7.1, XR-PP2). A question without a row has no answer: the owner has not decided.
    */
  def loader(using s: Session): FactLoader[SharingKey[UUID], Sharing[UUID]] = new FactLoader[SharingKey[UUID], Sharing[UUID]]:
    def load(questions: Set[SharingKey[UUID]]): Map[SharingKey[UUID], Sharing[UUID]] =
      if questions.isEmpty then Map.empty
      else
        val byId  = questions.iterator.map(q => idOf(q.owner, q.setting) -> q).toMap
        val found = s.findAll(Reflection.of[SharingRow], byId.keys.toSeq)
        found.iterator.map { (id, r) =>
          val row = r.asInstanceOf[SharingRow]
          byId(id) -> Sharing(row.everyone.get, row.principals.iterator.toSet)
        }.toMap

  /** Stores the owner's decision for `setting`, replacing the one before (8.4: only the owner changes it; the caller
    * checks that with the policy's description).
    */
  def share(owner: UUID, setting: String, sharing: Sharing[UUID])(using s: Session): Unit =
    val id  = idOf(owner, setting)
    val row = s.find[SharingRow](id).getOrElse {
      val r = SharingRow(); r.id.set(id); r.owner.set(owner); r.setting.set(setting); r
    }
    row.everyone.set(sharing.everyone)
    val now = row.principals.iterator.toSet
    for p <- now diff sharing.principals do row.principals.remove(p)
    for p <- sharing.principals diff now do row.principals.add(p)
    s.save(row)

  /** Forgets the owner's decision for `setting`: the setting's default applies again. */
  def unshare(owner: UUID, setting: String)(using s: Session): Unit =
    s.find[SharingRow](idOf(owner, setting)).foreach(s.delete)

  /** Removes a principal from every sharing that names it (8.3), as when the principal's account is deleted. Answers
    * how many sharings changed. Two statements: the sharings that name it, then one save of them all.
    */
  def removePrincipal(principal: UUID)(using s: Session): Int =
    val rows = s.query[SharingRow].withPred(raw(sql"${principal.toString}::uuid = any(r.principals)")).list
    for r <- rows do r.principals.remove(principal)
    s.saveAll(rows)

  /** Forgets every decision of an owner, as when the owner is deleted. Answers how many. */
  def removeOwner(owner: UUID)(using s: Session): Int =
    s.deleteMatching[SharingRow](raw(sql"r.owner = ${owner.toString}::uuid"))
