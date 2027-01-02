/*
 * PaperVision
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

package org.deltacv.visiongraph.engine.client.response

import org.deltacv.visiongraph.serialization.PolymorphicSerializable
import kotlinx.serialization.Serializable

@Serializable
@PolymorphicSerializable(PaperVisionEngineMessageResponse::class)
class PrevizStatisticsResponse(
    val fps: Float,
    val frameTimeMs: Long
) : OkResponse()

@Serializable
@PolymorphicSerializable(PaperVisionEngineMessageResponse::class)
class PrevizRuntimeErrorResponse(
    val previzName: String,
    val nodeId: Int? = null,
    val title: String,
    val summary: String,
    val stackTrace: String
) : OkResponse()

@Serializable
@PolymorphicSerializable(PaperVisionEngineMessageResponse::class)
class PrevizClearErrorResponse(
    val previzName: String
) : OkResponse()



