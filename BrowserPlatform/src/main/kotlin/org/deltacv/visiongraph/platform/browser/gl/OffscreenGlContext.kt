/*
 * VisionGraph
 * Copyright (C) 2026 Sebastian Erives, deltacv
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Lesser General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Lesser General Public License for more details.
 *
 * You should have received a copy of the GNU Lesser General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package org.deltacv.visiongraph.platform.browser.gl

import org.deltacv.visiongraph.util.loggerForThis
import org.lwjgl.egl.EGL14.*
import org.lwjgl.egl.EGL15.EGL_OPENGL_API
import org.lwjgl.egl.EGL15.EGL_OPENGL_BIT
import org.lwjgl.glfw.GLFW.*
import org.lwjgl.opengl.GL
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil.NULL

interface OffscreenGlContext {
    fun init()
    fun makeCurrent()
    fun destroy()
}

fun createOffscreenGlContext(): OffscreenGlContext {
    val override = System.getProperty("visiongraph.gl.backend")?.lowercase()
    return when (override) {
        "egl" -> EglOffscreenContext()
        "glfw" -> GlfwHiddenOffscreenContext()
        else -> FallbackOffscreenGlContext(
            primary = EglOffscreenContext(),
            fallback = GlfwHiddenOffscreenContext()
        )
    }
}

class FallbackOffscreenGlContext(
    private val primary: OffscreenGlContext,
    private val fallback: OffscreenGlContext
) : OffscreenGlContext {
    private val logger by loggerForThis()
    private var active: OffscreenGlContext? = null

    override fun init() {
        try {
            primary.init()
            active = primary
        } catch (t: Throwable) {
            logger.warn("Primary offscreen GL context ({}) unavailable ({}); falling back to {}",
                primary::class.simpleName, t.message ?: t::class.simpleName, fallback::class.simpleName)
            runCatching { primary.destroy() }
            fallback.init()
            active = fallback
        }
    }

    override fun makeCurrent() {
        active?.makeCurrent()
    }

    override fun destroy() {
        active?.destroy()
        active = null
    }
}

class EglOffscreenContext : OffscreenGlContext {
    private val logger by loggerForThis()

    private var display: Long = EGL_NO_DISPLAY
    private var surface: Long = EGL_NO_SURFACE
    private var context: Long = EGL_NO_CONTEXT

    override fun init() {
        display = eglGetDisplay(EGL_DEFAULT_DISPLAY)
        if (display == EGL_NO_DISPLAY) {
            error("eglGetDisplay(EGL_DEFAULT_DISPLAY) returned EGL_NO_DISPLAY")
        }

        MemoryStack.stackPush().use { stack ->
            val major = stack.mallocInt(1)
            val minor = stack.mallocInt(1)
            if (!eglInitialize(display, major, minor)) {
                error("eglInitialize failed: 0x${eglGetError().toString(16)}")
            }
            logger.info("Initialized EGL {}.{}", major.get(0), minor.get(0))

            if (!eglBindAPI(EGL_OPENGL_API)) {
                error("eglBindAPI(EGL_OPENGL_API) failed: 0x${eglGetError().toString(16)}")
            }

            val configAttribs = stack.ints(
                EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
                EGL_RENDERABLE_TYPE, EGL_OPENGL_BIT,
                EGL_RED_SIZE, 8,
                EGL_GREEN_SIZE, 8,
                EGL_BLUE_SIZE, 8,
                EGL_ALPHA_SIZE, 8,
                EGL_NONE
            )

            val configs = stack.mallocPointer(1)
            val numConfigs = stack.mallocInt(1)
            if (!eglChooseConfig(display, configAttribs, configs, numConfigs) || numConfigs.get(0) == 0) {
                error("eglChooseConfig failed to find an OpenGL PBuffer config")
            }
            val config = configs.get(0)

            val pbufferAttribs = stack.ints(
                EGL_WIDTH, 1,
                EGL_HEIGHT, 1,
                EGL_NONE
            )
            surface = eglCreatePbufferSurface(display, config, pbufferAttribs)
            if (surface == EGL_NO_SURFACE) {
                error("eglCreatePbufferSurface failed: 0x${eglGetError().toString(16)}")
            }

            val ctxAttribs = stack.ints(EGL_NONE)
            context = eglCreateContext(display, config, EGL_NO_CONTEXT, ctxAttribs)
            if (context == EGL_NO_CONTEXT) {
                error("eglCreateContext failed: 0x${eglGetError().toString(16)}")
            }
        }

        makeCurrent()
        GL.createCapabilities()
    }

    override fun makeCurrent() {
        if (!eglMakeCurrent(display, surface, surface, context)) {
            error("eglMakeCurrent failed: 0x${eglGetError().toString(16)}")
        }
    }

    override fun destroy() {
        if (display != EGL_NO_DISPLAY) {
            eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT)
            if (context != EGL_NO_CONTEXT) eglDestroyContext(display, context)
            if (surface != EGL_NO_SURFACE) eglDestroySurface(display, surface)
            eglTerminate(display)
        }
        context = EGL_NO_CONTEXT
        surface = EGL_NO_SURFACE
        display = EGL_NO_DISPLAY
    }
}

class GlfwHiddenOffscreenContext : OffscreenGlContext {
    private val logger by loggerForThis()
    private var windowHandle: Long = NULL

    override fun init() {
        if (!glfwInit()) {
            error("Failed to initialize GLFW for hidden offscreen context")
        }

        glfwDefaultWindowHints()
        glfwWindowHint(GLFW_VISIBLE, GLFW_FALSE)
        glfwWindowHint(GLFW_RESIZABLE, GLFW_FALSE)

        windowHandle = glfwCreateWindow(1, 1, "VisionGraph-Offscreen", NULL, NULL)
        if (windowHandle == NULL) {
            error("Failed to create hidden GLFW window")
        }

        makeCurrent()
        GL.createCapabilities()
        logger.info("Initialized hidden GLFW offscreen OpenGL context")
    }

    override fun makeCurrent() {
        glfwMakeContextCurrent(windowHandle)
    }

    override fun destroy() {
        if (windowHandle != NULL) {
            glfwDestroyWindow(windowHandle)
            windowHandle = NULL
        }
        glfwTerminate()
    }
}
