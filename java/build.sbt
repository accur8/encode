// The Java library of Accur8 Encode. The spec is ../spec/README.md, and the tests run ../vectors.

Publishing.build // the version, and publishing to locus: project/Publishing.scala, the Scala library's own

lazy val encode = (project in file("."))
  .settings(Publishing.library)
  .settings(
    name := "encode",
    // A library of Java alone: no Scala version in the artifact's name, and no Scala library among its dependencies.
    crossPaths := false,
    autoScalaLibrary := false,
    Compile / compile / javacOptions ++= Seq("--release", "25", "-Xlint:all", "-Werror"),
    Test / compile / javacOptions ++= Seq("--release", "25", "-Xlint:all"),
    Test / parallelExecution := false, // DepthTest sets the shared context's maxDepth, which every reader takes
    Compile / doc / javacOptions ++= Seq("-Xdoclint:none", "-quiet"),
    Compile / packageBin / packageOptions += Package.ManifestAttributes("Automatic-Module-Name" -> "io.accur8.encode"),
    libraryDependencies += "com.github.sbt.junit" % "jupiter-interface" % JupiterKeys.jupiterVersion.value % Test,
  )
