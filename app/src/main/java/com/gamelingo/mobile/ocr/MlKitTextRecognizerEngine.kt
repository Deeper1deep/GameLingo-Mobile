package com.gamelingo.mobile.ocr

import com.gamelingo.mobile.core.capture.OcrReadingOrder
import com.gamelingo.mobile.core.capture.PixelRect
import com.gamelingo.mobile.core.capture.RecognizedBlock
import com.gamelingo.mobile.core.capture.RecognizedWord
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/**
 * ML Kit text recognizer for [com.gamelingo.mobile.translate.TranslationLanguages.CURRENT]'s
 * OCR script (Latin, for English): fully on-device, no model download at
 * runtime. A source language in another script needs a different recogniser
 * here, chosen from that central definition — not a second hard-coded pair.
 */
@Singleton
class MlKitTextRecognizerEngine @Inject constructor() : TextRecognizerEngine {

    private val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)

    override suspend fun recognize(image: InputImage): String =
        processSafely(image) { result ->
            // Geometric reading order, not ML Kit's segmentation order. If
            // any block has no box its place in that order is unknowable, so
            // fall back to the recogniser's own full text rather than drop it.
            val (blocks, complete) = mapBlocks(result)
            if (complete && blocks.isNotEmpty()) OcrReadingOrder.joinText(blocks) else result.text
        }

    override suspend fun recognizeBlocks(image: InputImage): List<RecognizedBlock> =
        processSafely(image) { result -> OcrReadingOrder.sorted(mapBlocks(result).first) }

    /**
     * Maps ML Kit blocks to [RecognizedBlock]s. Inside a block, lines and
     * words are re-ordered geometrically (top line first, left word first):
     * ML Kit returns them in segmentation order, which can scramble a
     * wrapped or two-column subtitle. The flag is false when a block had no
     * bounding box and was dropped.
     */
    private fun mapBlocks(result: Text): Pair<List<RecognizedBlock>, Boolean> {
        var complete = true
        val blocks = result.textBlocks.mapNotNull { block ->
            val box = block.boundingBox
            if (box == null) {
                complete = false
                return@mapNotNull null
            }
            val lineBlocks = block.lines.mapNotNull { line ->
                val lb = line.boundingBox ?: return@mapNotNull null
                RecognizedBlock(line.text, PixelRect(lb.left, lb.top, lb.right, lb.bottom))
            }
            val words = block.lines.flatMap { line ->
                line.elements.mapNotNull { element ->
                    val wb = element.boundingBox ?: return@mapNotNull null
                    RecognizedWord(element.text, PixelRect(wb.left, wb.top, wb.right, wb.bottom))
                }
            }
            RecognizedBlock(
                text = if (lineBlocks.isNotEmpty()) {
                    OcrReadingOrder.joinText(lineBlocks)
                } else {
                    block.text
                },
                rect = PixelRect(box.left, box.top, box.right, box.bottom),
                // ML Kit documents 0 as "unavailable" (older Play services), so zeros are not scores.
                confidence = com.gamelingo.mobile.core.capture.meanKnownConfidence(block.lines.map { it.confidence }),
                words = OcrReadingOrder.sorted(words.map { RecognizedBlock(it.text, it.rect) })
                    .map { RecognizedWord(it.text, it.rect) },
            )
        }
        return blocks to complete
    }

    /**
     * Awaits the ML Kit task to full completion, even when the caller is
     * cancelled mid-flight. The native task may still be reading the image's
     * bitmap after the coroutine resumes; returning early lets the caller
     * recycle that bitmap while ML Kit reads it, which is a native
     * use-after-free. So on cancellation we first wait (uncancellably) for
     * the task to settle, then rethrow the cancellation.
     */
    private suspend fun <T> processSafely(image: InputImage, map: (Text) -> T): T {
        val task = recognizer.process(image)
        val result = try {
            suspendCancellableCoroutine<Result<T>> { continuation ->
                task.addOnSuccessListener { value ->
                    continuation.resume(Result.success(map(value)))
                }
                task.addOnFailureListener { error ->
                    continuation.resume(Result.failure(error))
                }
                task.addOnCanceledListener {
                    continuation.resumeWithException(
                        CancellationException("recognition task cancelled"),
                    )
                }
            }
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { task.awaitSettled() }
            throw cancelled
        }
        return result.getOrThrow()
    }

    /** Resumes once the task has finished in any state (immediate when already done). */
    private suspend fun Task<*>.awaitSettled() =
        suspendCancellableCoroutine<Unit> { continuation ->
            addOnCompleteListener { continuation.resume(Unit) }
        }

    override fun close() {
        recognizer.close()
    }
}
