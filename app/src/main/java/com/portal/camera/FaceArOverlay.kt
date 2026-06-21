/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

@Composable
fun FaceArOverlay(faces: List<FaceData>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val glassesBitmap = remember {
        BitmapFactory.decodeResource(context.resources, R.drawable.sunglasses).asImageBitmap()
    }
    Canvas(modifier = modifier.fillMaxSize()) {
        faces.forEach { face ->
            val leftEye  = face.leftEye  ?: return@forEach
            val rightEye = face.rightEye ?: return@forEach

            // ML Kit returns landmarks in the rotated (upright) image coordinate space.
            // Swap width/height when rotation is 90° or 270°.
            val correctedW = if (face.rotationDegrees == 90 || face.rotationDegrees == 270)
                face.imageHeight.toFloat() else face.imageWidth.toFloat()
            val correctedH = if (face.rotationDegrees == 90 || face.rotationDegrees == 270)
                face.imageWidth.toFloat() else face.imageHeight.toFloat()

            val sx = size.width  / correctedW
            val sy = size.height / correctedH

            // Front camera sensor data is unmirrored; flip X to match the mirrored preview.
            drawGlasses(
                leftEye       = Offset(size.width - leftEye.x  * sx, leftEye.y  * sy),
                rightEye      = Offset(size.width - rightEye.x * sx, rightEye.y * sy),
                glassesBitmap = glassesBitmap
            )
        }
    }
}

private fun DrawScope.drawGlasses(leftEye: Offset, rightEye: Offset, glassesBitmap: ImageBitmap) {
    val eyeDist    = hypot(rightEye.x - leftEye.x, rightEye.y - leftEye.y)
    val angleDeg   = Math.toDegrees(
        atan2(rightEye.y - leftEye.y, rightEye.x - leftEye.x).toDouble()
    ).toFloat()

    // Scale image so its width spans ~2.5× the eye distance.
    val targetWidth  = eyeDist * 2.5f
    val targetHeight = targetWidth * glassesBitmap.height / glassesBitmap.width

    val midX = (leftEye.x + rightEye.x) / 2f
    val midY = (leftEye.y + rightEye.y) / 2f

    rotate(degrees = angleDeg, pivot = Offset(midX, midY)) {
        drawImage(
            image     = glassesBitmap,
            dstOffset = IntOffset(
                (midX - targetWidth  / 2f).roundToInt(),
                (midY - targetHeight / 2f).roundToInt()
            ),
            dstSize   = IntSize(targetWidth.roundToInt(), targetHeight.roundToInt())
        )
    }
}