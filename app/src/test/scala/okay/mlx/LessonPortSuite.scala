package okay.mlx

import okay.effects.json.Json

/** THE LESSON PORT: constraints from lessons become masks on generation (specs/decode-port-lessons.md).
 * Tests the port's logic without a model: forbidden tokens are masked, allowed tokens are returned. */
class LessonPortSuite extends munit.FunSuite:

  // A simple tokenizer for testing: each character is a token, plus a few special tokens.
  // Token 0: <pad>, 1: <eos>, 2: "a", 3: "b", 4: "c", 5: "class", 6: "hook"
  val testTokenizer: Vocab = new Vocab:
    def size: Int = 7
    def encode(text: String): Array[Int] = text match
      case "class" => Array(5)
      case "hook" => Array(6)
      case "a" => Array(2)
      case "b" => Array(3)
      case "c" => Array(4)
      case _ => Array.empty[Int]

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

  test("LessonPort: took — no state tracking yet"):
    val port = LessonPort(Vector(ForbiddenTokens("L1", Set(5))), testTokenizer)
    port.took(2)  // should not throw
    port.took(3)
    // allowed is still the same (no state tracking)
    val allowed = port.allowed
    assert(allowed.nonEmpty)
    assert(!allowed.get.toSet.contains(5))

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

  test("LessonConstraint: parse forbidden_text from JSON"):
    val json = Json.obj(
      "kind" -> Json.Str("forbidden_text"),
      "lessonId" -> Json.Str("L2"),
      "text" -> Json.Str("class")
    )
    val constraint = LessonConstraint.of(json, testTokenizer)
    assert(constraint.nonEmpty)
    constraint match
      case Some(ForbiddenTokens(id, tokenIds)) =>
        assertEquals(id, "L2")
        assertEquals(tokenIds, Set(5))  // "class" tokenizes to [5], first token is 5
      case _ => fail("expected ForbiddenTokens")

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