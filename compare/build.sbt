// Compares the Java library with the Scala library, both compiled here from their sources: Compare.scala.
scalaVersion := "3.8.4"
publish / skip := true
libraryDependencies += "com.lihaoyi" %% "ujson" % "4.1.0"
Compile / unmanagedSourceDirectories ++= Seq("scala/src/main/scala", "java/src/main/java").map(baseDirectory.value / ".." / _)
run / fork := true
