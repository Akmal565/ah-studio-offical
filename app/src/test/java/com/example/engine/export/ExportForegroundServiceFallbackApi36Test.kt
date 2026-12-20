package com.example.engine.export

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * mediaProcessing-rejection fallback contract on Android 16 (API 36).
 * One concrete SDK per class (see forkEvery = 1 comment in app/build.gradle.kts).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], shadows = [OneShotRejectionShadowService::class])
class ExportForegroundServiceFallbackApi36Test : ExportForegroundServiceTypeFallbackContract()
