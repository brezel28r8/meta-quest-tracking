package com.questhandlab

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker

/**
 * Duenner Wrapper um den MediaPipe HandLandmarker.
 * Jede Hand = FloatArray(42): x0,y0,x1,y1,... (21 Landmarks, normiert 0..1 relativ zum Bild).
 */
class HandTracker(context: Context) {

    private val landmarker: HandLandmarker
    private var lastTs = 0L

    init {
        val base = BaseOptions.builder()
            .setModelAssetPath("hand_landmarker.task")
            .build()
        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.VIDEO)
            .setNumHands(2)
            // Niedrige Schwellen, damit auch schwache/dunkle Haende erkannt werden
            .setMinHandDetectionConfidence(0.35f)
            .setMinHandPresenceConfidence(0.35f)
            .setMinTrackingConfidence(0.35f)
            .build()
        landmarker = HandLandmarker.createFromOptions(context, options)
    }

    fun detect(bitmap: Bitmap): List<FloatArray> {
        var ts = SystemClock.uptimeMillis()
        if (ts <= lastTs) ts = lastTs + 1
        lastTs = ts
        return try {
            val result = landmarker.detectForVideo(BitmapImageBuilder(bitmap).build(), ts)
            result.landmarks().map { hand ->
                val xy = FloatArray(hand.size * 2)
                for (i in hand.indices) {
                    xy[2 * i] = hand[i].x()
                    xy[2 * i + 1] = hand[i].y()
                }
                xy
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    fun close() {
        try {
            landmarker.close()
        } catch (_: Exception) {
        }
    }
}
