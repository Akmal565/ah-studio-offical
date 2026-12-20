package com.example.engine.export

import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * mediaProcessing-rejection fallback contract on Android 15 (API 35).
 * One concrete SDK per class (see forkEvery = 1 comment in app/build.gradle.kts).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [OneShotRejectionShadowService::class])
class ExportForegroundServiceFallbackApi35Test : ExportForegroundServiceTypeFallbackContract()
