package kolt.publish

// Pure Maven-default-layout path computation. Group dots become directory
// separators; URL joining with the repository base lives in the Publisher.
fun repoFilePath(group: String, artifact: String, version: String, fileName: String): String {
  val groupPath = group.replace('.', '/')
  return "$groupPath/$artifact/$version/$fileName"
}

fun jarFileName(artifact: String, version: String): String = "$artifact-$version.jar"

fun pomFileName(artifact: String, version: String): String = "$artifact-$version.pom"

fun sourcesJarFileName(artifact: String, version: String): String = "$artifact-$version-sources.jar"
