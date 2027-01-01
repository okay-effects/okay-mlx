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

  test("the last Answer line is what counts, whole; its emphasis and a thousands' comma do not"):
    assertEquals(Against.right("12 * 10 + 3 = 123\n\n**Answer: 213**", Vector("123")), Some(false))
    assertEquals(Against.right("213? No.\nAnswer: 213\nAnswer: **123**.", Vector("123")), Some(true))
    assertEquals(Against.right("**Answer:** 1,296", Vector("1296")), Some(true))
    assertEquals(Against.right("Answer: 1234", Vector("123")), Some(false))
    assertEquals(Against.right("Answer: \u2212181", Vector("-181")), Some(true))
    assertEquals(Against.right("Answer: 1,234,567", Vector("1234567")), Some(true))
    assertEquals(Against.right("Answer: [1, 9]", Vector("[1, 9]")), Some(true))
    assertEquals(Against.right("x = **8**", Vector("x = 8")), Some(true))
