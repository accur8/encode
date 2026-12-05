// The Scala library of Accur8 Encode. The spec is ../spec/README.md, and the tests run ../vectors.
ThisBuild / scalaVersion := "3.8.4"
ThisBuild / organization := "io.accur8"
ThisBuild / version := "0.1.0-SNAPSHOT"

lazy val encode = (project in file("."))
  .settings(
    name := "encode",
    scalacOptions ++= Seq("-deprecation", "-feature", "-unchecked"),
    libraryDependencies += "org.scalameta" %% "munit" % "1.0.0" % Test,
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
