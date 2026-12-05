package app.pi.benchmark

import android.content.Intent
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Cold-start timing for the launcher activity.
 *
 * The launcher entry is `app.pi.MainActivity` — `app/src/main/AndroidManifest.xml` declares
 * `android:name=".MainActivity"` on the only `MAIN`/`LAUNCHER` intent-filter, in the
 * `app.pi` namespace / applicationId, so the fully qualified name is `app.pi.MainActivity`.
 *
 * `StartupMode.COLD` kills the process between iterations, so this measures the whole
 * `PiApplication.onCreate` → `MainActivity.onCreate` → first `PiRoot` composition path
 * that `app/src/main/baseline-prof.txt` is meant to make AOT-compiled.
 */
@RunWith(AndroidJUnit4::class)
class StartupBenchmark {

    @get:Rule
    val benchmarkRule = MacrobenchmarkRule()

    @Test
    fun startup() = benchmarkRule.measureRepeated(
        packageName = "app.pi",
        metrics = listOf(StartupTimingMetric()),
        startupMode = StartupMode.COLD,
        iterations = 10,
    ) {
        pressHome()
        startActivityAndWait(
            Intent(Intent.ACTION_MAIN).apply {
                setClassName("app.pi", "app.pi.MainActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )
    }
}
