/*
 * Copyright (c) Meta Platforms, Inc. and affiliates.
 *
 * This source code is licensed under the MIT license found in the
 * LICENSE file in the root directory of this source tree.
 */

package com.meta.portal.sampleapp

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

/**
 * A [GLSurfaceView] that receives the camera feed on an OES external texture and renders it
 * through a GLSL shader that applies both a colour matrix and a split-mirror effect in a single
 * pass. Replaces [androidx.camera.view.PreviewView] so that preview and recording use the same
 * filter pipeline.
 *
 * Usage:
 *  1. Set [onSurfaceAvailable] before the view is attached.
 *  2. When the callback fires, pass the [SurfaceTexture] to CameraX via
 *     `Preview.setSurfaceProvider`.
 *  3. Call [updateFilter] whenever the user picks a new filter.
 *  4. Forward [onPause]/[onResume] from the hosting lifecycle.
 */
class CameraGLSurfaceView(context: Context) : GLSurfaceView(context) {

    /** Main-thread callback: fires once the OES texture is ready to accept camera frames. */
    var onSurfaceAvailable: ((SurfaceTexture) -> Unit)? = null

    /** Current filter; reads are on the GL thread, writes come from the main thread. */
    @Volatile var currentFilter: CameraFilter = CameraFilter.NONE

    /**
     * Clockwise degrees to rotate the preview output, as reported by
     * [androidx.camera.core.SurfaceRequest.setTransformationInfoListener].
     * CameraX does not rotate pixel data for custom surfaces — the app must apply this.
     */
    @Volatile private var previewRotation: Int = 0

    fun setPreviewRotation(degrees: Int) {
        previewRotation = degrees
        requestRender()
    }

    // ── GL state (touched only on the GL thread) ──────────────────────────────
    private var surfaceTexture: SurfaceTexture? = null
    private var texId = 0
    private var program = 0

    // Attribute / uniform handles
    private var hPosition    = 0
    private var hTexCoord    = 0
    private var hMVP         = 0
    private var hSTMatrix    = 0
    private var hColorMatrix = 0
    private var hMirrorMode  = 0
    private var hSTexture    = 0

    private val stMatrix = FloatArray(16)
    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

    // Full-screen quad (clip space) + UV coords
    private val quadVerts = floatArrayOf(-1f, -1f,  1f, -1f,  -1f, 1f,  1f, 1f)
    private val quadUV    = floatArrayOf( 0f,  0f,  1f,  0f,   0f, 1f,  1f, 1f)
    private val vertBuf = ByteBuffer.allocateDirect(quadVerts.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().also { it.put(quadVerts).rewind() }
    private val uvBuf   = ByteBuffer.allocateDirect(quadUV.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().also { it.put(quadUV).rewind() }

    // ── Renderer ──────────────────────────────────────────────────────────────

    private val renderer = object : Renderer {

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            GLES20.glClearColor(0f, 0f, 0f, 1f)

            // ── External OES texture (receives camera frames) ────────────────
            val ids = IntArray(1)
            GLES20.glGenTextures(1, ids, 0)
            texId = ids[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)

            // ── Shader program ───────────────────────────────────────────────
            program = buildProgram(VERT_SRC, FRAG_SRC)
            hPosition    = GLES20.glGetAttribLocation(program,  "aPosition")
            hTexCoord    = GLES20.glGetAttribLocation(program,  "aTexCoord")
            hMVP         = GLES20.glGetUniformLocation(program, "uMVPMatrix")
            hSTMatrix    = GLES20.glGetUniformLocation(program, "uSTMatrix")
            hColorMatrix = GLES20.glGetUniformLocation(program, "uColorMatrix")
            hMirrorMode  = GLES20.glGetUniformLocation(program, "uMirrorMode")
            hSTexture    = GLES20.glGetUniformLocation(program, "sTexture")

            // ── SurfaceTexture → signal main thread ──────────────────────────
            surfaceTexture = SurfaceTexture(texId).apply {
                setOnFrameAvailableListener { requestRender() }
            }
            post { onSurfaceAvailable?.invoke(surfaceTexture!!) }
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            GLES20.glViewport(0, 0, width, height)
        }

        override fun onDrawFrame(gl: GL10?) {
            val st = surfaceTexture ?: return
            st.updateTexImage()
            st.getTransformMatrix(stMatrix)

            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)

            val filter = currentFilter
            val cm = filter.colorMatrix ?: IDENTITY_CM

            // Positive angle = CCW vertex rotation = CW image appearance, matching
            // Android View.rotation convention used by CameraX TransformationInfo.
            val mvp = if (previewRotation == 0) identity else FloatArray(16).also {
                Matrix.setIdentityM(it, 0)
                Matrix.rotateM(it, 0, previewRotation.toFloat(), 0f, 0f, 1f)
            }

            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
            GLES20.glUniform1i(hSTexture, 0)
            GLES20.glUniformMatrix4fv(hMVP,      1, false, mvp, 0)
            GLES20.glUniformMatrix4fv(hSTMatrix,  1, false, stMatrix, 0)
            GLES20.glUniform1fv(hColorMatrix,    20, cm, 0)
            GLES20.glUniform1f(hMirrorMode, filter.mirrorMode.ordinal.toFloat())

            GLES20.glEnableVertexAttribArray(hPosition)
            GLES20.glVertexAttribPointer(hPosition, 2, GLES20.GL_FLOAT, false, 0, vertBuf)
            GLES20.glEnableVertexAttribArray(hTexCoord)
            GLES20.glVertexAttribPointer(hTexCoord, 2, GLES20.GL_FLOAT, false, 0, uvBuf)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(hPosition)
            GLES20.glDisableVertexAttribArray(hTexCoord)
        }
    }

    init {
        setEGLContextClientVersion(2)
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** Call from the main thread whenever the selected filter changes. */
    fun updateFilter(filter: CameraFilter) {
        currentFilter = filter
        requestRender()
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private fun buildProgram(vertSrc: String, fragSrc: String): Int {
        val vs = GLES20.glCreateShader(GLES20.GL_VERTEX_SHADER).also {
            GLES20.glShaderSource(it, vertSrc); GLES20.glCompileShader(it)
        }
        val fs = GLES20.glCreateShader(GLES20.GL_FRAGMENT_SHADER).also {
            GLES20.glShaderSource(it, fragSrc); GLES20.glCompileShader(it)
        }
        return GLES20.glCreateProgram().also {
            GLES20.glAttachShader(it, vs)
            GLES20.glAttachShader(it, fs)
            GLES20.glLinkProgram(it)
        }
    }

    companion object {
        private val IDENTITY_CM = FloatArray(20).also {
            it[0] = 1f; it[6] = 1f; it[12] = 1f; it[18] = 1f
        }

        /**
         * Vertex shader passes raw screen-space UV (0–1) to the fragment shader WITHOUT
         * applying STMatrix. That happens in the fragment shader so the mirror can be applied
         * in screen-space first, then the camera transform is layered on top.
         */
        private val VERT_SRC = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying   vec2 vTexCoord;
            uniform   mat4 uMVPMatrix;
            void main() {
                gl_Position = uMVPMatrix * aPosition;
                vTexCoord   = aTexCoord;
            }
        """.trimIndent()

        /**
         * Fragment shader:
         *  1. Apply split-mirror in screen-space (before the camera's ST transform).
         *  2. Apply [uSTMatrix] to map to actual OES texture coordinates.
         *  3. Sample the camera texture.
         *  4. Apply the 4×5 [uColorMatrix].
         *
         * Mirror maths — "vertical split" (left half normal, right half = mirror of left):
         *   u_new = 0.5 − |u − 0.5|
         * "Horizontal split" is the same idea applied to v.
         *
         * [uMirrorMode]: 0 = none, 1 = vertical split, 2 = horizontal split.
         */
        private val FRAG_SRC = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;

            varying vec2              vTexCoord;
            uniform samplerExternalOES sTexture;
            uniform mat4              uSTMatrix;
            uniform float             uColorMatrix[20];
            uniform float             uMirrorMode;

            void main() {
                vec2 sc = vTexCoord;

                // Vertical split: right half mirrors left half
                float vSplit = step(0.5, uMirrorMode) * (1.0 - step(1.5, uMirrorMode));
                sc.x = mix(sc.x, 0.5 - abs(sc.x - 0.5), vSplit);

                // Horizontal split: bottom half mirrors top half
                float hSplit = step(1.5, uMirrorMode);
                sc.y = mix(sc.y, 0.5 - abs(sc.y - 0.5), hSplit);

                // Camera transform (handles rotation / flip from sensor orientation)
                vec2 uv = (uSTMatrix * vec4(sc, 0.0, 1.0)).xy;
                vec4 c  = texture2D(sTexture, uv);

                // 4×5 colour matrix (offsets in column 4 are 0-255 scale)
                float r = uColorMatrix[0] *c.r + uColorMatrix[1] *c.g + uColorMatrix[2] *c.b + uColorMatrix[3] *c.a + uColorMatrix[4] /255.0;
                float g = uColorMatrix[5] *c.r + uColorMatrix[6] *c.g + uColorMatrix[7] *c.b + uColorMatrix[8] *c.a + uColorMatrix[9] /255.0;
                float b = uColorMatrix[10]*c.r + uColorMatrix[11]*c.g + uColorMatrix[12]*c.b + uColorMatrix[13]*c.a + uColorMatrix[14]/255.0;
                gl_FragColor = vec4(clamp(r,0.0,1.0), clamp(g,0.0,1.0), clamp(b,0.0,1.0), c.a);
            }
        """.trimIndent()
    }
}
