package com.example.toolchain

import org.junit.AssumptionViolatedException
import java.lang.reflect.Method

/**
 * Runs every `@org.junit.Test` method of the classes named on the command line and prints an
 * explicit per-test verdict (`PASS`, `SKIP`, or `FAIL`).
 *
 * Skipped tests (via `org.junit.Assume` / `AssumptionViolatedException`) are tracked and reported
 * separately from passed tests and NEVER counted as `PASS`. When `-Dah.tests.forbidSkips=true` is
 * set (mandatory CI mode), any skipped test also fails the process with exit status 1.
 */
object TestRunner {

  private sealed interface Verdict {
    data object Passed : Verdict
    data class Skipped(val reason: String) : Verdict
    data class Failed(val reason: String) : Verdict
  }

  @JvmStatic
  fun main(args: Array<String>) {
    if (args.isEmpty()) {
      println("usage: TestRunner <fully.qualified.TestClass> [more...]")
      kotlin.system.exitProcess(2)
    }
    val forbidSkips = System.getProperty("ah.tests.forbidSkips")
      ?.equals("true", ignoreCase = true) == true

    var passed = 0
    val skipped = mutableListOf<String>()
    val failures = mutableListOf<String>()

    for (className in args) {
      val clazz = try {
        Class.forName(className)
      } catch (t: Throwable) {
        failures.add("$className: could not be loaded (${t.message})")
        println("SUITE FAIL $className: ${t.message}")
        continue
      }
      val methods = clazz.declaredMethods
        .filter { m -> m.annotations.any { it.annotationClass.qualifiedName == "org.junit.Test" } }
        .sortedBy { it.name }
      println("== $className (${methods.size} tests)")
      for (m in methods) {
        when (val verdict = runOne(clazz, m)) {
          is Verdict.Passed -> {
            passed++
            println("  PASS ${m.name}")
          }
          is Verdict.Skipped -> {
            skipped.add("${clazz.simpleName}.${m.name}: ${verdict.reason}")
            println("  SKIP ${m.name}: ${verdict.reason}")
          }
          is Verdict.Failed -> {
            failures.add("${clazz.simpleName}.${m.name}: ${verdict.reason}")
            println("  FAIL ${m.name}: ${verdict.reason}")
          }
        }
      }
    }

    println()
    println("tests passed: $passed, failed: ${failures.size}, skipped: ${skipped.size}")
    if (skipped.isNotEmpty()) {
      println("skipped tests:")
      skipped.forEach { println("  - $it") }
    }
    if (failures.isNotEmpty()) {
      println("failed tests:")
      failures.forEach { println("  - $it") }
      kotlin.system.exitProcess(1)
    }
    if (forbidSkips && skipped.isNotEmpty()) {
      println("ERROR: ${skipped.size} test(s) were skipped while -Dah.tests.forbidSkips=true is active.")
      kotlin.system.exitProcess(1)
    }
  }

  private fun runOne(clazz: Class<*>, method: Method): Verdict {
    val instance = try {
      clazz.getDeclaredConstructor().newInstance()
    } catch (t: Throwable) {
      return Verdict.Failed("could not be instantiated (${t.message})")
    }
    method.isAccessible = true
    // JUnit 4 runs @Before before every test and @After after it, including after a failure.
    val befores = lifecycle(clazz, "org.junit.Before")
    val afters = lifecycle(clazz, "org.junit.After")
    return try {
      befores.forEach { invokeLifecycle(it, instance) }
      method.invoke(instance)
      Verdict.Passed
    } catch (e: java.lang.reflect.InvocationTargetException) {
      val cause = e.cause ?: e
      if (cause is AssumptionViolatedException ||
        cause.javaClass.name.endsWith("AssumptionViolatedException")
      ) {
        Verdict.Skipped(cause.message ?: "assumption not satisfied")
      } else {
        Verdict.Failed("${cause.javaClass.simpleName}: ${cause.message}")
      }
    } catch (t: Throwable) {
      if (t is AssumptionViolatedException) {
        Verdict.Skipped(t.message ?: "assumption not satisfied")
      } else {
        Verdict.Failed("${t.javaClass.simpleName}: ${t.message}")
      }
    } finally {
      afters.forEach { runCatching { invokeLifecycle(it, instance) } }
    }
  }

  private fun lifecycle(clazz: Class<*>, annotation: String): List<Method> =
    clazz.declaredMethods.filter { m ->
      m.annotations.any { it.annotationClass.qualifiedName == annotation }
    }

  private fun invokeLifecycle(m: Method, instance: Any) {
    m.isAccessible = true
    m.invoke(instance)
  }
}
