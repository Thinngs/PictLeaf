package com.eidric.imagetopdf

import android.content.ComponentCallbacks2
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.eidric.imagetopdf.ui.main.MainScreen
import com.eidric.imagetopdf.ui.main.PdfExportViewModel
import com.eidric.imagetopdf.ui.scanner.ScannerViewModel
import com.eidric.imagetopdf.ui.theme.ImageToPDFTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "MainActivity"

class MainActivity : ComponentActivity() {

    /**
     * Retained across configuration changes, so an export that is already
     * running or waiting for the system document picker is not restarted.
     */
    private val exportViewModel: PdfExportViewModel by viewModels()

    /**
     * Activity scoped scanner session. It survives PDF <-> Scanner mode switches,
     * recomposition and configuration changes; the default factory provides the
     * [androidx.lifecycle.SavedStateHandle] required by the S4 restore path.
     */
    private val scannerViewModel: ScannerViewModel by viewModels()

    /**
     * Best effort persistence when the activity leaves the foreground. It never
     * blocks the main thread and it never treats a successful write as a
     * precondition for the in-memory page state.
     */
    private val flushScannerOnStop = object : DefaultLifecycleObserver {
        override fun onStop(owner: LifecycleOwner) {
            lifecycleScope.launch {
                // The write is best effort but must not be dropped just because
                // the activity is being destroyed right after this event.
                withContext(NonCancellable) {
                    try {
                        scannerViewModel.flushNow()
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(
                            TAG,
                            "Scanner session flush on stop failed: ${e.javaClass.simpleName}"
                        )
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        lifecycle.addObserver(flushScannerOnStop)
        enableEdgeToEdge()
        setContent {
            ImageToPDFTheme {
                MainScreen(
                    exportViewModel = exportViewModel,
                    scannerViewModel = scannerViewModel
                )
            }
        }
    }

    /**
     * Drops only the published preview references under memory pressure. It never
     * recycles a bitmap that the UI may still be drawing and never re-runs
     * detection; the grid rebuilds the previews when it becomes active again.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        when (level) {
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
            ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL,
            ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
            ComponentCallbacks2.TRIM_MEMORY_MODERATE,
            ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> scannerViewModel.trimMemory()
            else -> Unit // UI_HIDDEN alone need not invalidate every thumbnail.
        }
    }
}
