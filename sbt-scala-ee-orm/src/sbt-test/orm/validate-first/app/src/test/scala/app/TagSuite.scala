package app

import java.nio.file.{Files, Path}

class TagSuite extends munit.FunSuite:
  test("leaves a file"):
    val _ = Files.writeString(Path.of("test-ran"), "")
