# Add project specific ProGuard rules here.
# You can control the set of applied configuration files using the
# proguardFiles setting in build.gradle.
#
# For more details, see
#   http://developer.android.com/guide/developing/tools/proguard.html

# If your project uses WebView with JS, uncomment the following
# and specify the fully qualified class name to the JavaScript interface
# class:
#-keepclassmembers class fqcn.of.javascript.interface.for.webview {
#   public *;
#}

# Uncomment this to preserve the line number information for
# debugging stack traces.
#-keepattributes SourceFile,LineNumberTable

# If you keep the line number information, uncomment this to
# hide the original source file name.
#-renamesourcefileattribute SourceFile

# Native (libah_engine.so + libah_whisper.so) JNI entry points must keep their exact names
-keepclasseswithmembernames class * {
    native <methods>;
}
-keep class com.example.engine.NativeEngineLoader { *; }
-keep class com.example.engine.composition.gpu.NativeRenderBridge { *; }
-keep class com.ahstudio.captions.recognition.providers.WhisperNativeBridge { *; }
-keep interface com.ahstudio.captions.recognition.providers.WhisperProgressCallback { *; }

# ---------------------------------------------------------------------------
# Release shrinking (added by smoothness/crash audit)
# ---------------------------------------------------------------------------

# Debuggable release stack traces: keep line numbers so a crash report names the
# exact file + line instead of an anonymous R8-mapped frame.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# kotlinx.serialization: generated serializers are looked up reflectively.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** { *** Companion; }
-keepclasseswithmembers class kotlinx.serialization.json.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.example.**$$serializer { *; }
-keepclassmembers class com.example.** { *** Companion; }
-keepclasseswithmembers class com.example.** { kotlinx.serialization.KSerializer serializer(...); }
-keepclasseswithmembers class com.ahstudio.** { kotlinx.serialization.KSerializer serializer(...); }
-keep,includedescriptorclasses class com.ahstudio.**$$serializer { *; }
-keepclassmembers class com.ahstudio.** { *** Companion; }

# ---------------------------------------------------------------------------
# Moshi reflective serialization (TimelineSerializer / project save & load)
# ---------------------------------------------------------------------------
# Symptom: first R8-minified device install crashed on editor open with
#   java.lang.AssertionError: Missing field in <enum>
#   Caused by: java.lang.NoSuchFieldException: NONE  (Class.getField)
# Root cause (square/moshi#1261): EnumJsonAdapter reflects each enum constant's
# public static FIELD by its ORIGINAL name (enumType.getField(constant.name())).
# AGP's default enum rules keep values()/valueOf() but NOT the constant fields,
# so under R8 the lookup fails for the first enum the adapter chain touches.
# Debug builds never minify, which is why this never reproduced locally.
-keepclassmembers enum * {
    <fields>;
}
# moshi-kotlin's KotlinJsonAdapterFactory binds every Kotlin property to its
# backing FIELD by name for all types TimelineSerializer adapts (domain.model
# project/timeline graph, and the data.local wrappers it serialises).
-keepclassmembers class com.example.domain.model.** { <fields>; }
-keepclassmembers class com.example.data.local.** { <fields>; }
# Master audio settings and EQ bands are nested in the serialized AudioClip.
-keepclassmembers class com.ahstudio.audio.master.integration.MasterAudioSettings { <fields>; }
-keepclassmembers class com.ahstudio.audio.master.dsp.eq.EqualizerBand { <fields>; }
# ---------------------------------------------------------------------------
# Symptom (2026-12-01): first R8-minified install after Crop System 2.0 crashed the app the
# moment ANY clip (media/text/overlay/sticker/shape) was added:
#   java.lang.ExceptionInInitializerError
#   Caused by: java.lang.IllegalArgumentException: Cannot serialize abstract class r21
#     for class r21 crop | for class to6 | for List<to6> overlayClips | for class l86
# Root cause: the keepclassmembers rules above preserve FIELD names for
# KotlinJsonAdapterFactory, but not the class SHAPE. R8 full mode may still merge small
# data classes into a synthetic abstract parent; Moshi's ClassJsonAdapter binds field
# adapters eagerly at construction, so building the Timeline adapter inside
# TimelineSerializer's <clinit> walked VideoClip.crop -> CropSettings, hit the abstract
# merged runtime class and threw on the main thread. The blank new-project save is
# skipped (hasAnyTrackContent == false), so the very first non-empty-timeline save after
# adding the first clip is the first time this class graph is ever adapted - hence the
# deterministic "add anything -> instant crash". Debug builds never minify, which is why
# it never reproduced locally.
# A class-level -keep forbids obfuscation, shrinking AND class merging for the whole
# serialized model graph. domain.model is 8 small pure-data files; the APK cost is
# negligible, and every future model field is covered by construction.
-keep class com.example.domain.model.** { *; }
-keep class com.ahstudio.audio.master.integration.MasterAudioSettings { *; }
-keep class com.ahstudio.audio.master.dsp.eq.EqualizerBand { *; }

# Compose tooling-free release is fine, but keep the runtime metadata R8 needs
# (consumer rules normally cover this; these lines are defence in depth).
-dontwarn org.slf4j.**

# ---------------------------------------------------------------------------
# ML Kit component registry (Body Effects segmentation NPE, release-only)
# ---------------------------------------------------------------------------
# Symptom: on R8-minified release builds every ML Kit getClient() for the person
# segmentation engines died with a BARE NullPointerException, while the identical
# unminified debug build on the same device worked:
#   bundled selfie model: NullPointerException: Attempt to invoke virtual method
#     'Object q3.t0(Object)' on a null object reference
#   play-services subject model: NullPointerException: Attempt to read from field
#     'h28 fm7.a' on a null object reference in method 'mu7 qba.a(xc5)'
# (qba.a = SubjectSegmentation.getClient, q3 = the selfie component interface,
#  fm7 = the subject component interface after renaming.)
#
# Root cause (reproduced on a CI emulator with both builds): ML Kit registers its
# engines through a reflection-driven component registry — manifest metadata names a
# registrar, firebase-components does Class.forName(registrar), the registrar returns
# Components keyed by INTERNAL interface classes, and getClient() resolves its engine
# through MlKitContext.get(sameInterfaceClass). Under R8 shrinking/merging the
# registration side and the lookup side stopped resolving to the same component for
# the two segmentation engines: AbstractComponentContainer.get() returned null and
# getClient() dereferenced it. Nothing else was wrong: metadata, registrars and
# MlKitContext init were all present in the shipped APK.
#
# Fix: keep the whole component machinery and the segmentation internals so
# registration and lookup stay on the same classes. NOTE (2026-10-30): this fixed
# ONLY segmentation — see the follow-up block below for the face / pose / object
# families, whose internal components still needed their own keeps. (Measured APK
# cost is small; these packages are tiny compared to the models they ship.)
-keep class com.google.firebase.components.** { *; }
-keep class com.google.mlkit.common.** { *; }
-keep class com.google.mlkit.vision.common.** { *; }
-keep class com.google.mlkit.vision.segmentation.** { *; }
-keep class com.google.mlkit.vision.segmentation.subject.** { *; }
-keep class com.google.firebase.encoders.** { *; }
-keep class com.google.android.datatransport.** { *; }

# ---------------------------------------------------------------------------
# Motion Tracking engines: face / pose / object / face-mesh (release-only)
# ---------------------------------------------------------------------------
# Same failure family as the segmentation NPE above, and PROVEN the same way:
# the segmentation keeps fixed ONLY segmentation. The Oct-28 device screenshot
# ("No face detected in video" with four clearly visible faces) landed AFTER
# the registry keep, and the debug emulator run of MotionTrackingFaceDeviceTest
# passes while the R8-minified side-loaded release kept failing — because each
# detector family registers its OWN internal component interfaces under
# com.google.android.gms.internal.mlkit_vision_<family>, which the shared
# com.google.mlkit.common keep does not pin. Keep every family's public and
# internal machinery so registrar-side and lookup-side classes stay identical.
-keep class com.google.mlkit.vision.face.** { *; }
-keep class com.google.mlkit.vision.face.mesh.** { *; }
-keep class com.google.mlkit.vision.pose.** { *; }
-keep class com.google.mlkit.vision.objects.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_common.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_face.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_pose.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_object_detection.** { *; }
-keep class com.google.android.gms.internal.mlkit_vision_subject_segmentation.** { *; }

# The motion-tracking-diag workflow runs the device tests against THIS minified
# build (-PminifiedDeviceTests). Keep the production entry points those tests call
# so the minified variant never strips/renames what the test APK links against —
# the tests must exercise the real shipped code, and a NoSuchMethodError would be
# a false "R8 broke detection" verdict.
-keep class com.example.engine.ai.MotionTrackerEngine { *; }
-keep class com.example.engine.ai.NormalizedRect { *; }
-keep class com.example.engine.ai.LiveDetection { *; }
-keep class com.example.engine.ai.TrackingCategory { *; }
-keep class com.example.engine.ai.MotionKeyframe { *; }
-keep class com.example.engine.ai.TrackingResult { *; }
-keep class com.example.engine.ai.tracking.TrackingSampler { *; }

# errorprone annotations (reached through the androidTest toolchain when the test APK is
# minified against the release variant) reference JDK-only javax.lang.model classes that
# never exist on Android. Harmless at runtime — they are compile-time annotation metadata —
# but fatal to R8 without -dontwarn (proven by diag run 40994201579:
# ':app:minifyReleaseAndroidTestWithR8' failed on Missing class javax.lang.model.element.Modifier).
-dontwarn javax.lang.model.**
-dontwarn javax.annotation.processing.**
-dontwarn javax.tools.**

# androidx.test's MonitoringInstrumentation instantiates the Application through
# AppComponentFactoryRegistry INSIDE the app process, before the instrumentation
# APK joins the classpath. R8's intrinsic-inlining can drop
# kotlin.jvm.internal.Intrinsics from the minified app entirely (nothing in the
# shipped code still references it after call-removal), which crashes every
# instrumented run against the minified build with
#   ClassNotFoundException: kotlin.jvm.internal.Intrinsics
# before any test executes (diag run 41000104783). Keeping one tiny stdlib class
# makes the minified build instrumentable; it changes nothing at runtime.
-keep class kotlin.jvm.internal.Intrinsics { *; }
-keep class kotlin.jvm.internal.DefaultConstructorMarker { *; }
