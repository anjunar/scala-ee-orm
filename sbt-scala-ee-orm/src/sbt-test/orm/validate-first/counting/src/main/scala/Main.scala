package com.anjunar.scalaee.orm.validator

import java.nio.file.{Files, Path, StandardOpenOption}

object Main:
  def main(args: Array[String]): Unit =
    val _ = Files.writeString(Path.of("runs"), "run\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND)
