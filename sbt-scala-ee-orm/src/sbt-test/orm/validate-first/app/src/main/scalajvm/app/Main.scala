package app

import java.nio.file.{Files, Path}

object Main:
  def main(args: Array[String]): Unit =
    val _ = Files.writeString(Path.of("program-ran"), "")
