/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.graphics.PointF
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import com.google.mlkit.vision.face.FaceLandmark

data class FaceData(
    val leftEye: PointF?,
    val rightEye: PointF?,
    val rotationDegrees: Int,
    val imageWidth: Int,
    val imageHeight: Int
)

class FaceTracker {
    private val detector = FaceDetection.getClient(
        FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setLandmarkMode(FaceDetectorOptions.LANDMARK_MODE_ALL)
            .build()
    )

    @OptIn(ExperimentalGetImage::class)
    fun analyze(imageProxy: ImageProxy, onResult: (List<FaceData>) -> Unit) {
        val mediaImage = imageProxy.image ?: run { imageProxy.close(); return }
        val rotDeg = imageProxy.imageInfo.rotationDegrees
        val imgW   = imageProxy.width
        val imgH   = imageProxy.height
        val input  = InputImage.fromMediaImage(mediaImage, rotDeg)

        detector.process(input)
            .addOnSuccessListener { faces ->
                onResult(faces.map { face ->
                    FaceData(
                        leftEye        = face.getLandmark(FaceLandmark.LEFT_EYE)?.position,
                        rightEye       = face.getLandmark(FaceLandmark.RIGHT_EYE)?.position,
                        rotationDegrees = rotDeg,
                        imageWidth     = imgW,
                        imageHeight    = imgH
                    )
                })
            }
            .addOnCompleteListener { imageProxy.close() }
    }

    fun close() = detector.close()
}