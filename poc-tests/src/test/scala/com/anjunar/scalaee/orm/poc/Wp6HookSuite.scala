package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.property.{Containment, ListProperty, Property, SetProperty}

/** WP6's precondition (XR-O5, Property 1.1 48e492c): the containment hook fires at the mutation itself, also inside
  * `Property.batch`, not at the batch's end; `@Owner` is right the moment an element is added or removed.
  */
class Wp6HookSuite extends munit.FunSuite:

  private final class Recorder(log: scala.collection.mutable.ArrayBuffer[String]) extends Containment[String]:
    def left(e: String): Unit    = log += s"-$e"
    def entered(e: String): Unit = log += s"+$e"

  test("inside Property.batch the hook fires at each mutation, before the next statement of the batch"):
    val log  = scala.collection.mutable.ArrayBuffer.empty[String]
    val list = ListProperty[String]()
    val set  = SetProperty[String]()
    val one  = Property[Option[String]](None)
    list.containment(new Recorder(log))
    set.containment(new Recorder(log))
    one.containment(new Containment[Option[String]]:
      def left(e: Option[String]): Unit    = e.foreach(x => log += s"-$x")
      def entered(e: Option[String]): Unit = e.foreach(x => log += s"+$x")
    )
    var seen = Vector.empty[List[String]]
    Property.batch {
      list.add("a")
      seen :+= log.toList
      set.add("b")
      seen :+= log.toList
      list.removeAt(0)
      seen :+= log.toList
      one.set(Some("c"))
      seen :+= log.toList
    }
    assertEquals(seen, Vector(List("+a"), List("+a", "+b"), List("+a", "+b", "-a"), List("+a", "+b", "-a", "+c")))
    assertEquals(log.toList, List("+a", "+b", "-a", "+c"), "nothing more at the batch's end")
