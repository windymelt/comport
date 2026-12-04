package dev.capslock.comport

import mainargs.Flag
import mainargs.ParserForMethods
import mainargs.arg
import mainargs.main
import org.virtuslab.yaml.*

import java.nio.charset.StandardCharsets
import scala.scalanative.unsafe.*
import scala.util.Try

// POSIX _exit(2): terminates the process immediately without running
// atexit handlers or GC finalization.  This avoids a race condition
// between the GC cleanup on the main thread and os-lib's
// GenericProcessWatcher daemon thread, which causes intermittent
// segfaults on musl-linked static binaries.
@extern
private object PosixExit {
  @name("_exit")
  def posixExit(status: CInt): Unit = extern
}

// ---- Parse compose.yaml ----

/** Prepares compose file text for scala-yaml 0.3.3, which keeps a leading byte
  * order mark as part of the first key and fails on the Compose tags `!reset`
  * and `!override` at the end of a line or inside a flow collection ("Invalid
  * tag handle"). The tags only change how files are merged and only service
  * names are read, so removing them leaves the result intact.
  */
def prepareComposeText(text: String): String =
  absoluteIndentationIndicators(
    text
      .stripPrefix("\uFEFF")
      .replaceAll("(?m)([\\s\\[{,])!(?:reset|override)([ \\t,\\]}]|$)", "$1$2")
  )

/** A block scalar header such as `command: |2` or `- >-1` that ends a line: the
  * leading spaces and `- ` indicators, the `key:` if any, the indicator and the
  * indentation digit.
  */
private val BlockScalarHeader =
  "([ ]*(?:-[ ]+)*)([^\\s#][^#\\n]*?:[ \\t]+)?([|>][-+]?)([1-9])([-+]?[ \\t]*(?:#.*)?)".r

/** YAML counts a block scalar's indentation indicator from the indentation of
  * its parent node (the key's column, or the `-` of a sequence entry), but
  * scala-yaml 0.3.3 counts it from column 0, so the scalar swallows the
  * following keys, such as the next service. This adds the parent's column to
  * the indicator. scala-yaml reads only one digit, so when the sum is above 9
  * the scalar is replaced with `""` and its lines, those indented by at least
  * the sum and blank ones, are removed. Only service names are read, so the
  * scalar's text does not matter.
  */
def absoluteIndentationIndicators(text: String): String = {
  // Inside a removed scalar, `skip` holds its indentation.
  val (lines, _) = text
    .split("\n", -1)
    .foldLeft((Vector.empty[String], Option.empty[Int])) {
      case ((out, skip), line) =>
        val body = line.stripSuffix("\r")
        val cr = line.drop(body.length)
        if skip.exists(indent =>
          body.isBlank || body.takeWhile(_ == ' ').length >= indent
        )
        then (out, skip)
        else
          body match {
            case BlockScalarHeader(lead, keyOrNull, style, digit, rest) =>
              val key = Option(keyOrNull)
              val parent =
                if key.isDefined then Some(lead.length)
                else Some(lead.lastIndexOf('-')).filter(_ >= 0)
              parent.map(_ + digit.toInt) match {
                case Some(indent) if indent <= 9 =>
                  (
                    out :+ s"$lead${key.getOrElse("")}$style$indent$rest$cr",
                    None
                  )
                case Some(indent) =>
                  (out :+ s"$lead${key.getOrElse("")}\"\"$cr", Some(indent))
                case None => (out :+ line, None)
              }
            case _ => (out :+ line, None)
          }
    }
  lines.mkString("\n")
}

/** Compose file names in the order they are looked for. */
private val ComposeFileNames: List[String] = List(
  "compose.yaml",
  "compose.yml",
  "docker-compose.yaml",
  "docker-compose.yml"
)

/** Look for compose.yaml / docker-compose.yaml in `root` and return service
  * names. None means no compose file exists; Left means one exists but cannot
  * be used.
  */
def detectServices(root: os.Path): Option[Either[String, List[String]]] =
  ComposeFileNames.map(root / _).find(os.isFile).map { path =>
    Try(os.read(path)).toEither.left
      .map(e => s"cannot read $path: ${e.getMessage}")
      .flatMap(text =>
        parseYaml(prepareComposeText(text)).left
          .map(err => s"YAML parse error in $path: $err")
      )
      .flatMap { yaml =>
        val services = mappingEntries(yaml).collect { case ("services", s) =>
          mappingEntries(s).map(_._1)
        }
        Some(services.flatten.distinct.sorted)
          .filter(_.nonEmpty)
          .toRight(s"no services defined in $path")
      }
  }

/** Entries of a YAML mapping with scalar keys, the YAML merge key `<<` replaced
  * by the entries of the mapping or mappings it merges, as Compose does
  * (scala-yaml 0.3.3 keeps `<<` as an ordinary key). A key written in the
  * mapping wins over a merged one, and of the merged mappings the first listed
  * wins. Any other node has none.
  */
def mappingEntries(node: Node): List[(String, Node)] = node match {
  case Node.MappingNode(mappings, _) =>
    val (merges, own) = mappings.toList.partition {
      case (Node.ScalarNode("<<", _), _) => true
      case _                             => false
    }
    val merged = merges.flatMap {
      case (_, Node.SequenceNode(sources, _)) =>
        sources.toList.flatMap(mappingEntries)
      case (_, source) => mappingEntries(source)
    }
    (own.collect { case (Node.ScalarNode(key, _), value) =>
      key -> value
    } ++ merged).distinctBy(_._1)
  case _ => Nil
}

/** `--project-root` as an absolute path, relative paths resolved against `pwd`.
  * Left when the path is empty, has more `..` segments than it has parents, or
  * does not name a directory.
  */
def resolveProjectRoot(pr: String, pwd: os.Path): Either[String, os.Path] =
  if pr.isEmpty then Left("--project-root must not be empty")
  else
    Try(os.Path(pr, pwd)).toEither.left
      .map(e => s"invalid --project-root $pr: ${e.getMessage}")
      .filterOrElse(os.isDir(_), s"--project-root $pr is not a directory")

// ---- Hash: FNV-1a 64bit ----

/** FNV-1a 64-bit over the UTF-8 bytes of `s`. */
def fnv1a64(s: String): Long = {
  var hash = 0xcbf29ce484222325L
  for b <- s.getBytes(StandardCharsets.UTF_8) do {
    hash ^= (b & 0xff).toLong
    hash *= 0x100000001b3L
  }
  hash
}

// ---- Port allocation logic ----

/** `ports` holds every variable to print, the base port's first. */
case class Allocation(
    basePort: Int,
    ports: List[(String, Int)],
    slotCount: Int,
    slot: Int
)

val MaxPort = 65535

/** Suffix of the variable that holds the slot's base port. */
val BaseName = "BASE"

/** Variable-name suffix for a service: upper-cased, with every character
  * outside [A-Z0-9_] replaced by '_' so that shells and compose can reference
  * it.
  */
def envName(name: String): String =
  name.toUpperCase.replaceAll("[^A-Z0-9_]", "_")

/** A name that shells accept as a variable name. */
private val ShellName = "[A-Za-z_][A-Za-z0-9_]*"

/** Allocates one port to each service and then one to each of `extras`, in that
  * order. Services are exported as `<prefix>_<NAME>`, extras under their own
  * names.
  */
def allocate(
    path: String,
    prefix: String,
    names: List[String],
    base: Int,
    range: Int,
    extras: List[String] = Nil
): Either[String, Allocation] = {
  val baseVar = s"${prefix}_$BaseName"
  val portVars = names.map(name => s"${prefix}_${envName(name)}") ++ extras
  val numPorts = portVars.length
  val collisions = names
    .groupBy(envName)
    .collect {
      case (v, ns) if ns.length > 1 || v == BaseName =>
        s"${ns.mkString(", ")} -> $v"
    }
    .toList
    .sorted
  val invalidExtras = extras.filterNot(_.matches(ShellName))
  val extraCollisions =
    extras.filter(e => (baseVar :: portVars).count(_ == e) > 1).distinct.sorted
  val portUsers = if extras.isEmpty then "services" else "services and extras"
  val lastPort = base.toLong + range - 1
  // Every variable is named `<prefix>_<suffix>`, so the prefix must keep that
  // a valid shell name.
  if !baseVar.matches(ShellName) then Left(
    s"--prefix must contain only A-Z, a-z, 0-9 and _ and must not start with a digit (got \"$prefix\")"
  )
  else if names.isEmpty then Left("no services to allocate ports for")
  else if collisions.nonEmpty then Left(
    s"service names map to the same variable ($BaseName is reserved for the base port): ${collisions.mkString("; ")}"
  )
  else if invalidExtras.nonEmpty then Left(
    s"--extra names must contain only A-Z, a-z, 0-9 and _ and must not start with a digit (got ${invalidExtras.mkString(", ")})"
  )
  else if extraCollisions.nonEmpty then Left(
    s"--extra names are repeated or used by the service variables: ${extraCollisions.mkString(", ")}"
  )
  else if base < 1 then Left(s"--base must be at least 1 (got $base)")
  else if range < numPorts then Left(
    s"--range ($range) must be at least the number of $portUsers ($numPorts)"
  )
  else if lastPort > MaxPort then Left(
    s"port range $base - $lastPort exceeds $MaxPort"
  )
  else {
    val hash = fnv1a64(path)
    val slotCount = range / numPorts
    val slot = math.abs(hash % slotCount).toInt
    val basePort = base + slot * numPorts
    val ports = (baseVar -> basePort) :: portVars.zipWithIndex
      .map((name, i) => (name, basePort + i))
    Right(Allocation(basePort, ports, slotCount, slot))
  }
}

// ---- Entry point ----

object Comport {
  @main
  def comport(
      @arg(doc =
        "Number of services (used when --names is not specified and no compose file is found)"
      )
      numServices: Int = 1,
      @arg(doc =
        "Service names (comma-separated). Overrides compose file auto-detection when specified"
      )
      names: String = "",
      @arg(doc =
        "Extra variable names (comma-separated), each given a port after the services. Exported as given, without the prefix"
      )
      extra: String = "",
      @arg(doc = "Environment variable prefix")
      prefix: String = "PORT",
      @arg(doc = "Start of the port range")
      base: Int = 10000,
      @arg(doc = "Width of the port range")
      range: Int = 50000,
      @arg(doc = "Show allocation info on stderr")
      show: Flag = Flag(),
      @arg(doc = "Output in .env format without export")
      dotenv: Flag = Flag(),
      @arg(doc =
        "Directory searched for the compose file (default: worktree root). The hash still uses the worktree path"
      )
      projectRoot: Option[String]
  ): Unit = {
    val (worktreePath, worktreeRoot) =
      // XXX: destroyOnExit = false works around an os-lib 0.11.10 bug.
      // spawn registers a shutdown hook and starts a monitor thread before
      // the process starts. When git is not on PATH, Scala Native 0.5.13+
      // throws IOException from start(), and both threads re-evaluate the
      // lazy `proc`, retry spawning git and print uncaught stack traces.
      // Remove this once os-lib registers the hook after a successful start.
      // Only the line terminator is stripped: whitespace at either end of
      // the path is part of the directory name.
      // Git before 2.25 prints nothing and exits 0 outside a work tree;
      // os.Path rejects that empty output.
      try {
        val out = os
          .proc("git", "rev-parse", "--show-toplevel")
          .call(destroyOnExit = false)
          .out
          .text()
          .stripSuffix("\n")
        (out, os.Path(out))
      } catch {
        case _ => fail("not in a git repository")
      }

    // A count above MaxPort fits no valid range; it is rejected before the
    // list is built, which would otherwise exhaust memory.
    def fallback(warn: Boolean, reason: String): List[String] = {
      if warn || show.value then System.err.println(
        s"[${if warn then "warn" else "info"}] compose file not used ($reason), falling back to numServices=$numServices"
      )
      if numServices > MaxPort then fail(
        s"--num-services ($numServices) exceeds $MaxPort"
      )
      else (0 until numServices).map(_.toString).toList
    }

    val searchRoot: os.Path = projectRoot
      .map(resolveProjectRoot(_, os.pwd).fold(fail, identity))
      .getOrElse(worktreeRoot)

    def splitList(s: String): List[String] =
      s.split(",").toList.map(_.trim).filter(_.nonEmpty)

    // Resolve service names: --names > compose auto-detection > numServices
    val resolvedNames: List[String] =
      if (names.nonEmpty) {
        // Explicit specification takes highest priority
        splitList(names)
      } else {
        detectServices(searchRoot) match {
          case Some(Right(detected)) => {
            if show.value then System.err.println(
              s"[info] detected services from compose file: ${detected.mkString(", ")}"
            )
            detected
          }
          case Some(Left(reason)) => fallback(warn = true, reason)
          case None => fallback(warn = false, "compose file not found")
        }
      }

    val extras = splitList(extra)
    val alloc =
      allocate(worktreePath, prefix, resolvedNames, base, range, extras)
        .fold(fail, identity)
    val rangeEnd = alloc.ports.lastOption.fold(alloc.basePort)(_._2)

    val pfx = if dotenv.value then "" else "export "
    val extrasLine =
      if extras.isEmpty then "" else s"\nextras       : ${extras.length}"
    alloc.ports.foreach((name, port) => println(s"$pfx$name=$port"))
    if show.value then System.err.println(
      s"""|--- worktree-ports ---
          |worktree     : $worktreePath
          |project root : ${projectRoot.getOrElse("(automatic)")}
          |hash         : ${fnv1a64(worktreePath)}
          |slot         : ${alloc.slot} / ${alloc.slotCount}
          |base port    : ${alloc.basePort}
          |services     : ${resolvedNames.length}$extrasLine
          |range        : ${alloc.basePort} - $rangeEnd
          |----------------------""".stripMargin
    )
  }

  private lazy val parser: ParserForMethods[Comport.type] =
    ParserForMethods(this)

  def main(args: Array[String]): Unit = {
    // Handled before mainargs so that --version and --agent-instructions
    // work outside a git repository, where the normal path would exit with
    // an error.
    if args.contains("--version") then println(
      s"${BuildInfo.name} ${BuildInfo.version}"
    )
    else if args.contains("--agent-instructions") then print(Readme.text)
    // mainargs would print the help and exit by itself, skipping the stdout
    // check in `exit`.
    else if args.headOption.contains("--help") then println(parser.helpText())
    else parser.runOrExit(args.toSeq, autoPrintHelpAndExit = None)
    exit(0)
  }

  private def fail(message: String): Nothing = {
    System.err.println(s"Error: $message")
    exit(1)
  }

  // Skip GC finalization to avoid segfault on musl (see PosixExit above).
  // _exit does not flush, so the streams are flushed first. PrintStream
  // swallows write errors, so a failed write to stdout (full disk, closed
  // pipe) is turned into exit status 1 here.
  private def exit(status: Int): Nothing = {
    val outFailed = System.out.checkError()
    if outFailed then System.err.println("Error: cannot write to stdout")
    System.err.flush()
    PosixExit.posixExit(if outFailed && status == 0 then 1 else status)
    throw new IllegalStateException("_exit returned")
  }
}
