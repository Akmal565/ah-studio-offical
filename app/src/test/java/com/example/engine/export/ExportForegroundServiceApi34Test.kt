package com.example.engine.export

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * ExportForegroundService contract on Android 14 (API 34).
 *
 * One concrete SDK per class: Robolectric's DefaultNativeRuntimeLoader races when several
 * sandbox configs boot inside one JVM (see forkEvery = 1 comment in app/build.gradle.kts),
 * so each API level gets its own JVM via a dedicated class - the same pattern the whole
 * suite uses with its single-SDK Robolectric classes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ExportForegroundServiceApi34Test : ExportForegroundServiceTestContract()
