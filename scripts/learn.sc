//> using dep com.lihaoyi::upickle::3.3.1
//> using dep com.lihaoyi::os-lib::0.10.7
//> using dep org.xerial:sqlite-jdbc:3.47.1.0

/*
 * learn.sc — analyze a session's history from opencode's DB, extract lessons, propose them.
 *
 * Usage: scala-cli learn.sc [session-id] [--gateway http://127.0.0.1:8090] [--auto]
 *   session-id: the opencode session to analyze (default: the most recent)
 *   --gateway: the gateway URL (default http://127.0.0.1:8090)
 *   --auto: save lessons without asking (still shows them)
 *
 * The script reads the session from ~/.local/share/opencode/opencode.db, extracts signals
 * (tool errors, repeated edits, undos, successes, user corrections) and prints a shortlist
 * for the agent (or an LLM) to name lessons from. The agent then calls lessons_add via MCP.
 */

import upickle.default.*
import os.*
import java.sql.DriverManager

case class Msg(id: String, role: String, content: String)
case class ToolPart(tool: String, status: String, input: ujson.Value, error: Option[String])
case class Lesson(rule: String, scope: String, signals: Seq[String], confidence: Double)

object Learn:
  val dbPath = sys.props("user.home") + "/.local/share/opencode/opencode.db"

  def main(args: Array[String]): Unit =
    val sessionId = args.find(a => !a.startsWith("--")).getOrElse("")
    val gateway = args.sliding(2).collectFirst { case Array("--gateway", g) => g }.getOrElse("http://127.0.0.1:8090")
    val auto = args.contains("--auto")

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
        """SELECT data FROM part WHERE session_id = ? AND json_extract(data, '$.type') = 'tool' AND json_extract(data, '$.state.status') = 'error'"""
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
        """SELECT data FROM part WHERE session_id = ? AND json_extract(data, '$.type') = 'tool'
          |AND json_extract(data, '$.tool') = 'bash'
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

      // Success after failure: a completed tool after an error tool in the chain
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

      // User messages (potential corrections) — text is in part, not message
      val userMsgs = conn.prepareStatement(
        """SELECT data FROM part WHERE session_id = ? AND json_extract(data, '$.type') = 'text' ORDER BY time_created"""
      )
      userMsgs.setString(1, sid)
      val userMsgsRs = userMsgs.executeQuery()
      var userMsgCount = 0
      val userMsgsList = scala.collection.mutable.ListBuffer[String]()
      while userMsgsRs.next() do
        userMsgCount += 1
        val data = ujson.read(userMsgsRs.getString(1))
        val text = data.obj.get("text").strOpt.getOrElse("")
        if text.nonEmpty then userMsgsList += text.take(200)
      userMsgsRs.close()
      userMsgs.close()

      println(s"  Tool errors: $toolErrorCount")
      println(s"  Repeated edits: ${repeatedEdits.length}")
      println(s"  Undos: ${undoList.length}")
      println(s"  Successes (after failures): $successCount")
      println(s"  User messages: $userMsgCount")
      println()

      // Step 2: Build shortlist
      println("Step 2: Building shortlist...")
      val shortlist = (toolErrorsList.take(5) ++ repeatedEdits.take(3) ++ undoList.take(3) ++ userMsgsList.take(5))
        .mkString("\n- ", "- ", "")
      println(s"  Shortlist: ${toolErrorsList.length + repeatedEdits.length + undoList.length + userMsgsList.length} fragments")
      println()
      println("Shortlist:")
      println(shortlist)
      println()

      // Step 3: The agent (or an LLM) names the lessons
      println("Step 3: Extracting lessons...")
      println("The agent should analyze the shortlist and call lessons_add via MCP.")
      println("For example:")
      println("""
        |lessons_add({
        |  rule: "Check the error message before changing code",
        |  scope: "project",
        |  signals: ["tool_error"],
        |  source: {session: "$sid"}
        |})
      """.stripMargin)
      println()

      if auto then
        println("Step 4: Auto-saving (not implemented — the agent must call lessons_add)...")
      else
        println("Step 4: Review the shortlist above and call lessons_add via MCP for each lesson.")

      // Step 5: Check the lessons store for lessons needing revision
      println()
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
            val needsReview = lessons.filter { l =>
              val obj = l.obj
              val confidence = obj.get("confidence").flatMap(_.numOpt).getOrElse(0.5)
              val status = obj.get("status").flatMap(_.strOpt).getOrElse("Active")
              val hits = obj.get("hits").flatMap(_.numOpt).map(_.toInt).getOrElse(0)
              val helpful = obj.get("helpful").flatMap(_.numOpt).map(_.toInt).getOrElse(0)
              status == "NeedsReview" || confidence < 0.3 || (hits >= 3 && helpful < (hits - helpful))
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
            else
              println("  No lessons need revision.")
          case None =>
            println("  Could not reach the lessons store (gateway not running?).")
      catch case _: Exception =>
        println("  Could not check the lessons store.")
    finally
      conn.close()

    println()
    println(s"Done. View lessons: curl $gateway/admin/lessons | jq .")