# VisionGraph - AI Agent Guidelines

## Project Overview

**VisionGraph** is a visual node-based algorithm design environment and multi-pass polyglot compiler for computer vision pipelines. It translates interactive node graphs into production-grade source code across multiple languages (Java, Kotlin, Python) and robotics frameworks (OpenFTC/EasyOpenCV, WPILib, Limelight, standard OpenCV).

The application operates in two distinct modes:
1. **Standalone Desktop Mode**: A self-contained GLFW/OpenGL desktop application (`LwjglCore` / `AppMain`).
2. **VisionBench / EOCV-Sim Plugin Mode**: An isolated child JVM process (`VisionGraphIpcMain`) communicating with the host simulator via a local WebSocket IPC bridge, supporting Janino in-memory dynamic compilation, live tuner reflection, and SIMD TurboJPEG video streaming.

---

## Module Structure

* **`VisionGraph`**: Core visual node editor (Dear ImGui / ImNodes), multi-pass polyglot compiler (`codegen`), AST model (`Value`, `Type`, `Scope`), intermediate values (`GenValue`), v2 typed envelope serialization, and graph model (`Node`, `Attribute`, `AttributeDecomposer`).
* **`Shared`**: Pure engine abstraction layer (`PaperVisionEngine`, `PaperVisionEngineBridge`), binary wire framing (`ByteMessages`), and client coordinator (`PaperVisionEngineClient`).
* **`LwjglCore`**: Desktop platform implementation using LWJGL3 / GLFW / OpenGL, thread-safe texture upload pipeline (`TextureProcessorQueue`), STB image decoders, and keyboard manager.
* **`VisionBenchPlugin`**: Integration plugin for the VisionBench / EOCV-Sim simulator; manages child process lifecycle, Janino in-memory compilation (`SinglePipelineCompiler`), SIMD TurboJPEG image streaming (`MackJPEG`), and tri-process crash recovery (`RecoveryDaemonClientMain`).
* **`AnnotationProcessor`**: Compile-time Kotlin Symbol Processing (KSP) verifying node constructor contracts and generating ahead-of-time (AOT) registration catalogs for `@PaperNode`.

---

## Architecture Documentation

For complete, architectural deep dives into every subsystem, consult the comprehensive documentation suite in **[`documentation/`](documentation/)**:

| Document | Subsystem / Focus |
| :--- | :--- |
| **[`README.md`](documentation/README.md)** | Master documentation index, reading guides, and Gradle cheat sheet. |
| **[`01-overview.md`](documentation/01-overview.md)** | System architecture, multi-module layout, and end-to-end dataflow. |
| **[`02-app-entry.md`](documentation/02-app-entry.md)** | Desktop bootstrapping (`AppMain` vs `VisionGraphIpcMain`), GLFW render loop, and thread tiers. |
| **[`03-config-and-settings.md`](documentation/03-config-and-settings.md)** | Config persistence (`~/.papervision/config.json`) and thread-local i18n (`mai18n`). |
| **[`04-gui-editor.md`](documentation/04-gui-editor.md)** | Dear ImGui / ImNodes canvas, context isolation, Compose DSL, and undo/redo command stack. |
| **[`05-engine-previz.md`](documentation/05-engine-previz.md)** | Engine abstraction, binary framing (`ByteMessages`), client coordinator, and stream demuxing. |
| **[`06-io-and-platform.md`](documentation/06-io-and-platform.md)** | Platform interfaces, GPU thread affinity, `TextureProcessorQueue`, and memory pooling. |
| **[`07-serialization.md`](documentation/07-serialization.md)** | Typed envelope v2 format, KSP registry, v1 migration shims, and clipboard codecs. |
| **[`08-codegen.md`](documentation/08-codegen.md)** | Compiler pipeline, AST primitives (`Value`, `Type`), `polyglot` DSL, `GenValue`, `JvmOpenCv`, `CPythonOpenCv`, `GenPreviz`, and `JvmTargets`. |
| **[`09-node-and-attributes.md`](documentation/09-node-and-attributes.md)** | DAG model, typed sockets, `AttributeType` companion contract, `AttributeDecomposer`, DFS cycle check, and dead-end propagation. |
| **[`10-core-utilities.md`](documentation/10-core-utilities.md)** | Thread-local `IdContext` stack, event dispatchers (`PaperEventHandler`), and `MemoryPool`. |
| **[`11-visionbench-plugin.md`](documentation/11-visionbench-plugin.md)** | VisionBench plugin integration, tri-process isolation, Janino dynamic compilation, TurboJPEG streaming, and crash recovery. |

---

## Common Gradle Commands

```bash
# Run standalone desktop node editor
./gradlew run

# Build all modules
./gradlew build

# Run unit tests across all modules
./gradlew test

# Build fat JAR plugin for VisionBench / EOCV-Sim
./gradlew :VisionBenchPlugin:shadowJar
```

---

## Development Guidelines for AI Agents

1. **Standard Markdown**: Maintain all documentation in standard GitHub-compatible Markdown. Never use `file:///` URLs (use repository-relative paths instead), do not use Mermaid code blocks (use clean ASCII diagrams), and do not use non-standard GitHub alert tags like `[!NOTE]` (use standard blockquotes `> **Note:** ...`).
2. **Engine Decoupling**: Preserve the pure engine abstraction in `Shared` (`PaperVisionEngine`, `PaperVisionEngineBridge`). Do not introduce EOCV-Sim / VisionBench dependencies into `Shared` or `VisionGraph`; simulator-specific code belongs strictly inside `VisionBenchPlugin`.
3. **Thread Safety**: OpenGL and GLFW contexts belong strictly to the main render thread. Off-thread tasks must upload textures through `TextureProcessorQueue` or dispatch via `onUpdate.once { ... }`.
4. **Code Generation DSL**: When modifying or adding graph nodes, declare generators using the `polyglot { generatorFor(...) { current { ... } } }` DSL and store intermediate outputs in a `CodeGenSession`.
5. **Keep Transports Pure (No Feature or UI Logic in IPC/Network Layers)**:
   - Low-level transports (`PaperVisionEngine`, `PaperVisionEngineBridge`, WebSocket servers/clients) must only move messages and byte envelopes—never import, inspect, or switch on feature/UI payloads (`RemoteUiFrontend`, `BinaryFrameHeader`, feature-specific responses) or expose ad-hoc feature callbacks (`onSwitchProject`, `onStopPreviz`).
   - **Bad**: Inspecting `bytes[offset]` or `if (response is SomeFeatureResponse)` inside `WsServer` / `WsClient`.
   - **Good**: Register typed handlers from a higher layer via `setMessageHandlerOf<T>`, `setBytesHandlerOf(tag)`, or `PaperVisionEngineClient.setResponseHandlerOf<T>` (e.g., `RemoteUiHost`, `RemoteUiClientTransport`).
6. **Always Use Existing Framing & Dispatch Protocols (No Hand-Rolled Headers)**:
   - When a wire protocol already exists (`ByteMessages`, `ByteMessageTag`, `MessageHandlerPaperVisionEngine`), extend and route through it instead of manually packing tag lengths/offsets with `putIntBE` / `System.arraycopy` or bypassing `PaperVisionEngineClient.sendMessage(..., awaitResponse = false)`.
   - **Bad**:
     ```kotlin
     BinaryFrameHeader.putIntBE(dst, 0, tagBytes.size)
     System.arraycopy(tagBytes, 0, dst, 4, tagBytes.size)
     ```
   - **Good**:
     ```kotlin
     ByteMessages.writeHeader(REMOTE_UI_BYTE_TAG, 0, payloadSize, ByteBuffer.wrap(dst))
     ```
7. **Reuse Before Implementing (No Copy-Paste Platform Hosts)**:
   - Before writing a new window wrapper, key map, texture factory, input injector, or render-pacing loop, check `Shared`, `LwjglCore`, and `BrowserPlatform`. If an existing implementation is coupled to a specific server/transport, decouple it with a small interface or lambdas and share it—never duplicate 100+ lines of platform glue inside `VisionBenchPlugin`.
   - **Example**: `HeadlessRemoteUiApp` must reuse `BrowserWindow`, `BrowserKeys`, `BrowserInputInjector`, `RemoteTextureFactory`, `RemoteUiFramePacer`, `buildAndRegisterImGuiFontAtlas`, and `buildSaveFileMessage` from `:BrowserPlatform`.
8. **Respect Abstraction Boundaries (Avoid Leaky Shortcuts)**:
   - Don't bypass `PaperVisionEngineBridge` / `PaperVisionEngineClient` by adding direct methods onto concrete transport classes (`EOCVSimIpcEngine`, `EOCVSimIpcEngineBridge`) just to save one step. If a capability is genuinely transport-level (e.g., sending raw `ByteBuffer`s or one-way messages), model it cleanly on the interface (`PaperVisionEngineBridge` / `PaperVisionEngineClient`).
9. **No Monolithic God Classes (Split by Responsibility)**:
   - Keep classes focused and bounded—never pile UI panels, texture stores, renderers, byte pools, key maps, web-proxy session state, and desktop launchers into a single 800–1,400 line file.
   - Extract cohesive collaborators with clear boundaries (e.g., `SkiaTextureStore`, `SkiaDrawDataRenderer`, `AwtKeyMapper` out of `SkikoDrawDataPanel`; `WebEditorSessionController`, `DesktopEditorLauncher` out of `VisionGraphProjectManager`).
10. **Inject Dependencies Instead of Reaching Into Global Singletons**:
    - Pass collaborators (`RemoteUiHost`, `PaperVisionEngine`, etc.) via constructors instead of reaching into global `object` singletons (`VisionGraphProcessRunner.remoteUiHost`) from worker or streamer classes (`EOCVSimEngineImageStreamer`).
11. **No `runBlocking` on Hot Paths & No `Thread.sleep` Polling Loops**:
    - Never use `runBlocking { mutex.withLock { ... } }` on synchronous WebSocket, render, or EDT threads—use `ReentrantLock.withLock` or concurrent collections instead.
    - Never busy-wait with `while (...) Thread.sleep(...)` for process/lifecycle state; await completion via `CountDownLatch`, `CompletableFuture`, or existing event hooks (`onPaperVisionExit.once { ... }`).
12. **Repository Language (English Only)**:
    - Write all repository files—including source code, comments, docstrings, documentation, and `AGENTS.md`—strictly in English, even when the conversation with the user is in another language.

