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
