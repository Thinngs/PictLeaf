package com.eidric.imagetopdf.ui.scanner

import com.eidric.imagetopdf.scanner.processing.QuadOrigin
import com.eidric.imagetopdf.scanner.processing.ScanPageSpec

/**
 * Shared by preview and commit within one editing session, serialized by the editor mutex.
 * Measurement uses source geometry and AutoTone parameters only. Retain one result without
 * pixels, and always overlay the latest rotation, enhancement and review decision.
 */
internal class DraftSpecResolver(private val processor: ScanPageProcessor) {
    private var measuredBase: ScanPageSpec? = null
    private var measured: ScanPageSpec? = null

    suspend fun resolve(editor: ScanEditorDraft): ScanPageSpec {
        val base = editor.baseSpec
        val geometricSpec = if (editor.cropIntentChanged) {
            val seed = base.copy(enhancement = editor.enhancement)
            val cached = measured
            val remeasured = if (
                measuredBase === base && cached != null &&
                cached.quad.corners == editor.quad.corners &&
                cached.enhancement.autoTone == editor.enhancement.autoTone
            ) {
                cached
            } else {
                processor.recomputeAutoTone(seed, editor.quad).also {
                    measuredBase = base
                    measured = it
                }
            }
            // The crop the user chose (a hand drawn quad, or the explicit
            // "use the whole image" decision) *is* the review decision: the
            // origin and the confirmation flag always change together.
            //
            // The decision is driven by the crop intent, not by the corner
            // coordinates alone: an AUTO page whose detected quad already equals
            // the complete image still has to become FULL_FRAME when the user
            // asks for the whole image, even though the quad is unchanged.
            remeasured.copy(
                quadOrigin = if (ScanPageSpec.isFullFrame(editor.quad)) {
                    QuadOrigin.FULL_FRAME
                } else {
                    QuadOrigin.MANUAL
                },
                reviewConfirmed = true
            )
        } else {
            base
        }
        return geometricSpec.copy(
            enhancement = editor.enhancement,
            quarterTurns = editor.quarterTurns
        )
    }
}
