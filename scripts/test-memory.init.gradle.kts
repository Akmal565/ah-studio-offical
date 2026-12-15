// Local-only memory guard for the sandbox's 3 GB RAM: unit-test workers get a hard heap cap
// and fork a fresh JVM per test class (Robolectric classloaders otherwise accumulate across
// classes and grow the worker past the container limit -> OOM-killed daemon mid-suite).
// Not committed; CI runners have more memory and use their own defaults.
allprojects {
    tasks.withType<Test>().configureEach {
        maxHeapSize = "896m"
        jvmArgs("-XX:MaxMetaspaceSize=288m")
        setForkEvery(1)
    }
}
