// Only for updating verification-metadata.xml: see "Dependencies" in README.md. One build tool has a separate file
// for each kind of computer, and Gradle only sees the one for the computer that it runs on.
gradle.projectsEvaluated {
    rootProject.project(":app").tasks.register("toolsForOtherComputers") {
        val files = listOf("linux", "osx", "windows").map { system ->
            val version = Regex("""name="aapt2" version="([^"]+)"""")
                .findAll(rootProject.file("gradle/verification-metadata.xml").readText()).last().groupValues[1]
            project.configurations.detachedConfiguration(
                project.dependencies.create("com.android.tools.build:aapt2:$version:$system@jar"),
            )
        }
        doLast { files.forEach { println(it.singleFile.name) } }
    }
}
