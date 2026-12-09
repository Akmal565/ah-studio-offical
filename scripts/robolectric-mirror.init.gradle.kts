// Redirect org.robolectric artifacts to the Aliyun public mirror.
// Maven Central rate-limits this sandbox IP (HTTP 429); the mirror serves the same artifacts.
// This hooks BEFORE settings evaluation and adds an exclusive-content repository, so it
// survives RepositoriesMode.FAIL_ON_PROJECT_REPOS (no project-level repos are declared).
beforeSettings {
    dependencyResolutionManagement {
        repositories {
            exclusiveContent {
                forRepository {
                    maven("https://maven.aliyun.com/repository/public")
                }
                filter {
                    includeGroupByRegex("org\\.robolectric.*")
                }
            }
        }
    }
}
