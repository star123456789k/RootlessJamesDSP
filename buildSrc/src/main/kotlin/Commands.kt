import org.gradle.api.Project
import java.text.SimpleDateFormat
import java.util.TimeZone
import java.util.Date

// Git is needed in your system PATH for these commands to work.
// If it's not installed, you can return a random value as a workaround
fun Project.getCommitCount(): String {
    return runCommand("git rev-list --count HEAD").ifEmpty { "1" }
}

fun Project.getGitSha(): String {
    return runCommand("git rev-parse --short HEAD").ifEmpty { "unknown" }
}

fun Project.getBuildTime(): String {
    val df = SimpleDateFormat("yyyy-MM-dd'T'HH:mm'Z'")
    df.timeZone = TimeZone.getTimeZone("UTC")
    return df.format(Date())
}

fun Project.runCommand(command: String): String {
    return try {
        val process = ProcessBuilder(command.split(" "))
            .directory(project.rootDir)
            .redirectErrorStream(false)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor() == 0) output else ""
    } catch (_: Exception) {
        ""
    }
}