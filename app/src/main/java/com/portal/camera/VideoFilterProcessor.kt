/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.EGLExt
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

private const val VTAG = "VideoFilterProcessor"
private const val TIMEOUT_US = 10_000L

object VideoFilterProcessor {

    /**
     * Applies [filter]'s color matrix to the video at [inputUri] and writes the result back
     * in-place. Uses a two-pass approach: video is transcoded via OpenGL first, then audio
     * is remuxed from the original recording without decoding (no RAM buffering).
     */
    suspend fun process(
        context: Context,
        inputUri: Uri,
        filter: CameraFilter
    ): Boolean = withContext(Dispatchers.IO) {
        val ts = System.currentTimeMillis()
        val tempVideo = File(context.cacheDir, "vfp_vid_$ts.mp4")
        val tempFinal = File(context.cacheDir, "vfp_out_$ts.mp4")
        try {
            // Pass 1 — transcode video frames through GL color-matrix filter
            transcodeVideo(context, inputUri, tempVideo, filter)
            // Pass 2 — remux filtered video + original audio into final file
            remuxWithAudio(context, tempVideo, inputUri, tempFinal)
            // Write result back to the original URI
            context.contentResolver.openOutputStream(inputUri, "wt")?.use { out ->
                tempFinal.inputStream().use { it.copyTo(out) }
            }
            true
        } catch (e: Exception) {
            Log.e(VTAG, "Processing failed", e)
            false
        } finally {
            tempVideo.delete()
            tempFinal.delete()
        }
    }

    // ── Pass 1: video-only GL transcode ──────────────────────────────────────

    private fun transcodeVideo(
        context: Context,
        inputUri: Uri,
        outputFile: File,
        filter: CameraFilter,
    ) {
        val extractor = MediaExtractor().also { it.setDataSource(context, inputUri, null) }

        val videoTrackIdx = (0 until extractor.trackCount).firstOrNull { i ->
            extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: error("No video track found")

        val vf = extractor.getTrackFormat(videoTrackIdx)
        val width     = vf.getInteger(MediaFormat.KEY_WIDTH)
        val height    = vf.getInteger(MediaFormat.KEY_HEIGHT)
        val frameRate = runCatching { vf.getInteger(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(30)
        val bitRate   = runCatching { vf.getInteger(MediaFormat.KEY_BIT_RATE) }.getOrDefault(4_000_000)
        val colorMatrix = filter.colorMatrix ?: identityColorMatrix()
        val mirrorMode  = filter.mirrorMode.ordinal.toFloat()

        // Encoder
        val encFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, frameRate)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        encoder.configure(encFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val encoderSurface = encoder.createInputSurface()

        // EGL + GL
        val egl = EglCore()
        val eglSurface = egl.createWindowSurface(encoderSurface)
        egl.makeCurrent(eglSurface)
        val gl = GlRenderer(colorMatrix, mirrorMode)

        // SurfaceTexture → decoder output
        val texId = gl.createExternalTexture()
        val surfaceTexture = SurfaceTexture(texId).also { it.setDefaultBufferSize(width, height) }
        val decoderSurface = Surface(surfaceTexture)
        val frameReady = AtomicBoolean(false)
        surfaceTexture.setOnFrameAvailableListener { frameReady.set(true) }

        val decoder = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME)!!)
        decoder.configure(vf, decoderSurface, null, 0)

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var muxVideoTrack = -1
        var muxStarted = false

        extractor.selectTrack(videoTrackIdx)
        encoder.start()
        decoder.start()

        val decInfo = MediaCodec.BufferInfo()
        val encInfo = MediaCodec.BufferInfo()
        val stMatrix = FloatArray(16)
        var inputDone = false
        var decoderDone = false
        var encoderDone = false

        while (!encoderDone) {
            // Feed extractor data into decoder
            if (!inputDone) {
                val idx = decoder.dequeueInputBuffer(TIMEOUT_US)
                if (idx >= 0) {
                    val buf = decoder.getInputBuffer(idx)!!
                    val n = extractor.readSampleData(buf, 0)
                    if (n < 0) {
                        decoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputDone = true
                    } else {
                        decoder.queueInputBuffer(idx, 0, n, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }

            // Pull decoded frames → GL render → push to encoder surface
            if (!decoderDone) {
                val idx = decoder.dequeueOutputBuffer(decInfo, TIMEOUT_US)
                if (idx >= 0) {
                    val renderFrame = decInfo.size > 0 ||
                            (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) == 0
                    decoder.releaseOutputBuffer(idx, renderFrame)

                    if (renderFrame) {
                        val deadline = System.currentTimeMillis() + 200
                        while (!frameReady.get() && System.currentTimeMillis() < deadline) Thread.sleep(2)
                        if (frameReady.getAndSet(false)) {
                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(stMatrix)
                            egl.makeCurrent(eglSurface)
                            GLES20.glViewport(0, 0, width, height)
                            gl.draw(texId, stMatrix)
                            EGLExt.eglPresentationTimeANDROID(
                                egl.display, eglSurface,
                                decInfo.presentationTimeUs * 1_000
                            )
                            EGL14.eglSwapBuffers(egl.display, eglSurface)
                        }
                    }

                    if ((decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        encoder.signalEndOfInputStream()
                        decoderDone = true
                    }
                }
            }

            // Drain encoder → muxer
            var draining = true
            while (draining) {
                val idx = encoder.dequeueOutputBuffer(encInfo, 0)
                when {
                    idx == MediaCodec.INFO_TRY_AGAIN_LATER -> draining = false
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        muxVideoTrack = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxStarted = true
                    }
                    idx >= 0 -> {
                        val isConfig = (encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (muxStarted && encInfo.size > 0 && !isConfig) {
                            val buf = encoder.getOutputBuffer(idx)!!.apply {
                                position(encInfo.offset)
                                limit(encInfo.offset + encInfo.size)
                            }
                            muxer.writeSampleData(muxVideoTrack, buf, encInfo)
                        }
                        encoder.releaseOutputBuffer(idx, false)
                        if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true
                            draining = false
                        }
                    }
                }
            }
        }

        decoder.stop(); decoder.release()
        encoder.stop(); encoder.release()
        decoderSurface.release()
        surfaceTexture.release()
        encoderSurface.release()
        egl.releaseSurface(eglSurface)
        egl.release()
        extractor.release()
        muxer.stop(); muxer.release()
    }

    // ── Pass 2: combine filtered video + original audio ───────────────────────

    private fun remuxWithAudio(
        context: Context,
        videoFile: File,
        audioSourceUri: Uri,
        outputFile: File
    ) {
        val videoExt = MediaExtractor().also { it.setDataSource(videoFile.absolutePath) }
        val audioExt = MediaExtractor().also { it.setDataSource(context, audioSourceUri, null) }

        val videoTrack = (0 until videoExt.trackCount).firstOrNull { i ->
            videoExt.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
        } ?: error("No video track in transcoded file")

        val audioTrack = (0 until audioExt.trackCount).firstOrNull { i ->
            audioExt.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        }

        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        videoExt.selectTrack(videoTrack)
        val muxVideo = muxer.addTrack(videoExt.getTrackFormat(videoTrack))
        var muxAudio = -1
        if (audioTrack != null) {
            audioExt.selectTrack(audioTrack)
            muxAudio = muxer.addTrack(audioExt.getTrackFormat(audioTrack))
        }
        muxer.start()

        val buf = ByteBuffer.allocate(1024 * 1024)
        val info = MediaCodec.BufferInfo()

        // Copy video track
        while (true) {
            val n = videoExt.readSampleData(buf, 0)
            if (n < 0) break
            info.set(0, n, videoExt.sampleTime, extractorFlagsToCodecFlags(videoExt.sampleFlags))
            muxer.writeSampleData(muxVideo, buf, info)
            videoExt.advance()
        }

        // Copy audio track (stream directly — no RAM buffering)
        if (muxAudio >= 0) {
            while (true) {
                val n = audioExt.readSampleData(buf, 0)
                if (n < 0) break
                info.set(0, n, audioExt.sampleTime, extractorFlagsToCodecFlags(audioExt.sampleFlags))
                muxer.writeSampleData(muxAudio, buf, info)
                audioExt.advance()
            }
        }

        videoExt.release()
        audioExt.release()
        muxer.stop(); muxer.release()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun extractorFlagsToCodecFlags(sampleFlags: Int): Int {
        var flags = 0
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
            flags = flags or MediaCodec.BUFFER_FLAG_KEY_FRAME
        if (sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0)
            flags = flags or MediaCodec.BUFFER_FLAG_PARTIAL_FRAME
        return flags
    }

    private fun identityColorMatrix() = FloatArray(20).also {
        it[0] = 1f; it[6] = 1f; it[12] = 1f; it[18] = 1f
    }
}

// ── EGL context — tries EGL_RECORDABLE_ANDROID, falls back if unsupported ────

private class EglCore {
    val display: EGLDisplay
    private val context: EGLContext
    private val config: EGLConfig

    init {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        check(EGL14.eglInitialize(display, IntArray(2), 0, IntArray(2), 1)) { "eglInitialize failed" }

        // EGL_RECORDABLE_ANDROID (0x3142) is required to write to an encoder Surface on most
        // devices, but not all implementations expose it. Try with it first, fall back without.
        config = chooseConfig(recordable = true)
            ?: chooseConfig(recordable = false)
                    ?: error("No suitable EGL config found")

        context = EGL14.eglCreateContext(
            display, config, EGL14.EGL_NO_CONTEXT,
            intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0
        )
        check(context != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }
    }

    private fun chooseConfig(recordable: Boolean): EGLConfig? {
        val attribs = buildList {
            addAll(listOf(
                EGL14.EGL_RED_SIZE,         8,
                EGL14.EGL_GREEN_SIZE,       8,
                EGL14.EGL_BLUE_SIZE,        8,
                EGL14.EGL_ALPHA_SIZE,       8,
                EGL14.EGL_RENDERABLE_TYPE,  EGL14.EGL_OPENGL_ES2_BIT,
            ))
            if (recordable) addAll(listOf(0x3142 /* EGL_RECORDABLE_ANDROID */, 1))
            add(EGL14.EGL_NONE)
        }.toIntArray()

        val configs = arrayOfNulls<EGLConfig>(1)
        val count   = IntArray(1)
        EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0)
        return if (count[0] > 0) configs[0] else null
    }

    fun createWindowSurface(surface: Any): EGLSurface =
        EGL14.eglCreateWindowSurface(display, config, surface, intArrayOf(EGL14.EGL_NONE), 0)

    fun makeCurrent(surface: EGLSurface) =
        EGL14.eglMakeCurrent(display, surface, surface, context)

    fun releaseSurface(surface: EGLSurface) = EGL14.eglDestroySurface(display, surface)

    fun release() {
        EGL14.eglDestroyContext(display, context)
        EGL14.eglTerminate(display)
    }
}

// ── GLSL renderer — samples OES external texture, applies 4×5 color matrix ───

private class GlRenderer(
    private val colorMatrix: FloatArray,
    private val mirrorMode: Float = 0f
) {

    private val program: Int
    private val posHandle: Int
    private val texCoordHandle: Int
    private val mvpHandle: Int
    private val stHandle: Int
    private val texHandle: Int
    private val cmHandle: Int
    private val mirrorHandle: Int
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    private val quadVerts    = floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val quadTexCoords = floatArrayOf( 0f,  0f, 1f,  0f,  0f, 1f, 1f, 1f)

    private val quadBuf = ByteBuffer.allocateDirect(quadVerts.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().also { it.put(quadVerts).rewind() }
    private val texBuf  = ByteBuffer.allocateDirect(quadTexCoords.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().also { it.put(quadTexCoords).rewind() }

    init {
        val vs = compile(GLES20.GL_VERTEX_SHADER,   VERT_SRC)
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAG_SRC)
        program = GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
        posHandle      = GLES20.glGetAttribLocation(program,  "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program,  "aTexCoord")
        mvpHandle      = GLES20.glGetUniformLocation(program, "uMVPMatrix")
        stHandle       = GLES20.glGetUniformLocation(program, "uSTMatrix")
        texHandle      = GLES20.glGetUniformLocation(program, "sTexture")
        cmHandle       = GLES20.glGetUniformLocation(program, "uColorMatrix")
        mirrorHandle   = GLES20.glGetUniformLocation(program, "uMirrorMode")
    }

    fun createExternalTexture(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, ids[0])
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        return ids[0]
    }

    fun draw(texId: Int, stMatrix: FloatArray) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        GLES20.glUseProgram(program)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glUniform1i(texHandle, 0)
        GLES20.glUniformMatrix4fv(mvpHandle, 1, false, identity,  0)
        GLES20.glUniformMatrix4fv(stHandle,  1, false, stMatrix,  0)
        GLES20.glUniform1fv(cmHandle, 20, colorMatrix, 0)
        GLES20.glUniform1f(mirrorHandle, mirrorMode)

        GLES20.glEnableVertexAttribArray(posHandle)
        GLES20.glVertexAttribPointer(posHandle, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texBuf)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(posHandle)
        GLES20.glDisableVertexAttribArray(texCoordHandle)
    }

    private fun compile(type: Int, src: String) = GLES20.glCreateShader(type).also {
        GLES20.glShaderSource(it, src)
        GLES20.glCompileShader(it)
    }

    companion object {
        // STMatrix applied in fragment shader so mirror can be done in screen-space first.
        private val VERT_SRC = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            uniform mat4 uMVPMatrix;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTexCoord   = aTexCoord;
            }
        """.trimIndent()

        // 1. Mirror in screen-space. 2. Apply STMatrix. 3. Sample. 4. Colour matrix.
        // uMirrorMode: 0=none, 1=vertical split, 2=horizontal split.
        private val FRAG_SRC = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying vec2 vTexCoord;
            uniform samplerExternalOES sTexture;
            uniform mat4  uSTMatrix;
            uniform float uColorMatrix[20];
            uniform float uMirrorMode;
            void main() {
                vec2 sc = vTexCoord;
                float vSplit = step(0.5, uMirrorMode) * (1.0 - step(1.5, uMirrorMode));
                sc.x = mix(sc.x, 0.5 - abs(sc.x - 0.5), vSplit);
                float hSplit = step(1.5, uMirrorMode);
                sc.y = mix(sc.y, 0.5 - abs(sc.y - 0.5), hSplit);
                vec2 uv = (uSTMatrix * vec4(sc, 0.0, 1.0)).xy;
                vec4 c  = texture2D(sTexture, uv);
                float r = uColorMatrix[0] *c.r + uColorMatrix[1] *c.g + uColorMatrix[2] *c.b + uColorMatrix[3] *c.a + uColorMatrix[4] /255.0;
                float g = uColorMatrix[5] *c.r + uColorMatrix[6] *c.g + uColorMatrix[7] *c.b + uColorMatrix[8] *c.a + uColorMatrix[9] /255.0;
                float b = uColorMatrix[10]*c.r + uColorMatrix[11]*c.g + uColorMatrix[12]*c.b + uColorMatrix[13]*c.a + uColorMatrix[14]/255.0;
                gl_FragColor = vec4(clamp(r,0.0,1.0), clamp(g,0.0,1.0), clamp(b,0.0,1.0), c.a);
            }
        """.trimIndent()
    }
}
