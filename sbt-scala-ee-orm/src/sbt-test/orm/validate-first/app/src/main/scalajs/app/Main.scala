package app

import scala.scalajs.js

object Main:
  def main(args: Array[String]): Unit =
    val _ = js.Dynamic.global.require("fs").writeFileSync("program-ran", "")
