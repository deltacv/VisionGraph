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

package org.deltacv.visiongraph.plugin.engine.message

import org.deltacv.visiongraph.engine.client.message.PaperVisionEngineMessage
import org.deltacv.visiongraph.engine.client.message.PaperVisionEngineMessageBase
import org.deltacv.visiongraph.serialization.PolymorphicSerializable
import kotlinx.serialization.Serializable

@Serializable
data class IpcInputSourceData(
    val name: String,
    val type: IpcInputSourceType,
    val timestamp: Long
)

enum class IpcInputSourceType {
    IMAGE, VIDEO, CAMERA, HTTP
}

@Serializable
@PolymorphicSerializable(PaperVisionEngineMessage::class)
class GetInputSourcesMessage : PaperVisionEngineMessageBase()

@Serializable
@PolymorphicSerializable(PaperVisionEngineMessage::class)
class GetCurrentInputSourceMessage : PaperVisionEngineMessageBase()

@Serializable
@PolymorphicSerializable(PaperVisionEngineMessage::class)
class SetInputSourceMessage(
    val inputSource: String
) : PaperVisionEngineMessageBase()

@Serializable
@PolymorphicSerializable(PaperVisionEngineMessage::class)
class OpenCreateInputSourceMessage : PaperVisionEngineMessageBase()



