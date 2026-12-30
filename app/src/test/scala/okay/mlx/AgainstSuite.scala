package okay.mlx

/** `Against`'s own words: the questions read, an answer judged; the swap of experts is mlx-scala's */
class AgainstSuite extends munit.FunSuite:
  test("questions with and without what to look for"):
    assertEquals(Against.questions("""[{"q": "2+2?", "expect": ["4", "four"]}, {"q": "why?"}]"""),
      Vector("2+2?" -> Vector("4", "four"), "why?" -> Vector.empty))

  test("any of the words is right, none is wrong, nothing to look for is not judged"):
    assertEquals(Against.right("It is four.", Vector("4", "four")), Some(true))
    assertEquals(Against.right("It is five.", Vector("4", "four")), Some(false))
    assertEquals(Against.right("It is five.", Vector.empty), None)
