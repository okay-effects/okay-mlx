package okay.mlx

/** WHOSE PAGE ASKS. The gateway listens on 127.0.0.1 and needs no key, but any page open in a browser on this machine
 * can send it a POST (`/admin/unload`, `/admin/workshop`, which compiles the source it is given), and a page whose name
 * is made to resolve to 127.0.0.1 can read the answers too. So a browser's page is answered only from this machine, and
 * a `Host` must be a name no stranger can own. A program (curl, an agent, the desktop app) sends no `Origin`; an app's
 * own scheme (`vscode-webview://…`) is no web page's. */
object Origin:
  /** why the request is refused, if it is; the headers' names in lower case */
  def refused(headers: Map[String, String]): Option[String] =
    val host = headers.get("host").map(h => name(h.trim))
    val origin = headers.get("origin").map(_.trim.toLowerCase)
    if host.exists(h => !(local(h) || address(h) || h == "host.docker.internal")) then
      Some(s"host ${host.get}: this gateway answers as localhost")
    else origin.filterNot(allowed).map(o => s"origin $o: not a page of this machine")

  private def allowed(origin: String): Boolean = origin match
    case s"http://$rest" => local(name(rest))
    case s"https://$rest" => local(name(rest))
    case other => other.contains("://")   // "null" (a sandboxed frame, a file) is anybody's

  /** a host without its port, in lower case */
  private def name(h: String): String =
    (if h.startsWith("[") then h.takeWhile(_ != ']').drop(1) else h.takeWhile(_ != ':')).toLowerCase

  private def local(h: String): Boolean =
    h == "localhost" || h.endsWith(".localhost") || h == "::1" || h.startsWith("127.") && address(h)

  /** an address, not a name: nobody can make it resolve elsewhere */
  private def address(h: String): Boolean =
    h.contains(':') || { val p = h.split("\\.", -1); p.length == 4 && p.forall(x => x.nonEmpty && x.forall(_.isDigit)) }
