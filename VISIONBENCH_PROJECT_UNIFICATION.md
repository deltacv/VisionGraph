# VisionBench 2027 Unified Project & API Migration Guide (`VisionBenchPlugin`)

> **Target Repository:** `EasyVision` (`build.gradle` and `VisionBenchPlugin/`)
> **Target Host Version:** `org.deltacv.visionbench:{common,vision}:2027.1.0-dev-1` (published to GitHub Packages from tag `s2027.1.0-dev-1`, commit `88aa336`)
> **Strict Architecture Rule:** `VisionBench` (`Common`, `VisionBenchCore`, `VisionBenchDesktop`) is **100% agnostic** of VisionGraph. Do **not** re-introduce dependencies on `VisionBenchCore` or `VisionBenchDesktop` internals. All integration must use `org.deltacv.eocvsim.plugin.api.*` and `org.deltacv.eocvsim.sandbox.nio.SandboxFileSystem`.

---

## Table of Contents

1. [Why Everything Changed (4.2.0 → 2027.1.0-dev-1)](#1-why-everything-changed-420--202710-dev-1)
2. [Part 1 — Complete Catalog of Breaking Changes](#2-part-1--complete-catalog-of-breaking-changes)
   - [2.1 Gradle Coordinates, Repositories, OpenCV & `plugin.toml`](#21-gradle-coordinates-repositories-opencv--plugintoml)
   - [2.2 `SandboxFileSystem` & `SandboxPath` Runtime Breakages (CRITICAL)](#22-sandboxfilesystem--sandboxpath-runtime-breakages-critical)
   - [2.3 `PipelineManagerApi` & `VisionBenchPipeline` Engine Breakages (Compile + Infinite Loop Bug)](#23-pipelinemanagerapi--visionbenchpipeline-engine-breakages-compile--infinite-loop-bug)
   - [2.4 Removed `VisionBenchCore` Internal Class Access (`DefaultPipelineInstantiator`)](#24-removed-visionbenchcore-internal-class-access-defaultpipelineinstantiator)
3. [Part 2 — New `WorkspaceApi` & `eocvsim_workspace.json` Schema v2 Contract](#3-part-2--new-workspaceapi--eocvsim_workspacejson-schema-v2-contract)
   - [3.1 `WorkspaceApi` Surface Cheat-Sheet](#31-workspaceapi-surface-cheat-sheet)
   - [3.2 `eocvsim_workspace.json` Schema v2 & Plugin Namespace](#32-eocvsim_workspacejson-schema-v2--plugin-namespace)
   - [3.3 Dual-Sandbox Storage Model (`projectFileSystem` vs `plugin.fileSystem`)](#33-dual-sandbox-storage-model-projectfilesystem-vs-pluginfilesystem)
4. [Part 3 — File-by-File Migration Plan in `EasyVision`](#4-part-3--file-by-file-migration-plan-in-easyvision)
   - [Step 1: Update `build.gradle`, `VisionBenchPlugin/build.gradle`, and `plugin.toml`](#step-1-update-buildgradle-visionbenchpluginbuildgradle-and-plugintoml)
   - [Step 2: Fix `StreamableNoReflectPipelineInstantiator.kt` & `EOCVSimPrevizSession.kt`](#step-2-fix-streamablenoreflectpipelineinstantiatorkt--eocvsimprevizsessionkt)
   - [Step 3: Refactor `VisionGraphProjectTree.kt` for `SandboxFileSystem` & File Filtering](#step-3-refactor-visiongraphprojecttreekt-for-sandboxfilesystem--file-filtering)
   - [Step 4: Refactor `VisionGraphProjectManager.kt` to `WorkspaceApi`](#step-4-refactor-visiongraphprojectmanagerkt-to-workspaceapi)
   - [Step 5: Register Graphs in `PipelineManagerApi` (`PipelineSource.PLUGIN` + `setPipelineAction`)](#step-5-register-graphs-in-pipelinemanagerapi-pipelinesourceplugin--setpipelineaction)
   - [Step 6: Update `VisionGraphPlugin.kt` & Retire/Simplify `PaperVisionTabPanel.kt`](#step-6-update-visiongraphpluginkt--retiresimplify-papervisiontabpanelkt)
   - [Step 7: Hybrid Projects (Java/Gradle + VisionGraph Codegen Export)](#step-7-hybrid-projects-javagradle--visiongraph-codegen-export)
5. [Part 4 — Build & Verification Checklist](#5-part-4--build--verification-checklist)

---

## 1. Why Everything Changed (`4.2.0` → `2027.1.0-dev-1`)

`EasyVision` currently compiles `VisionBenchPlugin` against `org.deltacv.EOCV-Sim:{Common,Vision}:4.2.0`. Since `4.2.0`, VisionBench underwent four major architectural changes:

1. **Maven Group & Dependency Overhaul (`2027.1.0`)**:
   - Group ID changed from `org.deltacv.EOCV-Sim` to `org.deltacv.VisionBench` on Maven Central, and **`org.deltacv.visionbench`** (`common`, `vision`, `visionbenchcore` in lowercase) on GitHub Packages (`https://maven.pkg.github.com/deltacv/VisionBench`), because GitHub Packages rejects uppercase Maven coordinates.
   - `org.openpnp:opencv:4.9.0-0` was replaced with **WPILib 2027 OpenCV (`4.13.0-3`)**.
   - Minimum Java toolchain is **Java 25** (already set in `VisionBenchPlugin/build.gradle`), and `EOCVSim.VERSION` is **`2027.1.0`**.
2. **Native BGR `VisionBenchPipeline` Execution Engine**:
   - `PipelineManager` now executes `org.deltacv.visionbench.pipeline.VisionBenchPipeline` instances instead of `OpenCvPipeline` directly.
   - Legacy `OpenCvPipeline` classes (including Janino-compiled VisionGraph previz classes) are still 100% supported, but at runtime they are wrapped inside **`org.openftc.easyopencv.OpenCvPipelineWrapper`**.
   - Consequently, `PipelineManagerApi.currentPipelineInstance` and `previousPipelineInstance` now return `VisionBenchPipeline?` instead of `OpenCvPipeline?`.
3. **Hardened Directory-Chroot `SandboxFileSystem`**:
   - `SandboxFileSystem` was redesigned to support both plugin-private ZIP sandboxes (`plugin.fileSystem`) and directory-confined host project sandboxes (`eocvSimApi.workspaceApi.projectFileSystem`) without exposing host `java.io.File` or `FileSystemProvider` escape hatches.
   - `SandboxFileSystem.provider()` now **throws `UnsupportedOperationException`**, breaking any `java.nio.file.Files.*` or `kotlin.io.path.*` calls on `SandboxPath`.
4. **Unified Project / Workspace Model (`WorkspaceApi` + `PipelineManagerApi` Actions)**:
   - Top-level `Workspace` menu became **`Project`** (`New Project...`, `Open Project...`, `Close Project`, dynamic plugin actions), creating projects by default in `~/.eocvsim/projects/<ProjectName>` via an IntelliJ-style dialog.
   - Plugins register templates (`WorkspaceTemplateDescriptor`), project menu actions (`WorkspaceActionDescriptor`), close guards (`WorkspaceCloseGuard`), per-plugin manifest config (`eocvsim_workspace.json` schema v2), and contextual pipeline actions (`PipelineActionDescriptor`).

---

## 2. Part 1 — Complete Catalog of Breaking Changes

### 2.1 Gradle Coordinates, Repositories, OpenCV & `plugin.toml`

| Item | Old (`4.2.0`) | New (`2027.1.0-dev-1`) |
|---|---|---|
| Maven Repository | Maven Central (`EOCV-Sim`) | GitHub Packages: `https://maven.pkg.github.com/deltacv/VisionBench` + WPILib 2027 repo `https://frcmaven.wpi.edu/artifactory/release` |
| Maven Group | `org.deltacv.EOCV-Sim` | `org.deltacv.visionbench` *(GitHub Packages; `org.deltacv.VisionBench` on Maven Central)* |
| Artifacts | `Common:4.2.0`, `Vision:4.2.0` | `common:2027.1.0-dev-1`, `vision:2027.1.0-dev-1` |
| OpenCV `compileOnly` | `org.openpnp:opencv:4.9.0-0` | `edu.wpi.first.thirdparty.frc2027.opencv:opencv-java:4.13.0-3` |
| Skiko `compileOnly` | `org.jetbrains.skiko:skiko-awt:0.8.18` | `org.jetbrains.skiko:skiko-awt:0.8.15` *(align with VisionBench host classloader)* |
| JAR `Main-Class` | `org.deltacv.papervision.plugin.EOCVSimIpcPaperVisionMain` *(stale)* | `org.deltacv.visiongraph.plugin.VisionGraphIpcMain` |
| `plugin.toml` `min-api-version` | `"4.2.0"` | `"2027.1.0"` |

> **Note on `super-access = true` in `plugin.toml`:**
> Reading and writing project files **no longer requires `SuperAccess`** because `eocvSimApi.workspaceApi.projectFileSystem` provides a chroot-confined `SandboxFileSystem`. However, `VisionBenchPlugin` **must keep `super-access = true`** in `plugin.toml` because it still spawns external JVM processes (`VisionGraphProcessRunner`, `RecoveryDaemonProcessManager`), opens localhost `WebSocketServer` ports, and compiles bytecode in-memory with Janino `SimpleCompiler`. Update `super-access-reason` accordingly so it accurately mentions IPC/editor process execution and live compilation rather than project filesystem access.

---

### 2.2 `SandboxFileSystem` & `SandboxPath` Runtime Breakages (CRITICAL)

In `Common:2027.1.0-dev-1`, `SandboxFileSystem` intentionally severed all host NIO provider escape hatches:

- **`SandboxFileSystem.provider()` throws `UnsupportedOperationException`**.
- **`SandboxPath.toFile()`, `SandboxPath.toUri()`, and `SandboxPath.register(...)` throw `UnsupportedOperationException`**.
- **NEVER call `java.nio.file.Files.*(path)` or `kotlin.io.path.*` I/O extensions (`path.exists()`, `path.isDirectory()`, `path.readText()`, `path.writeText()`, etc.) on a `SandboxPath`!** Every one of those methods internally calls `path.fileSystem.provider()` and **will crash at runtime with `UnsupportedOperationException`**.
  - Pure path-manipulation properties that only call `Path` interface methods—such as `path.fileName?.toString()`, `path.parent`, `path.resolve("foo")`, `path.toString()`—do **not** touch `provider()` and remain safe (prefer `path.toString()` and `path.fileName?.toString() ?: ""` over importing `kotlin.io.path.*`).

#### Exact Broken Call Sites in `VisionBenchPlugin` Today

1. **`VisionGraphProjectTree.kt`**:
   - Line 22: `import kotlin.io.path.isDirectory` (calls `Files.isDirectory` → `provider()` → **CRASH**)
   - Line 100: `rootPath.fileSystem.provider().newDirectoryStream(path) { true }` → **CRASH** (`provider()` throws `UnsupportedOperationException`)
   - Line 104: `if (entry.isDirectory())` → **CRASH**
2. **`VisionGraphProjectManager.kt`**:
   - Lines 63, 65: `import kotlin.io.path.exists`, `import kotlin.io.path.readText` → **CRASH** on any `SandboxPath`
   - Line 131: `if (projectPath.exists())` → **CRASH** (`fs.exists(projectPath)` must be used)
   - Line 367: `latestSourceFolder.resolve("${path}_$name.java").readText()` → **CRASH** (`fs.readText(...)` must be used)
   - Line 620: `if (projectPath.exists())` → **CRASH** (`fs.exists(projectPath)` must be used)
   - Line 643: `if (!sourceFile.exists())` → **CRASH** (`fs.exists(sourceFile)` or `fs.writeText(sourceFile, source)` must be used)
   - Line 316–323 & 643–647: `fileSystem.createFile(file)` followed by `fileSystem.write(file, ..., StandardOpenOption.WRITE)` — note that `StandardOpenOption.WRITE` alone **does not truncate** shorter content when overwriting an existing file, leaving trailing garbage bytes! Use `fs.writeText(path, text)` (which automatically creates parent directories and writes with `CREATE`, `TRUNCATE_EXISTING`, `WRITE`).

#### Available `SandboxFileSystem` Methods in `2027.1.0-dev-1`

Use these methods directly on `val fs: SandboxFileSystem`:

```kotlin
// Queries (accept both Path and String)
fs.exists(path)
fs.isDirectory(path)
fs.isRegularFile(path)

// Directory traversal (returns Stream<Path> or List<Path> of wrapped SandboxPath)
fs.list(dirPath).use { stream -> ... }
fs.walk(startPath, maxDepth).use { stream -> ... }
fs.listFiles(dirPath = "visiongraph", recursive = true, extension = "paperproj")

// Ergonomic Read / Write (UTF-8 by default; writeText/writeBytes auto-create parent dirs & truncate!)
val text: String = fs.readText(path)
val bytes: ByteArray = fs.readAllBytes(path)
fs.writeText(path, jsonString, createParents = true)
fs.writeBytes(path, byteArray, createParents = true)
fs.copyFromStream(inputStream, targetPath, replaceExisting = true, createParents = true)

// File / Directory mutations
fs.createDirectories(dirPath)
fs.copy(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
fs.move(sourcePath, targetPath, StandardCopyOption.REPLACE_EXISTING)
fs.delete(path)
fs.deleteIfExists(path)
fs.deleteRecursively(path)
```

#### Two Mandatory `projectFileSystem` Rules

1. **Never cache `workspaceApi.projectFileSystem` or `SandboxPath` across workspace switches**:
   When the user switches projects (`onWorkspaceChangeHook`), VisionBench closes the previous `projectFileSystem`. Any further operations on stale `SandboxPath` instances throw `ClosedFileSystemException`. Always access `eocvSimApi.workspaceApi.projectFileSystem` dynamically (or re-bind on `onWorkspaceChangeHook`).
2. **`eocvsim_workspace.json` is Read-Only inside `projectFileSystem`**:
   Attempting `projectFs.writeText("eocvsim_workspace.json", ...)` or `projectFs.delete("eocvsim_workspace.json")` throws **`SecurityException("Path is read-only in sandbox")`**! Never write `eocvsim_workspace.json` manually; mutate workspace config exclusively through `WorkspaceConfigDraft` (during template extraction) or `workspaceApi.updatePluginConfig { ... }`.

---

### 2.3 `PipelineManagerApi` & `VisionBenchPipeline` Engine Breakages (Compile + Infinite Loop Bug)

In `Common:2027.1.0-dev-1`, `PipelineManagerApi` changed:

```kotlin
// OLD (4.2.0):
abstract val previousPipelineInstance: OpenCvPipeline?
abstract val currentPipelineInstance: OpenCvPipeline?

// NEW (2027.1.0-dev-1):
abstract val previousPipelineInstance: org.deltacv.visionbench.pipeline.VisionBenchPipeline?
abstract val currentPipelineInstance: org.deltacv.visionbench.pipeline.VisionBenchPipeline?
```

When VisionBench instantiates an `OpenCvPipeline` (including classes registered via `PipelineInstantiatorApi`), `PipelineManagerApiImpl` wraps it in **`org.openftc.easyopencv.OpenCvPipelineWrapper(openCvPipeline)`** (located in module `Vision`, package `org.openftc.easyopencv`).

This breaks `EOCVSimPrevizSession.kt` in **two** ways:

1. **Compile Errors (`EOCVSimPrevizSession.kt:73, 155`)**:
   `latestPipeline = eocvSimApi.pipelineManagerApi.currentPipelineInstance` fails to compile because `latestPipeline` is `OpenCvPipeline?` while `currentPipelineInstance` is `VisionBenchPipeline?`.
2. **Hidden Infinite Refresh Loop Bug (`EOCVSimPrevizSession.kt:67, 166`)**:
   Look at lines 65–67 and 166 of `EOCVSimPrevizSession.kt`:
   ```kotlin
   // BROKEN IN 2027.1.0:
   val current = eocvSimApi.pipelineManagerApi.currentPipelineInstance ?: return@onPipelineChangeHook
   if (previzRunning && current::class.java != latestClass) { ... } // ALWAYS TRUE! current is OpenCvPipelineWrapper!
   ```
   and in `handlePrevizPing()`:
   ```kotlin
   // BROKEN IN 2027.1.0:
   if (!isChangingPipeline &&
       eocvSimApi.pipelineManagerApi.currentPipelineInstance?.javaClass != latestClass && // ALWAYS TRUE!
       latestSourceCode != null
   ) {
       refreshPreviz(latestSourceCode!!) // Recompiles & reloads every single ping!
   }
   ```
   Because `currentPipelineInstance` is an `OpenCvPipelineWrapper`, `current::class.java` is `OpenCvPipelineWrapper::class.java`, which is **never** equal to `latestClass`! If you only cast or ignore the type check, **every ping and every pipeline change hook will infinitely recompile and force-reload the previz pipeline!**

**Exact Fix Helper for Unwrapping `OpenCvPipeline`:**
```kotlin
import org.openftc.easyopencv.OpenCvPipeline
import org.openftc.easyopencv.OpenCvPipelineWrapper

fun PipelineManagerApi.currentOpenCvPipeline(): OpenCvPipeline? =
    (currentPipelineInstance as? OpenCvPipelineWrapper)?.pipeline
```
Use `eocvSimApi.pipelineManagerApi.currentOpenCvPipeline()` everywhere `EOCVSimPrevizSession` reads `latestPipeline` or compares `?.javaClass != latestClass`!

*(Note: `VariableTunerApi.newTunableFieldInstanceOf(virtualField: VirtualField, pipeline: Any)` in `VisionGraphPlugin.kt:366` now accepts `pipeline: Any`, so passing the unwrapped `OpenCvPipeline` from `currentPrevizSession?.latestPipeline` continues to work seamlessly.)*

---

### 2.4 Removed `VisionBenchCore` Internal Class Access (`DefaultPipelineInstantiator`)

`StreamableNoReflectPipelineInstantiator.kt:22, 38` currently imports:
```kotlin
import com.github.serivesmejia.eocvsim.pipeline.instantiator.DefaultPipelineInstantiator
```
This fails to compile in `2027.1.0-dev-1` because:
1. `DefaultPipelineInstantiator` lives in `VisionBenchCore` (not `Common` or `Vision`).
2. `DefaultPipelineInstantiator.instantiate(...)` now returns `VisionBenchPipeline`, whereas `PipelineInstantiatorApi.instantiatePipeline(...)` must return `OpenCvPipeline` (which `PipelineManagerApiImpl` then wraps in `OpenCvPipelineWrapper`).

Replace `DefaultPipelineInstantiator.instantiate(pipelineClass, telemetry)` with direct reflection (matching `DefaultPipelineInstantiator`'s exact 5-line constructor resolution: `(Telemetry)` first, then no-arg `()`). See [Step 2](#step-2-fix-streamablenoreflectpipelineinstantiatorkt--eocvsimprevizsessionkt) for the exact drop-in file.

---

## 3. Part 2 — New `WorkspaceApi` & `eocvsim_workspace.json` Schema v2 Contract

### 3.1 `WorkspaceApi` Surface Cheat-Sheet

`eocvSimApi.workspaceApi` (`org.deltacv.eocvsim.plugin.api.WorkspaceApi`) exposes:

```kotlin
// Active project state (NO SuperAccess required)
val projectFileSystem: SandboxFileSystem   // Chroot-confined to active project folder; replaced on project switch
val projectName: String                    // Active project folder name
val isDefaultWorkspace: Boolean            // true when user is in the internal "(Scratchpad - No Project)" folder
val javaCompilationEnabled: Boolean        // false for pure VisionGraph projects; true for Java/Gradle/Hybrid projects
val sourcesRelativePath: String            // e.g. "." or "TeamCode/src/main/java" (from eocvsim_workspace.json)
val resourcesRelativePath: String          // e.g. "." or "TeamCode/src/main/resources"
val excludedRelativePaths: List<String>
val excludedFileExtensions: List<String>
val lastChangedPaths: List<Path>           // External SandboxPaths changed in latest onWorkspaceFilesChangeHook batch

// Lifecycle hooks
val onWorkspaceChangeHook: HookApi         // Fired when user creates/opens/closes a project
val onWorkspaceFilesChangeHook: HookApi    // Debounced external file changes (self-mutations via projectFileSystem are auto-suppressed!)

// Per-plugin manifest block in eocvsim_workspace.json ("plugins" -> "deltacv:VisionGraph")
fun getPluginConfig(): PluginWorkspaceConfig?
fun updatePluginConfig(mutator: (PluginWorkspaceConfig) -> Unit)
fun addExcludedPath(relativePath: String)
fun addExcludedFileExtension(extension: String)

// UI & lifecycle extensions (auto-cleaned on plugin disable!)
fun registerTemplate(template: WorkspaceTemplateDescriptor)
fun unregisterTemplate(templateId: String)
fun registerProjectAction(action: WorkspaceActionDescriptor)
fun unregisterProjectAction(actionId: String)
fun registerCloseGuard(guard: WorkspaceCloseGuard)
fun unregisterCloseGuard(guard: WorkspaceCloseGuard)
```

Supporting types in `org.deltacv.eocvsim.plugin.api`:

```kotlin
data class PluginWorkspaceConfig(
    var enabled: Boolean = true,
    val paths: MutableMap<String, String> = linkedMapOf(),
    val settings: MutableMap<String, Any?> = linkedMapOf()
)

data class WorkspaceConfigDraft(
    var projectName: String = "",
    var javaCompilationEnabled: Boolean = true,
    var sourcesPath: String = ".",
    var resourcesPath: String = ".",
    val excludedPaths: MutableList<String> = mutableListOf(),
    val excludedFileExtensions: MutableList<String> = mutableListOf(),
    val pluginPaths: MutableMap<String, String> = linkedMapOf(),
    val pluginSettings: MutableMap<String, Any?> = linkedMapOf()
)

abstract class WorkspaceTemplateDescriptor {
    abstract val id: String
    abstract val name: String
    abstract val description: String
    open val icon: Icon? = null
    abstract fun extractTo(targetFs: SandboxFileSystem, config: WorkspaceConfigDraft): Boolean
}

data class WorkspaceActionDescriptor(
    val id: String,
    val title: String,
    val icon: Icon? = null,
    val isEnabled: () -> Boolean = { true },
    val onAction: (projectFs: SandboxFileSystem) -> Unit
)

fun interface WorkspaceCloseGuard {
    fun canClose(projectFs: SandboxFileSystem): Boolean
}
```

And in `PipelineManagerApi`:

```kotlin
enum class PipelineSource {
    CLASSPATH,
    RUNTIME,
    ANONYMOUS,
    PLUGIN // <-- Use this for project graphs! Cleared/managed by plugin, NOT wiped when ECJ recompiles Java files!
}

data class PipelineActionDescriptor(
    val label: String,
    val icon: Icon? = null,
    val tooltip: String? = null,
    val onAction: () -> Unit
)

fun setPipelineAction(pipelineClass: Class<*>, action: PipelineActionDescriptor?)
fun getPipelineAction(pipelineClass: Class<*>): PipelineActionDescriptor?
```

### 3.2 `eocvsim_workspace.json` Schema v2 & Plugin Namespace

`WorkspaceApiImpl` automatically namespaces plugin configuration using `"${pluginInfo.author}:${pluginInfo.name}"` from `plugin.toml`. Since `plugin.toml` declares `author = "deltacv"` and `name = "VisionGraph"`, calling `updatePluginConfig` or populating `config.pluginPaths` in `extractTo(...)` persists under `"deltacv:VisionGraph"`:

```json
{
  "schemaVersion": 2,
  "javaCompilationEnabled": false,
  "sourcesPath": "src",
  "resourcesPath": "resources",
  "excludedPaths": [],
  "excludedFileExtensions": [],
  "plugins": {
    "deltacv:VisionGraph": {
      "enabled": true,
      "paths": {
        "graphs": "visiongraph"
      },
      "settings": {}
    }
  },
  "eocvSimVersion": "2027.1.0"
}
```

**Built-in Hybrid Project Magic in `WorkspaceManager`:**
- Any directory listed in `plugins[*].paths.values` (such as `"visiongraph"`) is **automatically excluded** from `WorkspaceManager.resourceFiles` and **does not trigger** Java ECJ `CompiledPipelineManager.asyncBuild()` when `.paperproj` files inside it are edited!
- Self-mutations written by VisionGraph through `workspaceApi.projectFileSystem` are **automatically echo-suppressed** for 800 ms, so saving a `.paperproj` file will not bounce back as a redundant `onWorkspaceFilesChangeHook` notification to VisionGraph itself.
- **Important Initialization Timing:** The active project is **already loaded** before `EOCVSimPlugin.onLoad()` / `onEnable()` runs. Do **not** wait for `onWorkspaceChangeHook` to load the initial project's graphs—scan `workspaceApi.projectFileSystem` once during `onEnable()` and attach `onWorkspaceChangeHook` for subsequent switches.

### 3.3 Dual-Sandbox Storage Model (`projectFileSystem` vs `plugin.fileSystem`)

Keep a clean boundary between the two `SandboxFileSystem` instances available to `VisionGraphPlugin`:

| Data | Which `SandboxFileSystem`? | Why |
|---|---|---|
| `.paperproj` / `.pvproj` graph files | `eocvSimApi.workspaceApi.projectFileSystem` | Stored directly inside the user's project directory (e.g., `~/.eocvsim/projects/MyBot/visiongraph/MainPipeline.paperproj`), Git-friendly and portable across machines. |
| Exported `.java` pipeline codegen | `eocvSimApi.workspaceApi.projectFileSystem` (under `workspaceApi.sourcesRelativePath`) | Allows ECJ / Gradle in hybrid projects to compile exported Java pipelines immediately. |
| `.latest_source/` preview `.java` cache | `plugin.fileSystem` (plugin-private ZIP sandbox, namespaced by project key) | Ephemeral cache used to preview graphs without opening the editor. Keeping it in `plugin.fileSystem` avoids polluting the user's Git working tree with hidden `.latest_source/` files. |
| Pre-2027 legacy sandbox projects | `plugin.fileSystem` (read-only migration source) | Users upgrading from old VisionGraph versions still have `.paperproj` files at the root of `plugin.fileSystem`; offer a 1-click migration action to copy them into the active project's `projectFileSystem`. |

---

## 4. Part 3 — File-by-File Migration Plan in `EasyVision`

### Step 1: Update `build.gradle`, `VisionBenchPlugin/build.gradle`, and `plugin.toml`

#### 1.1 `EasyVision/build.gradle`
1. Update `eocvsim_version`:
   ```groovy
   eocvsim_version = '2027.1.0-dev-1'
   ```
   *(Also check line 24 of `EasyVision/build.gradle`: remove any stray trailing backslash after `{` if present.)*
2. In `allprojects.repositories`, add WPILib 2027 Maven and VisionBench GitHub Packages:
   ```groovy
   repositories {
       mavenLocal()
       mavenCentral()
       google()
       maven { url "https://maven.pkg.jetbrains.space/public/p/compose/dev" }
       maven { url "https://frcmaven.wpi.edu/artifactory/release" }
       maven {
           name = "VisionBenchGitHubPackages"
           url = uri("https://maven.pkg.github.com/deltacv/VisionBench")
           credentials {
               username = project.findProperty("gpr.user")?.toString() ?: System.getenv("GITHUB_ACTOR")
               password = project.findProperty("gpr.key")?.toString() ?: System.getenv("GITHUB_TOKEN")
           }
       }
   }
   ```
   > **Authentication (Local & GitHub Actions CI):**
   > - GitHub Packages **always requires authentication**, even for public packages.
   > - **Local:** add a GitHub Personal Access Token with `read:packages` to `~/.gradle/gradle.properties` as `gpr.user=<username>` and `gpr.key=<token>` (or export `GITHUB_ACTOR` / `GITHUB_TOKEN`).
   > - **GitHub Actions CI (`.github/workflows/build-and-publish.yml`):** because the VisionBench GitHub Packages are **public**, no extra PAT secret is needed—update `.github/workflows/build-and-publish.yml` to pass `GITHUB_ACTOR: ${{ github.actor }}` and `GITHUB_TOKEN: ${{ secrets.GITHUB_TOKEN }}` in the `env:` of every Gradle build/publish/test step (and include `packages: read` if the workflow specifies an explicit `permissions:` block).
   > - *(If `VisionBench` is also published locally via `./gradlew -PpublishVersion=2027.1.0-dev-1 publishToMavenLocal`, `mavenLocal()` resolves it offline too.)*

#### 1.2 `EasyVision/VisionBenchPlugin/build.gradle`
1. Fix the manifest `Main-Class` (currently points to stale `org.deltacv.papervision.plugin.EOCVSimIpcPaperVisionMain`):
   ```groovy
   tasks.withType(Jar).configureEach {
       manifest {
           attributes['Main-Class'] = 'org.deltacv.visiongraph.plugin.VisionGraphIpcMain'
       }
   }
   ```
2. Update `dependencies` from `org.deltacv.EOCV-Sim` + `openpnp` to `org.deltacv.VisionBench` + WPILib OpenCV `4.13.0-3` + Skiko `0.8.15`:
   ```groovy
   dependencies {
       implementation project(":DesktopPlatform")
       implementation project(":BrowserPlatform")

       compileOnly "org.jetbrains.kotlin:kotlin-stdlib"
       implementation "org.jetbrains.kotlin:kotlin-reflect:$kotlin_version"
       implementation "org.jetbrains.kotlinx:kotlinx-serialization-json:$kotlinx_serialization_version"
       implementation "com.google.code.gson:gson:$gson_version"

       implementation "ch.qos.logback:logback-classic:$logback_classic_version"

       compileOnly("org.deltacv.visionbench:common:$eocvsim_version") { transitive = false }
       signingTool("org.deltacv.visionbench:common:$eocvsim_version")
       compileOnly("org.deltacv.visionbench:vision:$eocvsim_version") { transitive = false }

       // WPILib 2027 OpenCV (replaces org.openpnp:opencv:4.9.0-0)
       compileOnly "edu.wpi.first.thirdparty.frc2027.opencv:opencv-java:4.13.0-3"

       compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
       compileOnly("org.jetbrains.skiko:skiko-awt:0.8.15")

       implementation 'org.codehaus.janino:janino:3.1.12'
       implementation 'org.java-websocket:Java-WebSocket:1.5.7'
       implementation 'info.picocli:picocli:4.7.6'

       implementation "org.deltacv:mackjpeg:$mackjpeg_version"

       ksp project(":AnnotationProcessor")
   }
   ```

#### 1.3 `EasyVision/VisionBenchPlugin/src/main/plugin.toml`
```toml
name = "VisionGraph"
author = "deltacv"
author-email = "dev@deltacv.org"
version = "{{version}}"
description = "Create your custom OpenCV algorithms using a user-friendly node editor, inspired by industry-leading interfaces! Quickly prototype your vision as you edit."

min-api-version = "2027.1.0"

super-access = true
super-access-reason = "VisionGraph requires permission to launch its hardware-accelerated node editor process, run live preview compilation, and stream frames over local IPC."

main = "org.deltacv.visiongraph.plugin.VisionGraphPlugin"
```

---

### Step 2: Fix `StreamableNoReflectPipelineInstantiator.kt` & `EOCVSimPrevizSession.kt`

#### 2.1 `StreamableNoReflectPipelineInstantiator.kt`
Remove the broken `DefaultPipelineInstantiator` import from `VisionBenchCore` and instantiate `OpenCvPipeline` directly:

```kotlin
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

    override fun disableApi() {}
}
```
*(Notice the optional `enableReflection` flag: during an active editor `EOCVSimPrevizSession` you pass `enableReflection = false` so VisionBench's Swing VariableTuner panel stays disabled while the editor's own ImGui nodes control TunableFields; when running a saved graph directly from the unified `Pipelines` list outside the editor, you can use normal reflection or `enableReflection = true`!)*

#### 2.2 `EOCVSimPrevizSession.kt`
Unwrap `OpenCvPipelineWrapper` whenever accessing `currentPipelineInstance` so both compilation AND identity checks (`current::class.java != latestClass`) work properly:

```kotlin
import org.openftc.easyopencv.OpenCvPipeline
import org.openftc.easyopencv.OpenCvPipelineWrapper

private fun PipelineManagerApi.currentOpenCvPipeline(): OpenCvPipeline? =
    (currentPipelineInstance as? OpenCvPipelineWrapper)?.pipeline
```

Update the three places in `EOCVSimPrevizSession.kt`:
1. In `onPipelineChangeHook` (lines 65–79):
   ```kotlin
   val current = eocvSimApi.pipelineManagerApi.currentOpenCvPipeline() ?: return@onPipelineChangeHook

   if (previzRunning && current.javaClass != latestClass) {
       isChangingPipeline = true
       eocvSimApi.pipelineManagerApi.changePipelineAnonymous(latestClass!!, force = true)
       latestPipeline = eocvSimApi.pipelineManagerApi.currentOpenCvPipeline()
       latestVirtualReflect = latestPipeline?.let { JvmVirtualReflection.contextOf(it) }
       isChangingPipeline = false
   }
   ```
2. In `refreshPreviz` (line 155 — also replace `!!` with safe null-handling so an in-progress switch never throws NPE):
   ```kotlin
   latestPipeline = eocvSimApi.pipelineManagerApi.currentOpenCvPipeline()
   latestVirtualReflect = latestPipeline?.let { JvmVirtualReflection.contextOf(it) }
   ```
3. In `handlePrevizPing` (line 166):
   ```kotlin
   if (!isChangingPipeline &&
       eocvSimApi.pipelineManagerApi.currentOpenCvPipeline()?.javaClass != latestClass &&
       latestSourceCode != null
   ) {
       refreshPreviz(latestSourceCode!!)
   }
   ```

---

### Step 3: Refactor `VisionGraphProjectTree.kt` for `SandboxFileSystem` & File Filtering

In the old isolated sandbox, every file was assumed to be a VisionGraph project. In a unified project directory on disk, `eocvsim_workspace.json`, `build.gradle`, `gradlew`, `src/main/java/*.java`, `.git/`, etc. live in the same workspace!

Refactor `VisionGraphProjectTree` to:
1. Accept `(val fs: SandboxFileSystem, val rootPath: Path)`.
2. Use **`fs.list(path)`** and **`fs.isDirectory(entry)`** (zero `provider()` or `kotlin.io.path.*` calls!).
3. Only include files ending with **`.paperproj`** or **`.pvproj`** (`SUPPORTED_EXTENSIONS`).
4. Prune directories that contain no VisionGraph projects (and skip `.git`, `.gradle`, `build`, `out`, `.idea`, hidden `.*` folders) so Java/Gradle folders never clutter the VisionGraph tree.

```kotlin
package org.deltacv.visiongraph.plugin.project

import org.deltacv.eocvsim.sandbox.nio.SandboxFileSystem
import java.nio.file.Path
import java.util.Locale
import java.util.stream.Collectors

class VisionGraphProjectTree(
    val fs: SandboxFileSystem,
    val rootPath: Path
) {
    companion object {
        val GRAPH_EXTENSIONS = setOf("paperproj", "pvproj")
        val IGNORED_DIRS = setOf(".git", ".gradle", ".idea", ".vscode", "build", "out", "bin")

        fun isGraphFileName(fileName: String): Boolean {
            val dot = fileName.lastIndexOf('.')
            if (dot <= 0) return false
            val ext = fileName.substring(dot + 1).lowercase(Locale.ROOT)
            return ext in GRAPH_EXTENSIONS
        }

        fun stripGraphExtension(fileName: String): String {
            for (ext in GRAPH_EXTENSIONS) {
                val suffix = ".$ext"
                if (fileName.endsWith(suffix, ignoreCase = true)) {
                    return fileName.dropLast(suffix.length)
                }
            }
            return fileName
        }
    }

    val rootTree: TreeNode.Folder = if (fs.exists(rootPath) && fs.isDirectory(rootPath)) {
        scanDeep(rootPath, isRoot = true)
    } else {
        TreeNode.Folder("", emptyList())
    }

    val projects by lazy { getAllProjects(rootTree) }
    val folders by lazy { getAllFolders(rootTree) }

    private fun scanDeep(path: Path, isRoot: Boolean = false): TreeNode.Folder {
        val folderName = if (isRoot) "" else (path.fileName?.toString() ?: "")
        val children = mutableListOf<TreeNode>()

        val entries = fs.list(path).use { stream ->
            stream.collect(Collectors.toList())
        }.sortedBy { it.fileName?.toString()?.lowercase(Locale.ROOT) ?: "" }

        for (entry in entries) {
            val entryName = entry.fileName?.toString() ?: continue
            if (entryName.startsWith(".")) continue

            if (fs.isDirectory(entry)) {
                if (entryName in IGNORED_DIRS) continue
                val subFolder = scanDeep(entry, isRoot = false)
                if (subFolder.nodes.isNotEmpty()) {
                    children.add(subFolder)
                }
            } else if (isGraphFileName(entryName)) {
                children.add(TreeNode.Project(entryName))
            }
        }

        return TreeNode.Folder(folderName, children)
    }

    // Keep getAllProjects, getAllFolders, get(...), print(), and sealed class TreeNode unchanged
}
```

---

### Step 4: Refactor `VisionGraphProjectManager.kt` to `WorkspaceApi`

Update `VisionGraphProjectManager` (`VisionBenchPlugin/src/main/kotlin/org/deltacv/visiongraph/plugin/project/VisionGraphProjectManager.kt`) with the following changes:

1. **Separate `projectFs` (active workspace) from `cacheFs` (`plugin.fileSystem`)**:
   - Rename constructor parameter `fileSystem: SandboxFileSystem` → `val pluginFileSystem: SandboxFileSystem` (the plugin's private ZIP sandbox).
   - Add dynamic accessors for the active VisionBench project:
     ```kotlin
     val projectFs: SandboxFileSystem
         get() = eocvSim.workspaceApi.projectFileSystem

     /**
      * Relative directory inside the project where new VisionGraph files are created.
      * Reads `"graphs"` from `eocvsim_workspace.json` -> `plugins["deltacv:VisionGraph"].paths["graphs"]`,
      * defaulting to `"visiongraph"` for hybrid projects or `"."` if graphs already sit at root.
      */
     val graphsRelativeRoot: String
         get() = eocvSim.workspaceApi.getPluginConfig()?.paths?.get("graphs")
             ?.trim()?.trim('/')?.ifEmpty { "." }
             ?: "visiongraph"
     ```
   - **Never cache `val root: Path` in `VisionGraphProjectManager`**: replace the old `val root: Path = fileSystem.getPath("")` field with a dynamic getter (`val projectRoot: Path get() = projectFs.getPath("/")`) so switching workspaces never leaves a stale `SandboxPath` from a closed filesystem.
   - Scan `VisionGraphProjectTree(projectFs, projectRoot)` (scanning from `"/"` with `IGNORED_DIRS` and `GRAPH_EXTENSIONS` discovers graphs inside `visiongraph/` AND any `.paperproj` placed anywhere in an opened folder, while new graphs created via `newProject(...)` default to `graphsRelativeRoot` when `path.isBlank()`!).
   - Before writing a new graph into a project that doesn't yet have `"deltacv:VisionGraph"` in `eocvsim_workspace.json` (e.g., an existing Gradle/Java project), register the `"graphs"` path so `WorkspaceManager` excludes it from Java resource scanning and ECJ rebuilds:
     ```kotlin
     private fun ensurePluginWorkspaceConfig() {
         if (eocvSim.workspaceApi.isDefaultWorkspace) return
         if (eocvSim.workspaceApi.getPluginConfig()?.paths?.get("graphs") == null) {
             eocvSim.workspaceApi.updatePluginConfig { cfg ->
                 cfg.enabled = true
                 cfg.paths.putIfAbsent("graphs", "visiongraph")
             }
         }
     }
     ```
     Call `ensurePluginWorkspaceConfig()` inside `newProject(...)` (and default blank `path` to `graphsRelativeRoot`).

2. **Replace Every `kotlin.io.path.*` Call on `SandboxPath` & Preserve `FileAlreadyExistsException`**:
   - Remove `import kotlin.io.path.exists` and `import kotlin.io.path.readText` (replace `path.pathString` with `path.toString()`).
   - Use `projectFs.writeText(projectFile, json)` in `newProject(...)` and `saveCurrentProject(...)`.
   - **Preserve `FileAlreadyExistsException` in `newProject(...)`**: previously `fileSystem.createFile(projectFile)` threw `FileAlreadyExistsException` on duplicate names, which `importProjectAsk` and `cloneProjectAsk` catch to re-prompt the user. Because `projectFs.writeText(...)` truncates/overwrites existing files, add an explicit `overwrite: Boolean = false` parameter to `newProject(...)` and check `if (!overwrite && projectFs.exists(projectFile)) throw java.nio.file.FileAlreadyExistsException(projectFile.toString())` (passing `overwrite = true` only from `recoverProject(...)`).
   - Use `projectFs.readText(...)` in `readProjectFile(...)`.
   - Use `projectFs.deleteIfExists(path)` in `bulkDeleteProjects(...)`.
   - Keep `.latest_source` inside `pluginFileSystem` (namespaced by project key `val workspaceKey = "${eocvSim.workspaceApi.projectName}_${projectFs.hash}".replace(Regex("[^A-Za-z0-9_.-]"), "_")`), using `pluginFileSystem.exists(sourceFile)`, `pluginFileSystem.readText(sourceFile)`, and `pluginFileSystem.writeText(sourceFile, source)`.

3. **Multi-Project Crash Recovery Safety (`RecoveredProject`)**:
   - **Critical Bug to Avoid:** Previously, `RecoveredProject.originalProjectPath` was just `"/MainPipeline.paperproj"`, and `VisionGraphProjectManager.recoveredProjects` (line 150) executed `else { file.delete() }` whenever `projectPath` didn't exist in the current filesystem! Across multiple VisionBench projects, if Project A crashes and VisionBench opens into Project B, Project B would **delete Project A's recovery file** if unscoped!
   - **Fix:** Scope `originalProjectPath` (or prefix it) with the workspace scope ID, e.g. `"${eocvSim.workspaceApi.projectName}::${projectPath}"`:
     - When scanning `recoveryFolder` in `recoveredProjects`:
       - Parse `val parts = recoveredProject.originalProjectPath.split("::", limit = 2)`.
       - If `parts.size == 2 && parts[0] != eocvSim.workspaceApi.projectName`, **skip it without deleting `file`!** (It belongs to another project and will be offered when the user opens that project.)
       - Only delete stale recovery files when `parts[0] == eocvSim.workspaceApi.projectName` and `!projectFs.exists(projectFs.getPath(relativePath))` or `recoveredProject.date <= project.timestamp`.
     - **Consistent Prefix Handling in `recoverProject(...)` & `discardCurrentRecovery()`**: strip the `"projectName::"` prefix before calling `projectFs.getPath(relativePath)` in `recoverProject(...)`, and compute `hashCodeString` from the exact same scoped string in both `sendRecoveryProject(...)` and `discardCurrentRecovery()`.
     - Run `plugin.recoverProjects()` both on initial startup AND whenever `onWorkspaceChangeHook` switches to a different project!

4. **Subscribe to `WorkspaceApi` Hooks & Register `WorkspaceCloseGuard`**:
   In `VisionGraphProjectManager.init()` (or `onEnable()`):
   ```kotlin
   // 1. Prevent switching/closing the active VisionBench project while VisionGraph editor is open
   eocvSim.workspaceApi.registerCloseGuard { _ ->
       if (VisionGraphProcessRunner.isRunning) {
           SwingUtilities.invokeLater {
               JOptionPane.showMessageDialog(
                   eocvSim.visualizerApi.frame,
                   "Please save and close the active VisionGraph editor window before switching or closing the project.",
                   "VisionGraph Editor Running",
                   JOptionPane.WARNING_MESSAGE
               )
           }
           false
       } else {
           true
       }
   }

   // 2. React to project switches (New Project / Open Project / Close Project)
   eocvSim.workspaceApi.onWorkspaceChangeHook {
       closeCurrentProject()
       refresh()
       plugin.checkRecoveryOnMainLoop()
   }

   // 3. React to external file additions/renames/deletions on disk (git pull, explorer, etc.)
   eocvSim.workspaceApi.onWorkspaceFilesChangeHook {
       val changed = eocvSim.workspaceApi.lastChangedPaths
       if (changed.isEmpty() || changed.any { VisionGraphProjectTree.isGraphFileName(it.fileName?.toString() ?: "") }) {
           refresh()
       }
   }
   ```

5. **Legacy Sandbox Migration Helper**:
   Check if `pluginFileSystem` contains any `.paperproj` files outside `.latest_source`:
   ```kotlin
   fun hasLegacySandboxProjects(): Boolean =
       pluginFileSystem.listFiles("/", recursive = true, extension = "paperproj")
           .any { !it.toString().startsWith("/.latest_source/") }

   fun migrateLegacySandboxProjects(): Int {
       ensurePluginWorkspaceConfig()
       val legacyFiles = pluginFileSystem.listFiles("/", recursive = true, extension = "paperproj")
           .filter { !it.toString().startsWith("/.latest_source/") }
       var migrated = 0
       for (legacyPath in legacyFiles) {
           val rel = legacyPath.toString().trimStart('/')
           val targetRel = if (graphsRelativeRoot == ".") rel else "$graphsRelativeRoot/$rel"
           val targetPath = projectFs.getPath(targetRel)
           if (!projectFs.exists(targetPath)) {
               projectFs.writeBytes(targetPath, pluginFileSystem.readAllBytes(legacyPath), createParents = true)
               migrated++
           }
       }
       if (migrated > 0) refresh()
       return migrated
   }
   ```

---

### Step 5: Register Graphs in `PipelineManagerApi` (`PipelineSource.PLUGIN` + `setPipelineAction`)

VisionBench Desktop's main `PipelineSelectorPanel` now supports `PipelineSource.PLUGIN` pipelines and `PipelineActionDescriptor` contextual actions:
- **Single-click** in `Pipelines`: switches the active simulator viewport to that pipeline.
- **Double-click**, **Right-click → `<label>`**, or **Clicking the contextual action button** in `PipelineSelectorButtonsPanel`: runs `PipelineActionDescriptor.onAction()`!
- Note that `PipelineSelectorPanel` displays **`pipeline.clazz.simpleName`** as the list item name.

To make every `.paperproj` / `.pvproj` in the active project appear seamlessly in the main `Pipelines` list:

1. **Generate a `Class<out OpenCvPipeline>` per Graph**:
   - Derive a valid Java class identifier from the graph file name:
     ```kotlin
     val baseName = VisionGraphProjectTree.stripGraphExtension(project.name)
     val className = baseName.toValidIdentifier().ifBlank { "VisionGraphPipeline" }
     ```
     *(If multiple graphs in subfolders share the same filename, prefix with folder name, e.g. `Auton_RedPipeline`.)*
   - Check if cached Java source exists in `pluginFileSystem` (`.latest_source/<workspaceKey>/<graphKey>.java`):
     - Share one helper for `<workspaceKey>/<graphKey>.java` between `saveLatestSource(...)` and `compilePreviewOrPlaceholderClass(...)` (using `VisionGraphProjectTree.stripGraphExtension(...)` so both `.paperproj` and `.pvproj` resolve identically).
     - **If cached source exists**: ensure its public class name matches `className` (so `PipelineSelectorPanel` displays `className` instead of a stale identifier, or compile as-is via `SinglePipelineCompiler.compilePipeline(source)` if already matching).
     - **If no cached source exists yet** (e.g., a freshly created template graph before the user has opened the VisionGraph editor): compile a tiny placeholder `OpenCvPipeline` via `SinglePipelineCompiler.compilePipeline(...)` with class name `className` that draws `"Double-click or press 'Edit Graph' to edit $baseName in VisionGraph"` on `Canvas` / `Telemetry` (just like `VisionGraphDefaultPipeline`, without `@Disabled`!).

2. **Sync `PipelineSource.PLUGIN` Classes on `VisionGraphProjectManager.refresh()`**:
   ```kotlin
   fun syncGraphsToPipelineManager() {
       onMainUpdate.once {
           val pm = eocvSim.pipelineManagerApi

           // Clear previous graph classes & actions owned by VisionGraph
           for (oldClass in registeredGraphClasses) {
               pm.setPipelineAction(oldClass, null)
           }
           pm.removeAllPipelinesFrom(PipelineManagerApi.PipelineSource.PLUGIN)
           registeredGraphClasses.clear()

           for (graphNode in projects) {
               val clazz = compilePreviewOrPlaceholderClass(graphNode) ?: continue
               pm.addPipelineClass(
                   clazz,
                   PipelineManagerApi.PipelineSource.PLUGIN,
                   hidden = false
               )
               pm.setPipelineAction(
                   clazz,
                   PipelineManagerApi.PipelineActionDescriptor(
                       label = "Edit Graph",
                       tooltip = "Open ${graphNode.name} in the VisionGraph node editor",
                       onAction = { requestOpenProject(graphNode) }
                   )
               )
               registeredGraphClasses.add(clazz)
           }
       }
   }
   ```
   - Call `syncGraphsToPipelineManager()` at the end of `refresh()` and whenever `VisionGraphProcessRunner.onPaperVisionExit` finishes editing a graph (so the newly saved `.latest_source` immediately updates the live pipeline in VisionBench!).
   - Because these pipelines use **`PipelineSource.PLUGIN`** (not `RUNTIME`), ECJ recompilations of `.java` files in hybrid projects (`CompiledPipelineManager`) will **never** wipe VisionGraph's pipelines!

---

### Step 6: Update `VisionGraphPlugin.kt` & Retire/Simplify `PaperVisionTabPanel.kt`

#### 6.1 Register the `"visiongraph"` Project Template (`VisionGraphPlugin.kt`)
Register `WorkspaceTemplateDescriptor` in `onEnable()` so `"VisionGraph"` appears as a first-class card in VisionBench's **Project → New Project...** dialog (creating projects in `~/.eocvsim/projects/<ProjectName>` by default):

```kotlin
eocvSimApi.workspaceApi.registerTemplate(object : WorkspaceTemplateDescriptor() {
    override val id = "visiongraph"
    override val name = "VisionGraph"
    override val description = "Visual node-based OpenCV pipeline project (no Java setup required)"
    override val icon: Icon? = loadVisionGraphIcon()

    override fun extractTo(targetFs: SandboxFileSystem, config: WorkspaceConfigDraft): Boolean {
        config.javaCompilationEnabled = false
        config.sourcesPath = "src"
        config.resourcesPath = "resources"
        config.pluginPaths["graphs"] = "visiongraph"

        val starterName = "MainPipeline"
        val starterGraph = VisionGraphProject(
            timestamp = Instant.now().toEpochMilli(),
            path = "visiongraph",
            name = starterName,
            data = JsonObject(emptyMap())
        )
        targetFs.writeText(
            "visiongraph/$starterName.paperproj",
            Json.encodeToString(starterGraph),
            createParents = true
        )
        return true
    }
})
```

#### 6.2 Register Contextual Actions in the Unified `Project` Menu (`VisionGraphPlugin.kt`)
Remove the old `File -> New -> VisionGraph` menu injection (`VisionGraphPlugin.kt:91-110`) and register project actions via `workspaceApi.registerProjectAction(...)`:

```kotlin
eocvSimApi.workspaceApi.registerProjectAction(
    WorkspaceActionDescriptor(
        id = "visiongraph.new_graph",
        title = "New VisionGraph Pipeline...",
        onAction = { _ ->
            val frame = eocvSimApi.visualizerApi.frame ?: return@WorkspaceActionDescriptor
            if (eocvSimApi.workspaceApi.isDefaultWorkspace) {
                val choice = JOptionPane.showConfirmDialog(
                    frame,
                    "No project is currently open (Scratchpad mode).\nWould you like to create or open a Project first?",
                    "Scratchpad Active",
                    JOptionPane.YES_NO_CANCEL_OPTION
                )
                if (choice == JOptionPane.YES_OPTION) {
                    eocvSimApi.visualizerApi.dialogFactoryApi.createWorkspaceDialog()
                    return@WorkspaceActionDescriptor
                } else if (choice != JOptionPane.NO_OPTION) {
                    return@WorkspaceActionDescriptor
                }
            }
            visionGraphProjectManager.newProjectAsk(frame)
        }
    )
)

eocvSimApi.workspaceApi.registerProjectAction(
    WorkspaceActionDescriptor(
        id = "visiongraph.import_graph",
        title = "Import VisionGraph Pipeline...",
        onAction = { _ ->
            eocvSimApi.visualizerApi.frame?.let { visionGraphProjectManager.importProjectAsk(it) }
        }
    )
)

eocvSimApi.workspaceApi.registerProjectAction(
    WorkspaceActionDescriptor(
        id = "visiongraph.migrate_legacy",
        title = "Import Legacy Sandbox Graphs...",
        isEnabled = { visionGraphProjectManager.hasLegacySandboxProjects() },
        onAction = { _ ->
            val frame = eocvSimApi.visualizerApi.frame ?: return@WorkspaceActionDescriptor
            val count = visionGraphProjectManager.migrateLegacySandboxProjects()
            JOptionPane.showMessageDialog(
                frame,
                "Imported $count legacy VisionGraph pipeline(s) into ${eocvSimApi.workspaceApi.projectName}.",
                "Legacy Migration Complete",
                JOptionPane.INFORMATION_MESSAGE
            )
        }
    )
)
```

#### 6.3 Initial Workspace Sync in `onEnable()`
Remember that `WorkspaceManager` loads the active workspace *before* `onEnable()`. At the end of `VisionGraphPlugin.onEnable()`:
```kotlin
visionGraphProjectManager.refresh() // Scans initial projectFileSystem & registers graphs in PipelineManagerApi
```
Also update `PrevizAskNameMessage` and `AskProjectGenClassNameMessage` in `VisionGraphPlugin.kt:205-220` to use `VisionGraphProjectTree.stripGraphExtension(...)` instead of `.replaceLast(".paperproj", "")` so both `.paperproj` and `.pvproj` extensions are handled cleanly.

#### 6.4 Remove Duplicated `SourceSelectorPanel` & Tab Hijacking (`PaperVisionTabPanel.kt`)
Previously, `PaperVisionTabPanel.kt`:
1. Created a duplicate `SourceSelectorPanel` (`createSourceSelectorPanel()`), causing two competing input-source selectors in the sidebar.
2. Hooked `sidebar.tabChangeHook` in `VisionGraphPlugin.kt:86-89` to force-switch the active pipeline to `VisionGraphDefaultPipeline` whenever the user clicked tabs.

**Required Cleanup:**
1. **Delete `sidebar.tabChangeHook` pipeline hijacking** (`VisionGraphPlugin.kt:86-89`) and `onPipelineChangeHook { switchToDefaultPipelineIfNecessary() }` (`VisionGraphPlugin.kt:116-118`). Switching sidebar tabs must **never** change the user's active pipeline.
2. **Delete `sourceSelectorPanelApi` from `PaperVisionTabPanel.kt`**. Input sources are managed exclusively in VisionBench's main `Sources` panel (and via the IPC `InputSourceWindow` inside the VisionGraph editor).
3. For `PaperVisionTabPanel` itself, choose one of two clean UX options:
   - **Option A (Recommended — Fully Unified Sidebar):** Do not add `PaperVisionTabPanel` to `sidebarApi` at all; graphs already appear directly in the main `Pipelines` tab with `"Edit Graph"` (double-click / right-click / button) and graph creation/import/clone/delete actions live in the `Project` menu.
   - **Option B (Lightweight Graph Organizer Tab):** Keep `PaperVisionTabPanel` **only** as a folder/graph organizer tree (`New Graph`, `Clone/Export/Delete`, `Open in Editor`) with **no** `SourceSelectorPanel` and **no** forced `VisionGraphDefaultPipeline` switching, while single-clicking a graph in the tree simply selects its corresponding `PipelineSource.PLUGIN` entry in `pipelineManagerApi`!

---

### Step 7: Hybrid Projects (Java/Gradle + VisionGraph Codegen Export)

Because a single VisionBench project can have `javaCompilationEnabled = true` (e.g., a *Gradle / VS Code* project or FTC `TeamCode` folder) **and** contain `visiongraph/*.paperproj` graphs:

1. **Coexistence in `Pipelines`**:
   - Hand-written `.java` pipelines are compiled by ECJ under `PipelineSource.RUNTIME`.
   - VisionGraph `.paperproj` pipelines are registered by VisionGraph under `PipelineSource.PLUGIN`.
   - Both appear side-by-side in the main `Pipelines` selector without overwriting each other!
2. **Direct Java Codegen Export into `sourcesRelativePath`**:
   - Add an action (e.g., `"Export Java Pipeline to Project Sources..."` in `Project` menu or inside the VisionGraph editor's code export flow) that writes the generated `.java` source directly into `eocvSimApi.workspaceApi.sourcesRelativePath` via `projectFs`:
     ```kotlin
     fun exportGraphJavaToProjectSources(className: String, javaSource: String, packagePath: String = ""): Path {
         val srcRoot = eocvSim.workspaceApi.sourcesRelativePath.trim().trim('/').ifEmpty { "." }
         val pkgRel = packagePath.trim().trim('/').replace('.', '/')
         val targetRel = listOf(srcRoot, pkgRel, "$className.java")
             .filter { it.isNotEmpty() && it != "." }
             .joinToString("/")
         return projectFs.writeText(targetRel, javaSource, createParents = true)
     }
     ```
   - If `eocvSim.workspaceApi.javaCompilationEnabled` is `true`, VisionBench's `FileWatcher` + `CompiledPipelineManager` will automatically detect and compile the exported `.java` file! (Note: if a graph with the same `simpleName` is already registered under `PipelineSource.PLUGIN`, either suffix the exported Java class or skip registering a duplicate `PLUGIN` preview when a compiled `RUNTIME` class of the same name exists.)

---

## 5. Part 4 — Build & Verification Checklist

Run these steps in `EasyVision` to verify the migration end-to-end:

1. **Compile & Package the Plugin Fat JAR**:
   ```bash
   ./gradlew :VisionBenchPlugin:shadowJar
   ```
   - Confirm zero compilation errors against `org.deltacv.visionbench:{common,vision}:2027.1.0-dev-1`.
   - Search `VisionBenchPlugin/src` to confirm **zero** occurrences of:
     - `import kotlin.io.path.` on `SandboxPath` *(note: `RecoveryDaemonClientMain.kt` uses `java.nio.file.Files` / `kotlin.io.path.writeText` on local host `java.io.File` paths in `~/.papervision/papervision_recovery/`, which is safe and expected)*
     - `java.nio.file.Files.` on `SandboxPath`
     - `.fileSystem.provider()`
     - `DefaultPipelineInstantiator`
     - direct writes to `eocvsim_workspace.json`

2. **Install & Smoke-Test in VisionBench Desktop (`2027.1.0`)**:
   - Copy `VisionBenchPlugin/build/libs/VisionGraphPlugin-*-all.jar` into VisionBench's plugins folder (or load via Plugin Manager).
   - **Test 1 — New VisionGraph Project**:
     - Click **Project → New Project...**.
     - Verify the **VisionGraph** template card appears alongside *Gradle / VS Code* and *Java Files*.
     - Create a project named `TestVisionGraph` (defaults to `~/.eocvsim/projects/TestVisionGraph`).
     - Verify `eocvsim_workspace.json` has `"schemaVersion": 2`, `"javaCompilationEnabled": false`, and `"plugins" -> "deltacv:VisionGraph" -> "paths" -> "graphs": "visiongraph"`, and `visiongraph/MainPipeline.paperproj` exists on disk.
     - Verify ECJ does **not** run or show missing-Java-files warnings.
   - **Test 2 — Unified Pipeline List & Contextual Action**:
     - Verify `MainPipeline` appears in the main `Pipelines` list.
     - Verify an **"Edit Graph"** button appears in `PipelineSelectorButtonsPanel` when `MainPipeline` is selected, and both double-clicking and right-clicking `MainPipeline` open the VisionGraph editor (`SkikoDrawDataPanel` / Browser / LWJGL).
   - **Test 3 — Live Previz, Streaming & Variable Tuning**:
     - Edit nodes in the VisionGraph editor; verify `EOCVSimPrevizSession` compiles once per graph change (no infinite ping recompile loop!), streams frames via `EOCVSimEngineImageStreamer` (`Skiko` raw pixels or `MackJPEG`), and updates tunable node parameters in real time.
     - Save and close the editor; verify `MainPipeline` in VisionBench immediately reflects the updated graph logic.
   - **Test 4 — Hybrid Gradle + VisionGraph Project**:
     - Create or open a *Gradle / VS Code* project (`javaCompilationEnabled = true`).
     - Run **Project → New VisionGraph Pipeline...** and create `AutoGraph`.
     - Verify `AutoGraph` (`PipelineSource.PLUGIN`) and compiled `.java` pipelines (`PipelineSource.RUNTIME`) coexist in `Pipelines`, and clicking **Project → Build Java Files** does **not** remove `AutoGraph`.
   - **Test 5 — Close Guard & Multi-Project Recovery**:
     - While the VisionGraph editor window is open, try **Project → Close Project** or **Project → Open Project...** and verify `WorkspaceCloseGuard` blocks the switch with a clear dialog.
     - Simulate an unsaved editor crash (`kill -9` on `VisionGraphIpcMain`), reopen the project, and verify `ProjectRecoveryPanel` recovers the graph into `projectFileSystem` without deleting recovery snapshots belonging to other workspaces.
