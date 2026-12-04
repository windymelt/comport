import scala.scalanative.build.*

enablePlugins(ScalaNativePlugin, BuildInfoPlugin)

ThisBuild / semanticdbEnabled := true
ThisBuild / scalafmtOnCompile := true

name         := "comport"
organization := "dev.capslock"
scalaVersion := "3.10.1"

// Release builds set COMPORT_VERSION to the git tag (see release.yml); its
// leading `v` is dropped.
// Local builds report a placeholder so `--version` never claims a release.
// The container build always passes COMPORT_VERSION through, so an empty
// value has to be treated the same as an unset one.
version := sys.env
  .get("COMPORT_VERSION")
  .map(_.stripPrefix("v"))
  .filter(_.nonEmpty)
  .getOrElse("0.0.0-SNAPSHOT")

scalacOptions ++= Seq("-no-indent", "-Wunused:all")

buildInfoPackage := "dev.capslock.comport"
buildInfoKeys    := Seq[BuildInfoKey](name, version, scalaVersion, sbtVersion)

// README.md is embedded as `Readme.text` so that `--agent-instructions` can
// print it. sbt-buildinfo is not used for it because it also copies each value
// into a doc comment, which a `*/` in README.md would close. Base64 keeps the
// literal free of characters that would need escaping.
Compile / sourceGenerators += Def.task {
  val readme = java.util.Base64.getEncoder
    .encodeToString(IO.readBytes(baseDirectory.value / "README.md"))
  val out = (Compile / sourceManaged).value / "Readme.scala"
  IO.write(
    out,
    s"""package dev.capslock.comport
       |
       |object Readme {
       |  val text: String = new String(
       |    java.util.Base64.getDecoder.decode("$readme"),
       |    java.nio.charset.StandardCharsets.UTF_8
       |  )
       |}
       |""".stripMargin
  )
  Seq(out)
}.taskValue

libraryDependencies ++= Seq(
  "com.lihaoyi"   %% "mainargs"   % "0.7.8",
  "com.lihaoyi"   %% "os-lib"     % "0.11.10",
  "org.virtuslab" %% "scala-yaml" % "0.3.3",
  "org.scalameta" %% "munit"      % "1.3.5" % Test
)

nativeConfig ~= { cfg =>
  val extraLinkOpts =
    sys.env.getOrElse("LINKFLAGS", "").split("\\s+").filter(_.nonEmpty).toSeq
  cfg
    .withMode(Mode.releaseFast)
    .withLTO(LTO.full)
    .withGC(GC.commix)
    .withLinkingOptions(cfg.linkingOptions ++ extraLinkOpts)
}
