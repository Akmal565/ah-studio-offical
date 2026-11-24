@file:Suppress("unused")

package org.junit

/**
 * Stand-in for JUnit 4's `@Test`, `Assert`, `Assume`, and `AssumptionViolatedException` so
 * `toolchain/verify/run_logic_tests.sh` can compile and execute the real `app/src/test/...`
 * suites on a plain JVM without silently passing skipped tests.
 */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class Test

/** Stand-in for JUnit 4's `@Before` / `@After`; the runner calls them around each test. */
@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class Before

@Retention(AnnotationRetention.RUNTIME)
@Target(AnnotationTarget.FUNCTION)
annotation class After

open class AssumptionViolatedException(message: String) : RuntimeException(message)

object Assume {

  fun assumeTrue(condition: Boolean) = assumeTrue("assumption failed: expected true", condition)

  fun assumeTrue(message: String, condition: Boolean) {
    if (!condition) throw AssumptionViolatedException(message)
  }

  fun assumeFalse(condition: Boolean) = assumeFalse("assumption failed: expected false", condition)

  fun assumeFalse(message: String, condition: Boolean) {
    if (condition) throw AssumptionViolatedException(message)
  }

  fun assumeNotNull(vararg objects: Any?) {
    for (o in objects) {
      if (o == null) throw AssumptionViolatedException("assumption failed: expected non-null value")
    }
  }

  fun assumeNotNull(message: String, value: Any?) {
    if (value == null) throw AssumptionViolatedException(message)
  }
}

object Assert {

  fun fail(message: String): Nothing = throw AssertionError(message)

  fun assertTrue(message: String, condition: Boolean) {
    if (!condition) fail(message)
  }

  fun assertTrue(condition: Boolean) = assertTrue("expected true, was false", condition)

  fun assertFalse(message: String, condition: Boolean) {
    if (condition) fail(message)
  }

  fun assertFalse(condition: Boolean) = assertFalse("expected false, was true", condition)

  fun assertNull(value: Any?) = assertNull(null, value)

  fun assertNull(message: String?, value: Any?) {
    if (value != null) fail("${message?.plus(": ") ?: ""}expected null, was <$value>")
  }

  fun assertNotNull(value: Any?) = assertNotNull(null, value)

  fun assertNotNull(message: String?, value: Any?) {
    if (value == null) fail("${message?.plus(": ") ?: ""}expected a value, was null")
  }

  fun assertEquals(expected: Any?, actual: Any?) = assertEquals(null, expected, actual)

  fun assertEquals(message: String?, expected: Any?, actual: Any?) {
    if (expected != actual) {
      fail("${message?.plus(": ") ?: ""}expected <$expected> but was <$actual>")
    }
  }

  fun assertEquals(expected: Int, actual: Int) = assertEquals(null, expected, actual)

  fun assertEquals(message: String?, expected: Int, actual: Int) {
    if (expected != actual) {
      fail("${message?.plus(": ") ?: ""}expected <$expected> but was <$actual>")
    }
  }

  fun assertEquals(expected: Long, actual: Long) = assertEquals(null, expected, actual)

  fun assertEquals(message: String?, expected: Long, actual: Long) {
    if (expected != actual) {
      fail("${message?.plus(": ") ?: ""}expected <$expected> but was <$actual>")
    }
  }

  fun assertEquals(expected: Float, actual: Float, delta: Float) =
    assertEquals(null, expected, actual, delta)

  fun assertEquals(message: String?, expected: Float, actual: Float, delta: Float) {
    if (expected.isNaN() || actual.isNaN() || kotlin.math.abs(expected - actual) > delta) {
      fail("${message?.plus(": ") ?: ""}expected <$expected> but was <$actual> (delta $delta)")
    }
  }

  fun assertNotEquals(unexpected: Any?, actual: Any?) = assertNotEquals(null, unexpected, actual)

  fun assertNotEquals(message: String?, unexpected: Any?, actual: Any?) {
    if (unexpected == actual) {
      fail("${message?.plus(": ") ?: ""}values should be different, actual was <$actual>")
    }
  }

  fun assertNotEquals(unexpected: Int, actual: Int) = assertNotEquals(null, unexpected, actual)

  fun assertNotEquals(message: String?, unexpected: Int, actual: Int) {
    if (unexpected == actual) {
      fail("${message?.plus(": ") ?: ""}values should be different, actual was <$actual>")
    }
  }

  fun assertNotEquals(unexpected: Long, actual: Long) = assertNotEquals(null, unexpected, actual)

  fun assertSame(message: String?, expected: Any?, actual: Any?) {
    if (expected !== actual) {
      fail("${message?.plus(": ") ?: ""}expected the same instance but was <$actual>")
    }
  }

  fun assertSame(expected: Any?, actual: Any?) = assertSame(null, expected, actual)

  fun assertNotSame(message: String?, unexpected: Any?, actual: Any?) {
    if (unexpected === actual) {
      fail("${message?.plus(": ") ?: ""}expected a different instance")
    }
  }

  fun assertArrayEquals(expected: ByteArray?, actual: ByteArray?) {
    if (expected == null || actual == null || !expected.contentEquals(actual)) {
      fail("byte arrays differ (expected ${expected?.size} bytes, was ${actual?.size})")
    }
  }

  fun assertArrayEquals(message: String?, expected: ByteArray?, actual: ByteArray?) {
    if (expected == null || actual == null || !expected.contentEquals(actual)) {
      fail("${message?.plus(": ") ?: ""}byte arrays differ")
    }
  }

  fun assertNotEquals(message: String?, unexpected: Long, actual: Long) {
    if (unexpected == actual) {
      fail("${message?.plus(": ") ?: ""}values should be different, actual was <$actual>")
    }
  }
}
