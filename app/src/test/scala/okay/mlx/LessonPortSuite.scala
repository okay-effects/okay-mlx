package okay.mlx

import okay.effects.json.Json

/** THE LESSON PORT: constraints from lessons become masks on generation (specs/decode-port-lessons.md).
 * Tests the port's logic without a model: forbidden tokens are masked, allowed tokens are returned. */
class LessonPortSuite extends munit.FunSuite:

  // A simple tokenizer for testing: each character is a token, plus a few special tokens.
  // Token 0: <pad>, 1: <eos>, 2: "a", 3: "b", 4: "c", 5: "class", 6: "hook"
  val testTokenizer: Vocab = new Vocab:
    def size: Int = 7
    def encode(text: String): Array[Int] =
      if text == "class" then Array(5)
      else if text == "hook" then Array(6)
      else text.toArray.flatMap {
        case 'a' => Array(2)
        case 'b' => Array(3)
        case 'c' => Array(4)
        case _ => Array.empty[Int]
      }

  test("LessonPort: no constraints — any token allowed"):
    val port = LessonPort(Vector.empty, testTokenizer)
    assertEquals(port.allowed, None)  // None means any token

  test("LessonPort: one constraint — forbidden token is masked"):
    val constraints = Vector(ForbiddenTokens("L1", Set(5)))  // forbid token 5 ("class")
    val port = LessonPort(constraints, testTokenizer)
    val allowed = port.allowed
    assert(allowed.nonEmpty)
    val allowedSet = allowed.get.toSet
    assert(!allowedSet.contains(5), "token 5 should be forbidden")
    assert(allowedSet.contains(2), "token 2 should be allowed")
    assert(allowedSet.contains(6), "token 6 should be allowed")

  test("LessonPort: multiple constraints — intersection of allowed"):
    val constraints = Vector(
      ForbiddenTokens("L1", Set(5)),  // forbid "class"
      ForbiddenTokens("L2", Set(6))   // forbid "hook"
    )
    val port = LessonPort(constraints, testTokenizer)
    val allowed = port.allowed
    assert(allowed.nonEmpty)
    val allowedSet = allowed.get.toSet
    assert(!allowedSet.contains(5), "token 5 should be forbidden")
    assert(!allowedSet.contains(6), "token 6 should be forbidden")
    assert(allowedSet.contains(2), "token 2 should be allowed")

  test("LessonPort: took keeps no state for a single-token constraint"):
    val port = LessonPort(Vector(ForbiddenTokens("L1", Set(5))), testTokenizer)
    port.took(2)
    port.took(3)
    val allowed = port.allowed
    assert(allowed.nonEmpty)
    assert(!allowed.get.toSet.contains(5))

  test("LessonPort: a forbidden sequence is stopped at the token that would complete it"):
    val port = LessonPort(Vector(ForbiddenSequence("L1", Vector(3, 2))), testTokenizer)  // "ba"
    assertEquals(port.allowed, None, "nothing forbidden before the sequence starts")
    port.took(3)                                                     // "b"
    assertEquals(port.allowed.map(_.toSet.contains(2)), Some(false), "a would complete ba")
    assert(port.allowed.get.toSet.contains(4), "another token is still allowed")
    port.took(4)                                                     // "bc": the prefix is broken
    assertEquals(port.allowed, None)
    port.took(3)                                                     // "b" again: the suffix is a prefix
    assertEquals(port.allowed.map(_.toSet.contains(2)), Some(false))
    port.took(3); port.took(3)                                        // "bb b": still ends with b
    assertEquals(port.allowed.map(_.toSet.contains(2)), Some(false))

  test("LessonPort: a sequence overlaps itself, and a one-token sequence is a token"):
    val twice = LessonPort(Vector(ForbiddenSequence("L1", Vector(2, 2))), testTokenizer)  // "aa"
    twice.took(3); twice.took(2)                                      // "ba": ends with a
    assertEquals(twice.allowed.map(_.toSet.contains(2)), Some(false), "a would complete aa")
    val one = LessonPort(Vector(ForbiddenSequence("L1", Vector(2))), testTokenizer)
    assertEquals(one.allowed.map(_.toSet.contains(2)), Some(false))
    assertEquals(one.allowed.map(_.toSet.contains(3)), Some(true))

  test("LessonPort: a longer sequence keeps its prefix allowed until the last token"):
    val port = LessonPort(Vector(ForbiddenSequence("L1", Vector(3, 4, 2))), testTokenizer)  // "bca"
    port.took(3)
    assert(port.allowed.isEmpty || port.allowed.get.toSet.contains(4), "c may continue the prefix")
    port.took(4)
    assertEquals(port.allowed.map(_.toSet.contains(2)), Some(false), "a would complete bca")

  test("LessonConstraint: parse forbidden_tokens from JSON"):
    val json = Json.obj(
      "kind" -> Json.Str("forbidden_tokens"),
      "lessonId" -> Json.Str("L1"),
      "tokens" -> Json.Arr(Vector(Json.num(5), Json.num(6)))
    )
    val constraint = LessonConstraint.of(json, testTokenizer)
    assert(constraint.nonEmpty)
    constraint match
      case Some(ForbiddenTokens(id, tokenIds)) =>
        assertEquals(id, "L1")
        assertEquals(tokenIds, Set(5, 6))
      case _ => fail("expected ForbiddenTokens")

  test("LessonConstraint: forbidden_text is the whole sequence, so a word spelled in pieces is stopped"):
    val json = Json.obj(
      "kind" -> Json.Str("forbidden_text"),
      "lessonId" -> Json.Str("L2"),
      "text" -> Json.Str("ba")
    )
    assertEquals(LessonConstraint.of(json, testTokenizer), Some(ForbiddenSequence("L2", Vector(3, 2))))

  test("LessonConstraint: parse forbidden_sequence from JSON"):
    val json = Json.obj(
      "kind" -> Json.Str("forbidden_sequence"),
      "lessonId" -> Json.Str("L3"),
      "tokens" -> Json.Arr(Vector(Json.num(3), Json.num(2)))
    )
    assertEquals(LessonConstraint.of(json, testTokenizer), Some(ForbiddenSequence("L3", Vector(3, 2))))

  test("LessonConstraint: fromLesson — parse constraints field"):
    val lessonJson = Json.obj(
      "id" -> Json.Str("L1"),
      "constraints" -> Json.Arr(Vector(
        Json.obj(
          "kind" -> Json.Str("forbidden_tokens"),
          "lessonId" -> Json.Str("L1"),
          "tokens" -> Json.Arr(Vector(Json.num(5)))
        )
      ))
    )
    val constraints = LessonConstraint.fromLesson(lessonJson, testTokenizer)
    assertEquals(constraints.length, 1)
    constraints.head match
      case ForbiddenTokens(id, tokenIds) =>
        assertEquals(id, "L1")
        assertEquals(tokenIds, Set(5))
      case _ => fail("expected ForbiddenTokens")

  test("LessonConstraint: fromLesson — no constraints field"):
    val lessonJson = Json.obj("id" -> Json.Str("L1"))
    val constraints = LessonConstraint.fromLesson(lessonJson, testTokenizer)
    assertEquals(constraints, Vector.empty)