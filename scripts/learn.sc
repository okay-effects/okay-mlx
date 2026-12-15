//> using dep com.lihaoyi::upickle::3.3.1
//> using dep com.lihaoyi::os-lib::0.10.7
//> using dep org.xerial:sqlite-jdbc:3.47.1.0

/*
 * learn.sc — analyze a session's history from opencode's DB, extract lessons, propose them.
 *
 * Usage: scala-cli learn.sc [session-id] [--gateway http://127.0.0.1:8090]
 *   session-id: the opencode session to analyze (default: the most recent)
 *   --gateway: the gateway URL (default http://127.0.0.1:8090)
 *
 * The script reads the session from ~/.local/share/opencode/opencode.db, extracts signals
 * (tool errors, repeated edits, undos, successes, user corrections) and prints a shortlist
 * for the agent (or an LLM) to name lessons from. The agent then calls lessons_propose via
 * MCP — every proposal waits for the owner (lessons_approve / lessons_reject); nothing is
 * saved without approval, so there is no auto-save flag (specs/decode-port-lessons.md D5).
 *
 * A user correction that forbids something becomes a `forbidden_text` constraint proposal —
 * it reaches generation only after the owner approves it. Caveat (D4): a forbidden_text
 * constraint forbids only the FIRST token of the text, so it does not block a word the model
 * spells via sub-tokens ("Banana" = "Ban" + "ana"); prefer lessons_propose with tokens for
 * exact words, or a plain rule the agent can follow.
 */

import upickle.default.*
import os.*
import java.sql.DriverManager

case class Msg(id: String, role: String, content: String)
case class ToolPart(tool: String, status: String, input: ujson.Value, error: Option[String])
case class Lesson(rule: String, scope: String, signals: Seq[String], confidence: Double)

/** a user correction that forbids something: the sentence carrying the negation (the rule's
  * raw material) and the message it came from */
case class Correction(sentence: String, text: String)

object Learn:
  val dbPath = sys.props("user.home") + "/.local/share/opencode/opencode.db"

  // a user correction that forbids an action: English or Russian, negation + a concrete tool action
  private val correctionEn =
    "(?i)\\b(don'?t|do not|never|stop|avoid|no longer)\\b[^.]{0,60}" +
      "\\b(use|call|run|write|add|create|commit|push|touch|edit|modify|delete|remove|spawn|launch)\\b"
  private val correctionRu =
    "(?i)\\b(не|перестань|больше не)\\b[^.]{0,60}" +
      "\\b(используй|зови|запускай|пиши|создавай|коммить|пушь)\\b"

  /** the first sentence of a user message that carries a correction, if any */
  def correctionsOf(texts: Seq[String]): Seq[Correction] =
    val en = correctionEn.r
    val ru = correctionRu.r
    texts.flatMap { t =>
      en.findFirstIn(t).orElse(ru.findFirstIn(t)) match
        case Some(m) =>
          // the sentence carrying the negation: from the last sentence start before the match
          // to the first sentence end after it (a correction is one instruction, not a paragraph).
          // A text with no sentence punctuation (a one-blob instruction) yields the match itself.
          val before = m.length // lastIndexOf(ch, from) searches backward from `from`, so this is the match start
          val start = math.max(math.max(t.lastIndexOf('.', before), t.lastIndexOf('!', before)),
            t.lastIndexOf('?', before)) + 1
          val end = t.indexOf('.', before + m.length) // indexOf searches forward from the match end
          val sentence = t.substring(start, if end >= 0 then end + 1 else t.length).trim
          Seq(Correction(sentence, t.take(300)))
        case None => Seq.empty
    }

  def main(args: Array[String]): Unit =
    val sessionId = args.find(a => !a.startsWith("--")).getOrElse("")
    val gateway = args.sliding(2).collectFirst { case Array("--gateway", g) => g }
      .getOrElse("http://127.0.0.1:8090")

    println(s"Gateway: $gateway")
    println()

    val conn = DriverManager.getConnection(s"jdbc:sqlite:$dbPath")
    try
      // Find the session
      val sid = if sessionId.nonEmpty then sessionId else
        val rs = conn.prepareStatement("SELECT id FROM session ORDER BY time_updated DESC LIMIT 1").executeQuery()
        if !rs.next() then
          println("No sessions found.")
          return
        rs.getString("id")

      println(s"Analyzing session: $sid")
      println()

      // Step 1: Extract signals (without LLM)
      println("Step 1: Extracting signals...")

      // Tool errors
      val toolErrors = conn.prepareStatement(
        """SELECT data FROM part WHERE session_id = ? AND json_extract(data, '$.type') = 'tool'""" +
          """ AND json_extract(data, '$.state.status') = 'error'"""
      )
      toolErrors.setString(1, sid)
      val toolErrorsRs = toolErrors.executeQuery()
      var toolErrorCount = 0
      val toolErrorsList = scala.collection.mutable.ListBuffer[String]()
      while toolErrorsRs.next() do
        toolErrorCount += 1
        val data = ujson.read(toolErrorsRs.getString(1))
        val tool = data("tool").str
        val error = data.obj.get("state").flatMap(_("error").strOpt).getOrElse("?")
        toolErrorsList += s"$tool: ${error.take(100)}"
      toolErrorsRs.close()
      toolErrors.close()

      // Repeated edits: the same filePath edited N times (edit/write tool)
      val editFiles = conn.prepareStatement(
        """SELECT json_extract(data, '$.state.input.filePath') as f, COUNT(*) as n
          |FROM part WHERE session_id = ? AND json_extract(data, '$.type') = 'tool'
          |AND json_extract(data, '$.tool') IN ('edit', 'write')
          |GROUP BY f HAVING n >= 3 ORDER BY n DESC""".stripMargin
      )
      editFiles.setString(1, sid)
      val editFilesRs = editFiles.executeQuery()
      val repeatedEdits = scala.collection.mutable.ListBuffer[String]()
      while editFilesRs.next() do
        repeatedEdits += s"repeated_edit: ${editFilesRs.getString(1)} (${editFilesRs.getInt(2)}x)"
      editFilesRs.close()
      editFiles.close()

      // Undos: git checkout/restore/reset in bash commands
      val undos = conn.prepareStatement(
        """SELECT data FROM part WHERE session_id = ? AND json_extract(data, '$.tool') = 'bash'
          |AND (json_extract(data, '$.state.input.command') LIKE '%git checkout%'
          |  OR json_extract(data, '$.state.input.command') LIKE '%git restore%'
          |  OR json_extract(data, '$.state.input.command') LIKE '%git reset%')""".stripMargin
      )
      undos.setString(1, sid)
      val undosRs = undos.executeQuery()
      val undoList = scala.collection.mutable.ListBuffer[String]()
      while undosRs.next() do
        val data = ujson.read(undosRs.getString(1))
        val cmd = data.obj.get("state").flatMap(_("input").objOpt).flatMap(_("command").strOpt).getOrElse("")
        undoList += s"undo: ${cmd.take(100)}"
      undosRs.close()
      undos.close()

      // Successes: completed tool calls (the count after failures is the signal)
      val successAfterFailure = conn.prepareStatement(
        """SELECT COUNT(*) FROM part WHERE session_id = ? AND json_extract(data, '$.type') = 'tool'
          |AND json_extract(data, '$.state.status') = 'completed'""".stripMargin
      )
      successAfterFailure.setString(1, sid)
      val safRs = successAfterFailure.executeQuery()
      var successCount = 0
      if safRs.next() then successCount = safRs.getInt(1)
      safRs.close()
      successAfterFailure.close()

      // User messages ONLY (join message for the role; text parts alone include the assistant's
      // replies): potential corrections
      val userMsgs = conn.prepareStatement(
        """SELECT p.data FROM part p JOIN message m ON m.id = p.message_id
          |WHERE p.session_id = ? AND json_extract(p.data, '$.type') = 'text'
          |AND json_extract(m.data, '$.role') = 'user' ORDER BY p.time_created""".stripMargin
      )
      userMsgs.setString(1, sid)
      val userMsgsRs = userMsgs.executeQuery()
      var userMsgCount = 0
      val userTexts = scala.collection.mutable.ListBuffer[String]()
      while userMsgsRs.next() do
        userMsgCount += 1
        val data = ujson.read(userMsgsRs.getString(1))
        val text = data("text").strOpt.getOrElse("")
        if text.nonEmpty then userTexts += text
      userMsgsRs.close()
      userMsgs.close()

      // User corrections: the regex over the user texts; each becomes a forbidden_text proposal
      val corrections = correctionsOf(userTexts.toSeq)

      println(s"  Tool errors: $toolErrorCount")
      println(s"  Repeated edits: ${repeatedEdits.length}")
      println(s"  Undos: ${undoList.length}")
      println(s"  Successes: $successCount")
      println(s"  User messages: $userMsgCount")
      println(s"  User corrections: ${corrections.length}")
      println()

      // Step 2: Build shortlist
      println("Step 2: Building shortlist...")
      val shortlist = (toolErrorsList.take(5) ++ repeatedEdits.take(3) ++ undoList.take(3)
        ++ userTexts.take(5).map(t => s"user: ${t.take(100)}"))
        .mkString("\n- ", "- ", "")
      val fragments = toolErrorsList.length + repeatedEdits.length + undoList.length + userTexts.length
      println(s"  Shortlist: $fragments fragments")
      println()
      println("Shortlist:")
      println(shortlist)
      println()

      // Step 3: The agent (or an LLM) names the lessons
      println("Step 3: Extracting lessons...")
      println("The agent should analyze the shortlist and call lessons_propose via MCP — proposals")
      println("wait for the owner's approval (lessons_approve / lessons_reject); nothing is saved")
      println("without it. For example:")
      println(s"""
        |lessons_propose({
        |  rule: "Check the error message before changing code",
        |  scope: "project",
        |  signals: ["tool_error"],
        |  source: {session: "$sid"}
        |})
      """.stripMargin)
      println()

      // Step 4: User corrections — propose with a forbidden_text constraint (the owner decides)
      if corrections.nonEmpty then
        println(s"Step 4: ${corrections.length} user correction(s) — propose each with a constraint:")
        corrections.foreach { c =>
          // the sentence as the rule; the quote and the constraint text escaped as JSON strings
          val rule = ujson.write(c.sentence)
          val quote = ujson.write(c.text.take(120))
          val forbidden = ujson.write(c.text.take(60))
          println(s"""
            |  lessons_propose({
            |    rule: $rule,
            |    scope: "project",
            |    signals: ["user_correction"],
            |    source: {session: "$sid", quote: $quote}
            |    constraints: [{"kind": "forbidden_text", "text": $forbidden}]
            |  })
          """.stripMargin)
        }
        println("  Caveat (D4): forbidden_text masks only the FIRST token of the text — it does not")
        println("  block a word the model spells via sub-tokens (\"Banana\" = \"Ban\" + \"ana\"). For exact")
        println("  words prefer forbidden_tokens {tokens: [ids]} (ids from the model's tokenizer),")
        println("  or a plain rule the agent can follow.")
      else
        println("Step 4: No user corrections found — nothing to propose with a constraint.")
      println()

      // Step 5: Check the lessons store for lessons needing revision
      println("Step 5: Checking lessons store for revision...")
      try
        val lessonsUrl = s"$gateway/admin/lessons"
        val lessonsText: Option[String] =
          val url = java.net.URI(lessonsUrl).toURL
          val conn = url.openConnection().asInstanceOf[java.net.HttpURLConnection]
          conn.setRequestProperty("Accept", "application/json")
          conn.setConnectTimeout(2000)
          conn.setReadTimeout(2000)
          val code = conn.getResponseCode
          if code == 200 then
            val is = conn.getInputStream
            val text = scala.io.Source.fromInputStream(is).mkString
            is.close()
            conn.disconnect()
            Some(text)
          else
            conn.disconnect()
            None
        lessonsText match
          case Some(text) =>
            val json = ujson.read(text)
            val lessons = json.obj.get("lessons").map(_.arr.toVector).getOrElse(Vector.empty)
            val pending = lessons.filter { l =>
              l.obj.get("status").flatMap(_.strOpt).contains("Proposed")
            }
            val needsReview = lessons.filter { l =>
              val obj = l.obj
              val confidence = obj.get("confidence").flatMap(_.numOpt).getOrElse(0.5)
              val status = obj.get("status").flatMap(_.strOpt).getOrElse("Active")
              val hits = obj.get("hits").flatMap(_.numOpt).map(_.toInt).getOrElse(0)
              val helpful = obj.get("helpful").flatMap(_.numOpt).map(_.toInt).getOrElse(0)
              status == "NeedsReview" || confidence < 0.3 || (hits >= 3 && helpful < (hits - helpful))
            }
            if pending.nonEmpty then
              println(s"  ${pending.length} proposal(s) await the owner's approval:")
              pending.foreach { l =>
                val obj = l.obj
                val id = obj("id").strOpt.getOrElse("?")
                val rule = obj("rule").strOpt.getOrElse("?")
                println(s"    $id [Proposed]: ${rule.take(60)} — approve: lessons_approve {id}, " +
                  s"reject: lessons_reject {id, reason}")
              }
            if needsReview.nonEmpty then
              println(s"  ${needsReview.length} lesson(s) need revision:")
              needsReview.foreach { l =>
                val obj = l.obj
                val id = obj.get("id").flatMap(_.strOpt).getOrElse("?")
                val rule = obj.get("rule").flatMap(_.strOpt).getOrElse("?")
                val confidence = obj.get("confidence").flatMap(_.numOpt).getOrElse(0.0)
                val status = obj.get("status").flatMap(_.strOpt).getOrElse("Active")
                println(s"    $id [$status, conf=${math.round(confidence * 100) / 100.0}]: ${rule.take(60)}")
              }
              println("  Propose refine/replace/retire via lessons_refine/lessons_replace/lessons_retire.")
            if pending.isEmpty && needsReview.isEmpty then
              println("  No proposals, no lessons need revision.")
          case None =>
            println("  Could not reach the lessons store (gateway not running?).")
      catch case _: Exception =>
        println("  Could not check the lessons store.")
    finally
      conn.close()

    println()
    println(s"Done. View lessons: curl $gateway/admin/lessons | jq .")