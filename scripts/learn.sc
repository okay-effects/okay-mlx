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
 * (tool errors, user corrections, repeated edits), and prints a shortlist for the agent
 * (or an LLM) to name lessons from. The agent then calls lessons_add via MCP.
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
      println(s"  User messages: $userMsgCount")
      println()

      // Step 2: Build shortlist
      println("Step 2: Building shortlist...")
      val shortlist = (toolErrorsList.take(5) ++ userMsgsList.take(5)).mkString("\n- ", "- ", "")
      println(s"  Shortlist: ${toolErrorsList.length + userMsgsList.length} fragments")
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
    finally
      conn.close()

    println()
    println(s"Done. View lessons: curl $gateway/admin/lessons | jq .")