package com.gamelingo.mobile.capture

import android.graphics.Bitmap

/**
 * One downscaled copy of the latest captured frame, handed to the region
 * selector in app-window mode so the rectangle is drawn on what OCR really
 * sees (the window content), not on the display. Only produced while the
 * selector asks for it; held in memory, never written to disk.
 *
 * Ownership is explicit, because the capture service recycles its frame
 * bitmap as soon as the frame is processed:
 *  - [publish] always stores an independent copy. `createScaledBitmap`
 *    returns the SOURCE bitmap itself when the size already matches, so a
 *    same-size frame is copied explicitly; the stored bitmap is never the
 *    caller's frame.
 *  - The bus owns the stored copy until [take] hands it over. Replacing or
 *    clearing an untaken copy recycles it.
 *  - [take] transfers ownership to the caller, who must recycle it when
 *    done. The bus keeps no reference, so nothing here can recycle a
 *    bitmap the selector is still drawing.
 */
object FrameSnapshotBus {
    @Volatile var wanted: Boolean = false
    @Volatile private var latest: Bitmap? = null
    private const val MAX_SIDE = 960

    /** Stores an independent downscaled copy of [frame]. @return true when stored. */
    @Synchronized fun publish(frame: Bitmap): Boolean {
        if (frame.isRecycled) return false
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(frame.width, frame.height))
        val w = (frame.width * scale).toInt().coerceAtLeast(1)
        val h = (frame.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(frame, w, h, true)
        // createScaledBitmap may return the source itself (same size): that
        // bitmap belongs to the caller and is about to be recycled, so make
        // a real copy in that case.
        val copy = if (scaled === frame) {
            frame.copy(frame.config ?: Bitmap.Config.ARGB_8888, false)
        } else {
            scaled
        } ?: return false
        val previous = latest
        latest = copy
        // The previous copy was never taken (take clears the slot), so the
        // bus still owns it and can release it.
        if (previous != null && previous !== copy && !previous.isRecycled) {
            previous.recycle()
        }
        return true
    }

    /**
     * Hands the stored copy to the caller and forgets it. The caller owns
     * the returned bitmap and must recycle it; it will not be recycled here.
     */
    @Synchronized fun take(): Bitmap? {
        val bitmap = latest
        latest = null
        return bitmap
    }

    /** Drops any untaken copy (recycling it) and stops asking for frames. */
    @Synchronized fun clear() {
        wanted = false
        val bitmap = latest
        latest = null
        if (bitmap != null && !bitmap.isRecycled) bitmap.recycle()
    }
}
