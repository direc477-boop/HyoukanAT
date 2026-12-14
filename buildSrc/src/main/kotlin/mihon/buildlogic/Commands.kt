package mihon.buildlogic

import org.gradle.api.Project
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

// Git is needed in your system PATH for these commands to work.
// If it's not installed, you can return a random value as a workaround
fun Project.getCommitCount(): String {
    return runCatching { runCommand("git rev-list --count HEAD") }.getOrDefault("1").ifBlank { "1" }
}

fun Project.getGitSha(): String {
    return runCatching { runCommand("git rev-parse --short HEAD") }.getOrDefault("local").ifBlank { "local" }
}

private val BUILD_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
private const val DETERMINISTIC_FALLBACK_BUILD_TIME = "1970-01-01T00:00:00Z"

/**
 * @param useLastCommitTime If `true`, the build time is based on the timestamp of the last Git commit
 *                          (or a deterministic fallback when Git is unavailable); otherwise, the current
 *                          time is used. Both are in UTC.
 * @return A formatted string representing the build time. The format used is defined by [BUILD_TIME_FORMATTER].
 */
fun Project.getBuildTime(useLastCommitTime: Boolean): String {
    return if (useLastCommitTime) {
        val epoch = runCatching { runCommand("git log -1 --format=%ct").toLong() }.getOrNull()
        if (epoch != null) {
            Instant.ofEpochSecond(epoch).atOffset(ZoneOffset.UTC).format(BUILD_TIME_FORMATTER)
        } else {
            DETERMINISTIC_FALLBACK_BUILD_TIME
        }
    } else {
        LocalDateTime.now(ZoneOffset.UTC).format(BUILD_TIME_FORMATTER)
    }
}

private fun Project.runCommand(command: String): String {
    return providers.exec {
        commandLine = command.split(" ")
    }
        .standardOutput
        .asText
        .get()
        .trim()
}
