package com.anjunar.scalaee.orm.poc

import com.anjunar.scalaee.orm.*
import com.anjunar.scalaee.property.Property

// F-C4-11 (docs/fc411/report.md): a file's chunks written in one transaction with `session.insert`.

@Table("fc411_chunk")
final class Fc411Chunk extends Root:
  val seq  = Property(0)
  val data = Property(Option.empty[Array[Byte]])
