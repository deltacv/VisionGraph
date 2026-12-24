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

package org.deltacv.visiongraph.plugin.previz

import org.deltacv.eocvsim.pipeline.StreamableOpenCvPipeline
import org.deltacv.eocvsim.plugin.EOCVSimPlugin
import org.deltacv.eocvsim.plugin.api.PipelineInstantiatorApi
import org.deltacv.eocvsim.stream.ImageStreamer
import org.deltacv.eocvsim.virtualreflect.jvm.JvmVirtualReflection
import org.firstinspires.ftc.robotcore.external.Telemetry
import org.openftc.easyopencv.OpenCvPipeline

class StreamableNoReflectPipelineInstantiator(
    owner: EOCVSimPlugin,
    val imageStreamer: ImageStreamer? = null,
    val enableReflection: Boolean = false
) : PipelineInstantiatorApi(owner) {

    override fun instantiatePipeline(pipelineClass: Class<*>, telemetry: Telemetry): OpenCvPipeline = apiImpl {
        val instance = try {
            pipelineClass.getConstructor(Telemetry::class.java).newInstance(telemetry) as OpenCvPipeline
        } catch (_: NoSuchMethodException) {
            pipelineClass.getConstructor().newInstance() as OpenCvPipeline
        }

        if (instance is StreamableOpenCvPipeline && imageStreamer != null) {
            instance.streamer = imageStreamer
        }
        instance
    }

    override fun virtualReflectionFor(pipeline: OpenCvPipeline) = apiImpl { JvmVirtualReflection }

    override fun variableTunerTargetFor(pipeline: OpenCvPipeline) = apiImpl {
        if (enableReflection) pipeline else Any()
    }

    override fun disableApi() { }
}



