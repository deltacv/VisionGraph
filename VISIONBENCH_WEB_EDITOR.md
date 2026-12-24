# VisionBench Web Editor Integration (`WebProxyApi` + `RuntimeMode`)

## Purpose
Enable editing VisionGraph pipelines directly from the **VisionBenchServer** Web UI without allocating extra public ports or requiring Swing/AWT (`visualizerApi`).

VisionBench (`EOCV-Sim`) now provides:
1. **`EOCVSimApi.runtimeMode`** (`DESKTOP`, `SERVER`, `HEADLESS`) so plugins can branch cleanly without catching `UnsupportedOperationException` on `visualizerApi`.
2. **`EOCVSimApi.webProxyApi`** (`WebProxyApi`), which hosts plugin HTTP and WebSocket endpoints **in-process** through `VisionBenchServer`'s single port under `/plugin/<pluginId>/<id>/` and `/plugin/<pluginId>/<id>/ws` via direct callbacks (`PluginHttpHandler` + `PluginWsHandler`).
3. **`WorkspaceActionResult.openUrl`** (and the Web UI rendering each pipeline's `PipelineActionDescriptor` button such as `"Edit Graph"` and opening `openUrl` in a new tab).

---

## Dependency Version
Update the VisionBench dependency version in `EasyVision` (GitHub Packages) to:
```
2027.1.0-dev-3
```
(Published from tag `s2027.1.0-dev-3`.)

---

## Scope & Required Changes

### 1. `BrowserPlatform` (`index.html`, `app.js`, `BrowserHttpServer.kt`)
Currently `BrowserPlatform` assumes it is served at `/` with a separate `wsPort`:
- **`BrowserPlatform/src/main/resources/web/index.html`**:
  - Change root-relative asset paths to relative paths (`./ico/ico_ezv.png`, `./style.css`, `./webgl_renderer.js`, `./app.js`).
- **`BrowserPlatform/src/main/resources/web/app.js`**:
  - Change root-relative fetch URLs to relative paths:
    - `/config.json` -> `./config.json`
    - `/api/upload/${msg.requestId}` -> `./api/upload/${msg.requestId}`
    - Any `/api/download/...` URLs: ensure `BrowserHttpServer.registerDownload(...)` returns `./api/download/$id` (or `app.js` normalizes leading `/` when served under a subpath).
  - Support `cfg.wsPath` in `connect()`:
    - If `cfg.wsPath` is present (e.g. `"./ws"`), resolve the WebSocket URL relative to `window.location.href` (converting `http:` -> `ws:` and `https:` -> `wss:`), preserving `?token=...` if `token` is set.
    - Fall back to `${wsProto}//${window.location.hostname}:${cfg.wsPort}/ws${wsQuery}` when `cfg.wsPath` is absent (standalone mode).
- **`BrowserHttpServer.kt`**:
  - Extract a pure request-dispatch helper (or `handleRequest(method, path, queryString, headers, body)` returning status, contentType, headers, body bytes) that can be called both by `com.sun.net.httpserver.HttpServer` (standalone) and by `PluginHttpHandler` (hosted inside `VisionBenchServer`).
  - Include `"wsPath": "./ws"` in `/config.json` when running in hosted `PluginHttpHandler` mode.

### 2. `VisionBenchPlugin` (`BrowserUiFrontend.kt`, `VisionGraphProjectManager.kt`, `VisionGraphPlugin.kt`)
- **Adapt `BrowserUiFrontend` for hosted callback mode**:
  - Support running without `HttpServer` or `org.java_websocket.server.WebSocketServer` when hosted by `WebProxyApi`.
  - Implement:
    - `PluginHttpHandler`: delegates `PluginHttpRequest` (`method`, `path`, `queryString`, `headers`, `body`) to `BrowserHttpServer`'s pure handler and returns `PluginHttpResponse`.
    - `PluginWsHandler`: adapts `PluginWsSession` (`sendText`, `sendBinary(ByteBuffer)`, `sendBinary(ByteArray)`, `close`) to `BrowserWebSocketServer`'s `RemoteUiTransport` / `BrowserWindow.Transport` message handling (`onConnect`, `onText`, `onBinary`, `onClose`, `onError`).
  - Keep standalone `start()`/`stop()` working if needed outside `VisionBenchServer`.
- **Use `eocvSimApi.runtimeMode` in `VisionGraphProjectManager` & `VisionGraphPlugin`**:
  - Replace `runCatching { eocvSimApi.visualizerApi }` checks and hardcoded `UiMode.SKIKO` assumptions with explicit branching on `eocvSimApi.runtimeMode`:
    - `EOCVSimApi.RuntimeMode.DESKTOP`: existing `SKIKO` / `LWJGL` flow using `visualizerApi`.
    - `EOCVSimApi.RuntimeMode.SERVER`: use `eocvSimApi.webProxyApi.registerProxy(PluginProxyTarget(id = "editor", httpHandler = ..., wsHandler = ...))`, attach `BrowserUiFrontend` to `VisionGraphProcessRunner.paperVisionEngine`, launch `VisionGraphProcessRunner.execPaperVision(classpath, remoteUi = true)`, and close the `PluginProxyHandle` + `BrowserUiFrontend` on `onPaperVisionExit`. Do **not** touch `eocvSim.visualizerApi`.
    - `EOCVSimApi.RuntimeMode.HEADLESS`: do not attempt to open Swing or browser UI; return `WorkspaceActionResult(success = false, message = "VisionGraph visual editor is not available in headless CLI mode.")`.
- **Return `openUrl` from `"Edit Graph"` (`PipelineActionDescriptor`)**:
  - In `VisionGraphProjectManager.kt`, update `PipelineActionDescriptor` for `"Edit Graph"` to use `onSubmit = { ... }` (instead of fire-and-forget `onAction`) so that:
    - In `SERVER` mode, opening the project registers the `PluginProxyTarget` and returns `WorkspaceActionResult(success = true, openUrl = proxyHandle.basePath)` (e.g. `"/plugin/visiongraphplugin/editor/"`).
    - In `DESKTOP` mode, it triggers `requestOpenProject(graphNode)` and returns `WorkspaceActionResult(success = true, refreshWorkspace = false)`.
    - In `HEADLESS` mode, it returns `WorkspaceActionResult(success = false, message = "...")`.

---

## Methodology
1. Update the VisionBench dependency version to `2027.1.0-dev-3` in `EasyVision` Gradle configuration.
2. Refactor `BrowserPlatform` (`index.html`, `app.js`, `BrowserHttpServer.kt`) to support relative base paths and `cfg.wsPath`, and expose a pure in-process HTTP request handler.
3. Update `BrowserUiFrontend` to provide `PluginHttpHandler` and `PluginWsHandler` implementations for `WebProxyApi` without opening local TCP/WS ports.
4. Update `VisionGraphProjectManager` and `VisionGraphPlugin` to branch on `eocvSimApi.runtimeMode` and return `WorkspaceActionResult(openUrl = ...)` from `"Edit Graph"` in `SERVER` mode.

---

## Verification
1. Build `EasyVision` / `:VisionBenchPlugin:shadowJar` cleanly against VisionBench `2027.1.0-dev-3`.
2. Start `VisionBenchServer` with the built `VisionGraphPlugin` JAR:
   - Open the Web UI (`http://localhost:5800`).
   - Create or select a VisionGraph pipeline and click **Edit Graph**.
   - Verify the browser opens `/plugin/visiongraphplugin/editor/` on port `5800`, loads `./app.js` and `./config.json`, connects the WebSocket to `/plugin/visiongraphplugin/editor/ws`, and renders the interactive VisionGraph node editor.
   - Edit/save a graph and verify the pipeline updates in VisionBenchServer without any extra ports opened or `VisualizerApi` exceptions.
