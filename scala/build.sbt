// The Scala library of Accur8 Encode. The spec is ../spec/README.md, and the tests run ../vectors.
import scala.sys.process.*

ThisBuild / scalaVersion := "3.8.4"
ThisBuild / organization := "io.accur8"
// The version is of accur8's form, <number>-<yyyyMMdd_HHmm>_<branch>, which is the form locus lists in
// maven-metadata.xml: the time is the commit's, in UTC, and the branch has its letters and digits only. So a
// commit has one version, and a published build is never published again under the same version. A release is
// published from master. (The same scheme as the mesh repository's Scala client.)
ThisBuild / version := {
  def git(args: String*): String = try Process("git" +: args, None, "TZ" -> "UTC").!!.trim catch { case _: Throwable => "" }
  val at = git("show", "-s", "--format=%cd", "--date=format-local:%Y%m%d_%H%M", "HEAD")
  val branch = git("rev-parse", "--abbrev-ref", "HEAD").filter(_.isLetterOrDigit)
  if (at.isEmpty || branch.isEmpty) "0.1.0-00000000_0000_unknown" else s"0.1.0-${at}_$branch"
}

// locus, accur8's own Maven repository: the addresses and the credentials are in ~/.a8/repo.properties on the
// machine that publishes and nowhere in this repository. A machine without the file builds and tests, and cannot
// publish. Publishing to Maven Central is TASK-20261206-encode-public-releases-npm-maven.
//
//   sbt test publishRelease   a release: what a project depends on. The `releases` repository
//                             (releases_url, releases_realm, releases_user, releases_password), kept for good.
//   sbt test publish          a snapshot: the `repo` repository (repo_url, ...), which writes to snapshots, culled
//                             after 60 days.
lazy val a8Repo: Option[Map[String, String]] = {
  val file = new java.io.File(System.getProperty("user.home"), ".a8/repo.properties")
  if (!file.exists()) None
  else {
    val props = new java.util.Properties()
    val in = new java.io.FileInputStream(file)
    try props.load(in) finally in.close()
    import scala.jdk.CollectionConverters.*
    Some(props.asScala.toMap)
  }
}

lazy val publishToReleases = settingKey[Boolean]("publish to the releases repository instead of snapshots")
Global / publishToReleases := false

// The reset keeps an sbt session from staying set for releases.
addCommandAlias("publishRelease", ";set Global / publishToReleases := true; publish; set Global / publishToReleases := false")

lazy val encode = (project in file("."))
  .settings(
    name := "encode",
    scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked"),
    libraryDependencies += "org.scalameta" %% "munit" % "1.0.0" % Test,
    licenses := Seq("Accur8 License 1.0" -> url("https://github.com/accur8/encode/blob/master/LICENSE")),
    homepage := Some(url("https://github.com/accur8/encode")),
    publishMavenStyle := true,
    publishTo := {
      // No falling back from releases to repo: a release that landed in snapshots would look like one.
      val prefix = if (publishToReleases.value) "releases" else "repo"
      a8Repo.flatMap(_.get(s"${prefix}_url")).map(url => s"a8-$prefix" at url)
    },
    credentials ++= (for {
      prefix <- Seq("repo", "releases")
      p <- a8Repo.toSeq
      url <- p.get(s"${prefix}_url")
      realm <- p.get(s"${prefix}_realm")
      user <- p.get(s"${prefix}_user")
      password <- p.get(s"${prefix}_password")
    } yield Credentials(realm, new java.net.URL(url).getHost, user, password)),
  )

// The benchmark is a project apart, so the library takes on no dependency for a measurement (../bench/README.md).
lazy val bench = (project in file("bench"))
  .dependsOn(encode)
  .enablePlugins(JmhPlugin)
  .settings(
    name := "encode-bench",
    publish / skip := true,
    libraryDependencies ++= Seq(
      "com.google.protobuf" % "protobuf-java" % "4.36.2",
      "com.fasterxml.jackson.module" %% "jackson-module-scala" % "2.18.2",
      "com.fasterxml.jackson.datatype" % "jackson-datatype-jsr310" % "2.18.2",
      "org.scalameta" %% "munit" % "1.0.0" % Test,
    ),
  )
