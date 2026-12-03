(() => {
    class WebGlImGuiRenderer {
        constructor(canvas) {
            this.canvas = canvas;
            this.gl = canvas.getContext("webgl2", {
                alpha: false,
                antialias: false,
                depth: false,
                stencil: false,
                premultipliedAlpha: false,
                preserveDrawingBuffer: false
            });
            if (!this.gl) {
                throw new Error("WebGL2 context unavailable");
            }

            const gl = this.gl;
            this.textures = new Map();
            this.vboCapacity = 0;
            this.eboCapacity = 0;

            const vsSource = `#version 300 es
precision highp float;
layout(location = 0) in vec2 Position;
layout(location = 1) in vec2 UV;
layout(location = 2) in vec4 Color;
uniform mat4 ProjMtx;
out vec2 Frag_UV;
out vec4 Frag_Color;
void main() {
    Frag_UV = UV;
    Frag_Color = Color;
    gl_Position = ProjMtx * vec4(Position.xy, 0.0, 1.0);
}`;

            const fsSource = `#version 300 es
precision mediump float;
uniform sampler2D Texture;
in vec2 Frag_UV;
in vec4 Frag_Color;
layout(location = 0) out vec4 Out_Color;
void main() {
    Out_Color = Frag_Color * texture(Texture, Frag_UV.st);
}`;

            const vs = this.compileShader(gl.VERTEX_SHADER, vsSource);
            const fs = this.compileShader(gl.FRAGMENT_SHADER, fsSource);
            this.program = gl.createProgram();
            gl.attachShader(this.program, vs);
            gl.attachShader(this.program, fs);
            gl.linkProgram(this.program);
            if (!gl.getProgramParameter(this.program, gl.LINK_STATUS)) {
                throw new Error("WebGL2 program link error: " + gl.getProgramInfoLog(this.program));
            }
            gl.deleteShader(vs);
            gl.deleteShader(fs);

            this.uProjMtx = gl.getUniformLocation(this.program, "ProjMtx");
            this.uTexture = gl.getUniformLocation(this.program, "Texture");

            this.vao = gl.createVertexArray();
            this.vbo = gl.createBuffer();
            this.ebo = gl.createBuffer();

            gl.bindVertexArray(this.vao);
            gl.bindBuffer(gl.ARRAY_BUFFER, this.vbo);
            gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, this.ebo);

            // ImDrawVert layout: float x, float y, float u, float v, uint32 abgr (20 bytes)
            gl.enableVertexAttribArray(0);
            gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 20, 0);
            gl.enableVertexAttribArray(1);
            gl.vertexAttribPointer(1, 2, gl.FLOAT, false, 20, 8);
            gl.enableVertexAttribArray(2);
            gl.vertexAttribPointer(2, 4, gl.UNSIGNED_BYTE, true, 20, 16);

            gl.bindVertexArray(null);
            gl.bindBuffer(gl.ARRAY_BUFFER, null);
            gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, null);
        }

        compileShader(type, src) {
            const gl = this.gl;
            const shader = gl.createShader(type);
            gl.shaderSource(shader, src);
            gl.compileShader(shader);
            if (!gl.getShaderParameter(shader, gl.COMPILE_STATUS)) {
                const msg = gl.getShaderInfoLog(shader);
                gl.deleteShader(shader);
                throw new Error("WebGL2 shader error: " + msg);
            }
            return shader;
        }

        getOrCreateTexture(textureId, linearFilter) {
            const gl = this.gl;
            const key = textureId.toString();
            let tex = this.textures.get(key);
            if (!tex) {
                tex = gl.createTexture();
                this.textures.set(key, tex);
            }
            gl.bindTexture(gl.TEXTURE_2D, tex);
            const filter = linearFilter ? gl.LINEAR : gl.NEAREST;
            gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MIN_FILTER, filter);
            gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_MAG_FILTER, filter);
            gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_S, gl.CLAMP_TO_EDGE);
            gl.texParameteri(gl.TEXTURE_2D, gl.TEXTURE_WRAP_T, gl.CLAMP_TO_EDGE);
            return tex;
        }

        handleTextureRaw(arrayBuffer) {
            if (arrayBuffer.byteLength < 23) return;
            const view = new DataView(arrayBuffer, 0, 23);
            const textureId = view.getBigInt64(1, false);
            const width = view.getInt32(9, false);
            const height = view.getInt32(13, false);
            const channels = view.getUint8(17);
            const linearFilter = view.getUint8(18) !== 0;
            const payloadLength = view.getInt32(19, false);
            if (23 + payloadLength > arrayBuffer.byteLength) return;

            const gl = this.gl;
            this.getOrCreateTexture(textureId, linearFilter);
            const pixels = new Uint8Array(arrayBuffer, 23, payloadLength);
            const format = channels === 4 ? gl.RGBA : gl.RGB;
            gl.pixelStorei(gl.UNPACK_ALIGNMENT, 1);
            gl.texImage2D(gl.TEXTURE_2D, 0, format, width, height, 0, format, gl.UNSIGNED_BYTE, pixels);
            gl.bindTexture(gl.TEXTURE_2D, null);
        }

        async handleTextureJpeg(arrayBuffer) {
            if (arrayBuffer.byteLength < 22) return;
            const view = new DataView(arrayBuffer, 0, 22);
            const textureId = view.getBigInt64(1, false);
            const linearFilter = view.getUint8(17) !== 0;
            const payloadLength = view.getInt32(18, false);
            if (22 + payloadLength > arrayBuffer.byteLength) return;

            const jpegView = new Uint8Array(arrayBuffer, 22, payloadLength);
            const bitmap = await createImageBitmap(new Blob([jpegView], { type: "image/jpeg" }));
            try {
                const gl = this.gl;
                this.getOrCreateTexture(textureId, linearFilter);
                gl.pixelStorei(gl.UNPACK_ALIGNMENT, 4);
                gl.texImage2D(gl.TEXTURE_2D, 0, gl.RGBA, gl.RGBA, gl.UNSIGNED_BYTE, bitmap);
                gl.bindTexture(gl.TEXTURE_2D, null);
            } finally {
                bitmap.close();
            }
        }

        handleTextureDelete(arrayBuffer) {
            if (arrayBuffer.byteLength < 9) return;
            const view = new DataView(arrayBuffer, 0, 9);
            const textureId = view.getBigInt64(1, false);
            const key = textureId.toString();
            const tex = this.textures.get(key);
            if (tex) {
                this.gl.deleteTexture(tex);
                this.textures.delete(key);
            }
        }

        renderDrawData(arrayBuffer) {
            if (arrayBuffer.byteLength < 31) return BigInt(0);
            const view = new DataView(arrayBuffer);
            const frameId = view.getBigInt64(1, false);
            const displayPosX = view.getFloat32(9, false);
            const displayPosY = view.getFloat32(13, false);
            const displaySizeX = view.getFloat32(17, false);
            const displaySizeY = view.getFloat32(21, false);
            const idxSize = view.getUint8(25);
            const cmdListsCount = view.getInt32(27, false);

            if (displaySizeX <= 0 || displaySizeY <= 0) return frameId;

            const gl = this.gl;
            const fbWidth = this.canvas.width;
            const fbHeight = this.canvas.height;
            const scaleX = fbWidth / displaySizeX;
            const scaleY = fbHeight / displaySizeY;

            gl.viewport(0, 0, fbWidth, fbHeight);
            gl.disable(gl.SCISSOR_TEST);
            gl.clearColor(0.08, 0.08, 0.09, 1.0);
            gl.clear(gl.COLOR_BUFFER_BIT);

            gl.enable(gl.BLEND);
            gl.blendEquation(gl.FUNC_ADD);
            gl.blendFuncSeparate(gl.SRC_ALPHA, gl.ONE_MINUS_SRC_ALPHA, gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
            gl.disable(gl.CULL_FACE);
            gl.disable(gl.DEPTH_TEST);
            gl.enable(gl.SCISSOR_TEST);

            const L = displayPosX;
            const R = displayPosX + displaySizeX;
            const T = displayPosY;
            const B = displayPosY + displaySizeY;
            const ortho = new Float32Array([
                2.0 / (R - L),     0.0,               0.0, 0.0,
                0.0,               2.0 / (T - B),     0.0, 0.0,
                0.0,               0.0,              -1.0, 0.0,
                (R + L) / (L - R), (T + B) / (B - T), 0.0, 1.0
            ]);

            gl.useProgram(this.program);
            gl.uniform1i(this.uTexture, 0);
            gl.uniformMatrix4fv(this.uProjMtx, false, ortho);
            gl.bindVertexArray(this.vao);
            gl.activeTexture(gl.TEXTURE0);

            const indexType = idxSize === 4 ? gl.UNSIGNED_INT : gl.UNSIGNED_SHORT;
            let offset = 31;

            for (let i = 0; i < cmdListsCount; i++) {
                const vtxBytes = view.getInt32(offset, false); offset += 4;
                const idxBytes = view.getInt32(offset, false); offset += 4;
                const cmdCount = view.getInt32(offset, false); offset += 4;

                const vtxSlice = new Uint8Array(arrayBuffer, offset, vtxBytes);
                offset += vtxBytes;
                const idxSlice = new Uint8Array(arrayBuffer, offset, idxBytes);
                offset += idxBytes;

                gl.bindBuffer(gl.ARRAY_BUFFER, this.vbo);
                if (vtxBytes > this.vboCapacity) {
                    this.vboCapacity = Math.max(vtxBytes, this.vboCapacity * 2, 65536);
                    gl.bufferData(gl.ARRAY_BUFFER, this.vboCapacity, gl.STREAM_DRAW);
                }
                if (vtxBytes > 0) {
                    gl.bufferSubData(gl.ARRAY_BUFFER, 0, vtxSlice);
                }

                gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER, this.ebo);
                if (idxBytes > this.eboCapacity) {
                    this.eboCapacity = Math.max(idxBytes, this.eboCapacity * 2, 65536);
                    gl.bufferData(gl.ELEMENT_ARRAY_BUFFER, this.eboCapacity, gl.STREAM_DRAW);
                }
                if (idxBytes > 0) {
                    gl.bufferSubData(gl.ELEMENT_ARRAY_BUFFER, 0, idxSlice);
                }

                for (let j = 0; j < cmdCount; j++) {
                    const clipX = view.getFloat32(offset, false); offset += 4;
                    const clipY = view.getFloat32(offset, false); offset += 4;
                    const clipZ = view.getFloat32(offset, false); offset += 4;
                    const clipW = view.getFloat32(offset, false); offset += 4;
                    const textureId = view.getBigInt64(offset, false); offset += 8;
                    const vtxOffset = view.getInt32(offset, false); offset += 4;
                    const idxOffset = view.getInt32(offset, false); offset += 4;
                    const elemCount = view.getInt32(offset, false); offset += 4;

                    const x1 = (clipX - displayPosX) * scaleX;
                    const y1 = (clipY - displayPosY) * scaleY;
                    const x2 = (clipZ - displayPosX) * scaleX;
                    const y2 = (clipW - displayPosY) * scaleY;

                    if (x2 <= x1 || y2 <= y1) continue;

                    const scX = Math.max(0, Math.floor(x1));
                    const scY = Math.max(0, Math.floor(fbHeight - y2));
                    const scW = Math.max(0, Math.ceil(x2 - x1));
                    const scH = Math.max(0, Math.ceil(y2 - y1));

                    gl.scissor(scX, scY, scW, scH);

                    const tex = this.textures.get(textureId.toString());
                    if (!tex) continue;
                    gl.bindTexture(gl.TEXTURE_2D, tex);

                    // WebGL2 does not have glDrawElementsBaseVertex; vertex offset is rare,
                    // handle base offset if needed or draw directly when vtxOffset === 0.
                    if (vtxOffset !== 0) {
                        gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 20, vtxOffset * 20);
                        gl.vertexAttribPointer(1, 2, gl.FLOAT, false, 20, vtxOffset * 20 + 8);
                        gl.vertexAttribPointer(2, 4, gl.UNSIGNED_BYTE, true, 20, vtxOffset * 20 + 16);
                    } else {
                        gl.vertexAttribPointer(0, 2, gl.FLOAT, false, 20, 0);
                        gl.vertexAttribPointer(1, 2, gl.FLOAT, false, 20, 8);
                        gl.vertexAttribPointer(2, 4, gl.UNSIGNED_BYTE, true, 20, 16);
                    }

                    gl.drawElements(gl.TRIANGLES, elemCount, indexType, idxOffset * idxSize);
                }
            }

            gl.disable(gl.SCISSOR_TEST);
            gl.bindVertexArray(null);
            return frameId;
        }
    }

    window.WebGlImGuiRenderer = WebGlImGuiRenderer;
})();