// Route JVM-world artifact resolution through mirrors that respond reliably from this sandbox.
// Maven Central rate-limits this sandbox IP (HTTP 429), and one 429 during Gradle resolution
// ABORTS the whole search (later repositories are never tried), so every mirror Maven Central
// would serve has to be tried FIRST. Google's own repository keeps its settings-level position
// behind the mirrors for whatever the Aliyun google mirror has not synced.
beforeSettings {
    pluginManagement {
        repositories {
            // Artifacts pre-seeded by scripts/seed-local-m2.sh (scripts/seed-local-m2.sh): the
            // newest releases that no reachable mirror serves completely. A file:// repository
            // never 502s or 429s.
            maven { url = uri("file:///home/z/local-m2") }
            // Aliyun's mirror of Google Maven (dl.google.com flakes occasionally).
            maven("https://maven.aliyun.com/repository/google") {
                content { includeGroupByRegex("com\\..*") }
            }
            maven("https://maven.aliyun.com/repository/public") {
                content { includeGroupByRegex("com\\..*"); includeGroupByRegex("org\\..*"); includeGroupByRegex("net\\..*"); includeGroupByRegex("io\\..*") }
            }
            // Huawei mirrors Maven Central wholesale; it has fresh artifacts (e.g. KSP) the
            // Aliyun sync has not picked up yet.
            maven("https://repo.huaweicloud.com/repository/maven")
            // Mirrors the Gradle Plugin Portal (markers such as foojay-resolver-convention).
            maven("https://maven.aliyun.com/repository/gradle-plugin") {
                content { includeGroupByRegex("org\\..*"); includeGroupByRegex("net\\..*") }
            }
        }
    }
    dependencyResolutionManagement {
        repositories {
            maven { url = uri("file:///home/z/local-m2") }
            maven("https://maven.aliyun.com/repository/google") {
                content { includeGroupByRegex("com\\..*") }
            }
            maven("https://maven.aliyun.com/repository/public") {
                content { includeGroupByRegex("com\\..*"); includeGroupByRegex("org\\..*"); includeGroupByRegex("net\\..*"); includeGroupByRegex("io\\..*") }
            }
            maven("https://repo.huaweicloud.com/repository/maven")
        }
    }
}
