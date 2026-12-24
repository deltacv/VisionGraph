(() => {
    const canvas = document.getElementById("viewport");
    const statusBanner = document.getElementById("status-banner");
    const filePicker = document.getElementById("file-picker");

    function probeWebGl2Support() {
        try {
            if (!window.WebGlImGuiRenderer) return false;
            const testCanvas = document.createElement("canvas");
            return !!testCanvas.getContext("webgl2");
        } catch (_) {
            return false;
        }
    }

    const supportsWebGl2 = probeWebGl2Support();
    const preferredRenderMode = supportsWebGl2 ? "webgl" : "jpeg";
    let webglRenderer = null;
    let ctx = null;

    const urlParams = new URLSearchParams(window.location.search);
    const token = urlParams.get("token");

    let ws = null;
    let isDrawing = false;
    let pendingFrame = null;
    const hasImageDecoder = typeof ImageDecoder !== "undefined";

    function setStatus(text) {
        if (!text) {
            statusBanner.classList.add("hidden");
        } else {
            statusBanner.textContent = text;
            statusBanner.classList.remove("hidden");
        }
    }

    const CONFIG_COOKIE_NAME = "visiongraph_config";

    function getCookie(name) {
        const prefix = name + "=";
        const parts = document.cookie ? document.cookie.split("; ") : [];
        for (const part of parts) {
            if (part.startsWith(prefix)) {
                return decodeURIComponent(part.substring(prefix.length));
            }
        }
        return null;
    }

    function setCookie(name, value, maxAgeSeconds = 31536000) {
        document.cookie = `${name}=${encodeURIComponent(value)}; path=/; max-age=${maxAgeSeconds}; SameSite=Lax`;
    }

    function sendJson(obj) {
        if (ws && ws.readyState === WebSocket.OPEN) {
            ws.send(JSON.stringify(obj));
        }
    }

    function updateCanvasBackingSize(cssWidth, cssHeight, dpr) {
        const clampedDpr = Math.min(Math.max(dpr || 1, 1), 2);
        const w = Math.max(1, Math.round(cssWidth * clampedDpr));
        const h = Math.max(1, Math.round(cssHeight * clampedDpr));
        if (canvas.width !== w || canvas.height !== h) {
            canvas.width = w;
            canvas.height = h;
        }
    }

    async function connect() {
        setStatus("Connecting...");
        const cfgUrl = token ? `./config.json?token=${encodeURIComponent(token)}` : "./config.json";
        const cfg = await fetch(cfgUrl).then(r => r.json());

        const wsProto = window.location.protocol === "https:" ? "wss:" : "ws:";
        const wsQuery = token ? `?token=${encodeURIComponent(token)}` : "";
        let wsUrl;
        if (cfg.wsPath) {
            const resolved = new URL(cfg.wsPath, window.location.href);
            resolved.protocol = wsProto;
            wsUrl = `${resolved.toString()}${wsQuery}`;
        } else {
            wsUrl = `${wsProto}//${window.location.hostname}:${cfg.wsPort}/ws${wsQuery}`;
        }

        ws = new WebSocket(wsUrl);
        ws.binaryType = "arraybuffer";

        ws.onopen = () => {
            setStatus(null);
            const rect = canvas.getBoundingClientRect();
            const dpr = window.devicePixelRatio || 1;
            updateCanvasBackingSize(rect.width, rect.height, dpr);
            sendJson({
                type: "hello",
                protocolVersion: 1,
                width: Math.max(1, Math.round(rect.width)),
                height: Math.max(1, Math.round(rect.height)),
                dpr,
                preferredRenderMode,
                configJson: getCookie(CONFIG_COOKIE_NAME)
            });
            canvas.focus();
        };

        ws.onclose = (event) => {
            if (event.code === 4000) {
                setStatus("Session replaced by another tab. Reload to take over.");
                return;
            }
            if (event.code === 4001) {
                setStatus("Unauthorized.");
                return;
            }
            setStatus("Disconnected. Reconnecting...");
            setTimeout(connect, 1500);
        };

        ws.onerror = () => {
            ws.close();
        };

        ws.onmessage = (event) => {
            if (event.data instanceof ArrayBuffer) {
                handleBinaryFrame(event.data);
            } else if (typeof event.data === "string") {
                handleTextMessage(JSON.parse(event.data));
            }
        };
    }

    function handleBinaryFrame(arrayBuffer) {
        if (arrayBuffer.byteLength < 1) return;
        const type = new DataView(arrayBuffer, 0, 1).getUint8(0);

        if (type === 0x02 && webglRenderer) {
            const frameId = webglRenderer.renderDrawData(arrayBuffer);
            sendJson({ type: "frameAck", frameId: Number(frameId) });
            return;
        }
        if (type === 0x03 && webglRenderer) {
            webglRenderer.handleTextureRaw(arrayBuffer);
            return;
        }
        if (type === 0x04 && webglRenderer) {
            webglRenderer.handleTextureJpeg(arrayBuffer);
            return;
        }
        if (type === 0x05 && webglRenderer) {
            webglRenderer.handleTextureDelete(arrayBuffer);
            return;
        }

        if (type !== 0x01 || !ctx) return;
        if (arrayBuffer.byteLength < 21) return;
        const view = new DataView(arrayBuffer, 0, 21);

        const frameId = view.getBigInt64(1, false);
        const width = view.getInt32(9, false);
        const height = view.getInt32(13, false);
        const payloadLength = view.getInt32(17, false);
        if (21 + payloadLength > arrayBuffer.byteLength) return;

        const jpegView = new Uint8Array(arrayBuffer, 21, payloadLength);
        pendingFrame = { jpegView, frameId, width, height };

        if (!isDrawing) {
            pumpDrawLoop();
        }
    }

    async function decodeFrame(jpegView) {
        if (hasImageDecoder) {
            let decoder = null;
            try {
                decoder = new ImageDecoder({ data: jpegView, type: "image/jpeg" });
                const result = await decoder.decode();
                return result.image;
            } catch (_) {
                // Fallback to createImageBitmap if ImageDecoder rejects the stream
            } finally {
                if (decoder) {
                    try { decoder.close(); } catch (_) {}
                }
            }
        }
        const blob = new Blob([jpegView], { type: "image/jpeg" });
        return await createImageBitmap(blob);
    }

    async function pumpDrawLoop() {
        isDrawing = true;
        try {
            while (pendingFrame) {
                const { jpegView, frameId, width: w, height: h } = pendingFrame;
                pendingFrame = null;

                // Send ack as soon as decoding starts to save half an RTT
                sendJson({ type: "frameAck", frameId: Number(frameId) });

                const frameImage = await decodeFrame(jpegView);
                if (canvas.width !== w || canvas.height !== h) {
                    canvas.width = w;
                    canvas.height = h;
                }
                ctx.drawImage(frameImage, 0, 0, canvas.width, canvas.height);
                frameImage.close();
            }
        } catch (err) {
            console.error("Frame decode error:", err);
        } finally {
            isDrawing = false;
        }
    }

    function handleTextMessage(msg) {
        switch (msg.type) {
            case "welcome":
                if (msg.activeRenderMode === "webgl" && supportsWebGl2) {
                    if (!webglRenderer) {
                        webglRenderer = new window.WebGlImGuiRenderer(canvas);
                    }
                    ctx = null;
                } else {
                    webglRenderer = null;
                    if (!ctx) {
                        ctx = canvas.getContext("2d", { alpha: false });
                    }
                }
                break;
            case "cursor":
                canvas.style.cursor = msg.shape || "default";
                break;
            case "windowTitle":
                document.title = msg.title || "VisionGraph";
                break;
            case "clipboardSet":
                if (navigator.clipboard && navigator.clipboard.writeText) {
                    navigator.clipboard.writeText(msg.text).catch(() => {});
                }
                break;
            case "saveConfig":
                if (typeof msg.configJson === "string") {
                    setCookie(CONFIG_COOKIE_NAME, msg.configJson);
                }
                break;
            case "saveFile":
                handleSaveFile(msg);
                break;
            case "openFileRequest":
                handleOpenFileRequest(msg);
                break;
            case "error":
                console.error("Server error:", msg.code, msg.message);
                break;
        }
    }

    function handleSaveFile(msg) {
        if (msg.dataBase64) {
            const raw = atob(msg.dataBase64);
            const bytes = new Uint8Array(raw.length);
            for (let i = 0; i < raw.length; i++) bytes[i] = raw.charCodeAt(i);
            const blob = new Blob([bytes], { type: "application/octet-stream" });
            const url = URL.createObjectURL(blob);
            triggerDownload(url, msg.defaultName);
            setTimeout(() => URL.revokeObjectURL(url), 5000);
        } else if (msg.downloadUrl) {
            const url = token
                ? `${msg.downloadUrl}?token=${encodeURIComponent(token)}`
                : msg.downloadUrl;
            triggerDownload(url, msg.defaultName);
        }
        sendJson({ type: "saveFileResult", requestId: msg.requestId, status: "OK" });
    }

    function triggerDownload(url, filename) {
        const a = document.createElement("a");
        a.href = url;
        a.download = filename || "download";
        document.body.appendChild(a);
        a.click();
        a.remove();
    }

    function handleOpenFileRequest(msg) {
        const exts = (msg.filters || [])
            .flatMap(f => f.extensions || [])
            .map(ext => ext.startsWith(".") ? ext : `.${ext}`);
        filePicker.accept = exts.join(",");
        filePicker.value = "";

        filePicker.onchange = async () => {
            const file = filePicker.files && filePicker.files[0];
            if (!file) {
                sendJson({ type: "openFileResponse", requestId: msg.requestId, status: "CANCELLED" });
                return;
            }
            const buf = await file.arrayBuffer();
            if (buf.byteLength <= 512 * 1024) {
                const bytes = new Uint8Array(buf);
                let binary = "";
                for (let i = 0; i < bytes.length; i++) binary += String.fromCharCode(bytes[i]);
                sendJson({
                    type: "openFileResponse",
                    requestId: msg.requestId,
                    status: "OK",
                    fileName: file.name,
                    dataBase64: btoa(binary)
                });
            } else {
                const uploadUrl = token
                    ? `./api/upload/${msg.requestId}?token=${encodeURIComponent(token)}`
                    : `./api/upload/${msg.requestId}`;
                await fetch(uploadUrl, {
                    method: "POST",
                    headers: { "X-File-Name": encodeURIComponent(file.name) },
                    body: buf
                });
            }
        };
        filePicker.click();
    }

    // ResizeObserver with debounce
    let resizeTimer = null;
    const resizeObserver = new ResizeObserver((entries) => {
        for (const entry of entries) {
            const { width, height } = entry.contentRect;
            if (width <= 0 || height <= 0) continue;
            clearTimeout(resizeTimer);
            resizeTimer = setTimeout(() => {
                const dpr = window.devicePixelRatio || 1;
                updateCanvasBackingSize(width, height, dpr);
                sendJson({
                    type: "resize",
                    width: Math.round(width),
                    height: Math.round(height),
                    dpr
                });
            }, 80);
        }
    });
    resizeObserver.observe(canvas);

    // Mouse / Pointer events (rAF coalescing for pointermove)
    function mapMouseButton(btn) {
        if (btn === 0) return 0; // Left
        if (btn === 2) return 1; // Right
        if (btn === 1) return 2; // Middle
        return btn;
    }

    let pendingPointerMove = null;
    let pointerMoveRaf = 0;

    function flushPointerMoveImmediate() {
        if (pointerMoveRaf) {
            cancelAnimationFrame(pointerMoveRaf);
            pointerMoveRaf = 0;
        }
        if (pendingPointerMove) {
            sendJson({ type: "mouseMove", x: pendingPointerMove.x, y: pendingPointerMove.y });
            pendingPointerMove = null;
        }
    }

    canvas.addEventListener("pointermove", (e) => {
        const rect = canvas.getBoundingClientRect();
        pendingPointerMove = { x: e.clientX - rect.left, y: e.clientY - rect.top };
        if (!pointerMoveRaf) {
            pointerMoveRaf = requestAnimationFrame(() => {
                pointerMoveRaf = 0;
                if (pendingPointerMove) {
                    sendJson({ type: "mouseMove", x: pendingPointerMove.x, y: pendingPointerMove.y });
                    pendingPointerMove = null;
                }
            });
        }
    });

    canvas.addEventListener("pointerdown", (e) => {
        canvas.focus();
        canvas.setPointerCapture(e.pointerId);
        const rect = canvas.getBoundingClientRect();
        pendingPointerMove = { x: e.clientX - rect.left, y: e.clientY - rect.top };
        flushPointerMoveImmediate();
        sendJson({ type: "mouseButton", button: mapMouseButton(e.button), down: true });
    });

    canvas.addEventListener("pointerup", (e) => {
        flushPointerMoveImmediate();
        sendJson({ type: "mouseButton", button: mapMouseButton(e.button), down: false });
    });

    canvas.addEventListener("contextmenu", (e) => e.preventDefault());

    canvas.addEventListener("wheel", (e) => {
        e.preventDefault();
        flushPointerMoveImmediate();
        const scale = e.deltaMode === 1 ? 1.0 : (1.0 / 100.0);
        sendJson({
            type: "mouseWheel",
            dx: -e.deltaX * scale,
            dy: -e.deltaY * scale
        });
    }, { passive: false });

    // Keyboard & IME
    let isComposing = false;
    window.addEventListener("compositionstart", () => { isComposing = true; });
    window.addEventListener("compositionend", (e) => {
        isComposing = false;
        if (e.data) {
            for (const ch of e.data) {
                sendJson({ type: "charInput", codePoint: ch.codePointAt(0) });
            }
        }
    });

    window.addEventListener("keydown", (e) => {
        const isPaste = (e.ctrlKey || e.metaKey) && e.code === "KeyV";
        if (!isPaste) {
            e.preventDefault();
        }

        sendJson({
            type: "key",
            code: e.code,
            down: true,
            repeat: e.repeat,
            ctrl: e.ctrlKey,
            shift: e.shiftKey,
            alt: e.altKey,
            meta: e.metaKey
        });

        if (!isComposing && e.key && e.key.length === 1 && !e.ctrlKey && !e.metaKey && !e.altKey) {
            sendJson({ type: "charInput", codePoint: e.key.codePointAt(0) });
        }
    });

    window.addEventListener("keyup", (e) => {
        e.preventDefault();
        sendJson({
            type: "key",
            code: e.code,
            down: false,
            repeat: false,
            ctrl: e.ctrlKey,
            shift: e.shiftKey,
            alt: e.altKey,
            meta: e.metaKey
        });
    });

    window.addEventListener("paste", (e) => {
        const text = e.clipboardData ? e.clipboardData.getData("text/plain") : "";
        if (text) {
            sendJson({ type: "clipboardPaste", text });
        }
        sendJson({
            type: "key",
            code: "KeyV",
            down: true,
            repeat: false,
            ctrl: true,
            shift: false,
            alt: false,
            meta: false
        });
        sendJson({
            type: "key",
            code: "KeyV",
            down: false,
            repeat: false,
            ctrl: true,
            shift: false,
            alt: false,
            meta: false
        });
    });

    window.addEventListener("blur", () => sendJson({ type: "focus", focused: false }));
    window.addEventListener("focus", () => sendJson({ type: "focus", focused: true }));

    connect();
})();
