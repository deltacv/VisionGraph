# Especificación de Migración: Acciones Declarativas Agnósticas de UI para `VisionGraphPlugin`

> **Repositorio destino:** `EasyVision` (`VisionBenchPlugin/`)  
> **Dependencia requerida:** `org.deltacv.visionbench:{common,vision}:2027.1.0-dev-*` (desde commit `fc4a2da` en `dev` o `publishToMavenLocal` local)

---

## 1. Propósito

Actualmente, `VisionBenchServer` ejecuta los plugins en modo headless (`java.awt.headless = true`), donde `eocvSimApi.visualizerApi` **no está disponible** y lanza:

```text
java.lang.UnsupportedOperationException: VisualizerApi is not available in headless/server mode (requested by plugin VisionGraphPlugin)
```

Cuando un usuario intenta crear o importar un pipeline de VisionGraph desde la Web UI (por ejemplo desde `+ New ▾` en `Pipelines` o desde `ProjectsModal`), `VisionGraphPlugin.registerWorkspaceExtensions` intenta obtener `eocvSimApi.visualizerApi.frame` para abrir `JOptionPane` / `JFileChooser`, provocando un fallo `500` en `POST /api/workspace/action`.

El propósito de esta migración es **desacoplar completamente la lógica de negocio de `VisionGraphPlugin` de Swing/AWT**, adoptando el contrato declarativo de `WorkspaceActionDescriptor` en VisionBench para que:
1. El plugin únicamente declare **qué datos necesita** (`WorkspaceActionField`) y **qué hacer con ellos** (`onSubmit(projectFs, inputs)`).
2. El host se encargue de renderizar la UI nativa correspondiente: **Swing** en `VisionBenchDesktop` y **Svelte** en `VisionBenchServer/webapp`.

---

## 2. Scope (Alcance)

### Incluido en el alcance
- **`VisionGraphPlugin.kt`** (`registerWorkspaceExtensions` y cualquier otro punto de entrada de acciones de proyecto):
  - `visiongraph.new_graph` (*"New VisionGraph Pipeline..."*)
  - `visiongraph.import_graph` (*"Import VisionGraph Pipeline..."*)
  - `visiongraph.migrate_legacy` (*"Import Legacy Sandbox Graphs..."*)
- **`VisionGraphProjectManager.kt`**:
  - Extraer/exponer métodos headless puros (sin `JFrame`, `Component`, `JOptionPane`, ni `JFileChooser`) para crear, importar por bytes y migrar grafos dentro de `SandboxFileSystem`.
  - Mantener el comportamiento existente de registro en `PipelineManagerApi` (`PipelineSource.PLUGIN`), supresión de auto-eco y refresco de árbol.
- **Manejo seguro de `visualizerApi` durante el ciclo de vida del plugin**:
  - Garantizar que `onLoad()`, `onEnable()`, `registerWorkspaceExtensions()` y las acciones de proyecto no accedan a `eocvSimApi.visualizerApi` ni instancien componentes Swing en modo headless.

### Fuera de alcance
- **Editor visual IPC (`"Edit Graph"` / `VisionGraphProcessRunner`):** el editor nodal interactivo requiere ventana/GPU local. En `VisionBenchServer` headless, las acciones de proyecto deben funcionar sin depender de él (y si `"Edit Graph"` no aplica en headless, simplemente no se invoca durante carga ni acciones de proyecto).
- **Cambios en `VisionBench` (`EOCV-Sim`):** el soporte en `Common` (`WorkspaceActionField`), `VisionBenchDesktop` (`executeWorkspaceActionWithSwingUi`) y `VisionBenchServer` (`WorkspaceRoutes` + `WorkspaceActionModal.svelte`) ya está implementado en VisionBench.

---

## 3. Metodología

### 3.1 Contrato de VisionBench (`org.deltacv.eocvsim.plugin.api` — `WorkspaceActionModels.kt`)

`WorkspaceActionDescriptor` (y también `PipelineManagerApi.PipelineActionDescriptor`) soporta campos declarativos (`fields`), confirmación (`confirmMessage`, `destructive`) y callback tipado `onSubmit(projectFs, inputs: WorkspaceActionInputs)`:

```kotlin
data class WorkspaceActionOption(val value: String, val label: String = value)

sealed class WorkspaceActionField {
    // Variantes disponibles:
    // - Text(id, label, placeholder, defaultValue, required, minLength, maxLength, regex, validationMessage)
    // - TextArea(id, label, placeholder, defaultValue, rows, monospace, required, minLength, maxLength)
    // - Number(id, label, defaultValue, min, max, step, integerOnly, required)
    // - Select(id, label, options: List<WorkspaceActionOption>, defaultValue, required, optionsProvider)
    //   (también tiene constructor de conveniencia con options: List<String>)
    // - Checkbox(id, label, defaultValue, required)
    // - FileUpload(id, label, acceptExtensions, required)
}

class WorkspaceActionInputs(...) {
    inline fun <reified T> get(id: String): T?
    inline fun <reified T> require(id: String): T
    fun string(id: String, default: String = ""): String
    fun int(id: String, default: Int = 0): Int
    fun double(id: String, default: Double = 0.0): Double
    fun boolean(id: String, default: Boolean = false): Boolean
    fun file(id: String): WorkspaceActionUploadedFile?
}

data class WorkspaceActionResult(
    val success: Boolean = true,
    val message: String? = null,
    val refreshWorkspace: Boolean = true
)
```

**Flujo de ejecución en el host:**
- **Desktop (`VisionBenchDesktop`):** `ProjectHeaderBar`, `TopMenuBar` y `PipelineSelectorPanel` muestran `confirmMessage` si existe, construyen el diálogo Swing nativo (`JTextField`, `JTextArea`, `JSpinner`, `JComboBox`, `JCheckBox`, `JFileChooser`), validan con `field.validateValue(value)`, ejecutan `onSubmit` fuera del EDT (`Dispatchers.IO`) con cursor de espera y muestran `result.message` en un `JOptionPane`.
- **Server (`VisionBenchServer` + Web UI):** `GET /api/workspace` y `GET /api/pipelines` serializan `fields` y `confirmMessage`/`destructive`; la Web UI abre `WorkspaceActionModal.svelte`, valida y envía JSON o `multipart/form-data` a `POST /api/workspace/action` (o `/api/pipelines/action`), emite `workspaceUpdated` y muestra `result.message` en un toast.

---

### 3.2 Paso 1 — Refactorizar `VisionGraphProjectManager.kt` (lógica pura sin Swing)

Separar la lógica de dominio de los antiguos métodos `*Ask(frame: Component)`:

1. **Creación headless (`createNewProject`):**
   - Recibe `(projectFs: SandboxFileSystem, rawName: String)` (o usa `projectFs` activo).
   - Valida que el nombre no esté vacío, normaliza la extensión (`.paperproj` si no trae `.paperproj`/`.pvproj`), llama a `ensurePluginWorkspaceConfig()`, construye el grafo inicial vacío y lo escribe con `projectFs.writeText(..., createParents = true)`.
   - Llama a `refresh()` para registrar la clase placeholder en `PipelineManagerApi` (`PipelineSource.PLUGIN`), lo cual dispara `pipelineListRefresh` por WebSocket hacia la Web UI.
   - Retorna `Boolean` (o un resultado descriptivo si ya existe un archivo con ese nombre).

2. **Importación headless desde bytes (`importProjectBytes`):**
   - Recibe `(projectFs: SandboxFileSystem, originalFilename: String, bytes: ByteArray, targetNameOverride: String? = null)`.
   - Valida la extensión (`.paperproj` o `.pvproj`) y que `bytes` no esté vacío (idealmente valida que sea JSON/proyecto válido antes de escribir).
   - Resuelve el nombre destino bajo `graphsRelativeRoot`, verifica que no colisione, escribe con `projectFs.writeBytes(targetPath, bytes, createParents = true)` y llama a `refresh()`.
   - Retorna el nombre final importado (o lanza/retorna `null` si falló).

3. **Migración legacy (`migrateLegacySandboxProjects`):**
   - Ya opera sobre `pluginFileSystem` y `projectFs`; asegurarse de que no abra ningún `JOptionPane` internamente.

---

### 3.3 Paso 2 — Migrar `VisionGraphPlugin.registerWorkspaceExtensions()`

Reemplazar las 3 llamadas a `registerProjectAction` eliminando por completo `eocvSimApi.visualizerApi.frame`, `JOptionPane` y los helpers `*Ask(frame)`:

#### A. `visiongraph.new_graph`
```kotlin
eocvSimApi.workspaceApi.registerProjectAction(
    WorkspaceActionDescriptor(
        id = "visiongraph.new_graph",
        title = "New VisionGraph Pipeline...",
        description = "Create a new empty VisionGraph pipeline in the active project.",
        submitLabel = "Create",
        fields = listOf(
            WorkspaceActionField.Text(
                id = "name",
                label = "Pipeline Name",
                placeholder = "MainPipeline",
                required = true,
                minLength = 1,
                regex = Regex("^[A-Za-z_][A-Za-z0-9_]*$"),
                validationMessage = "Pipeline name must be a valid identifier (letters, digits, underscores)."
            )
        ),
        onSubmit = { projectFs, inputs ->
            val name = inputs.string("name")
            if (name.isBlank()) {
                return@WorkspaceActionDescriptor WorkspaceActionResult(false, "Pipeline name cannot be empty.")
            }
            val created = visionGraphProjectManager.createNewProject(projectFs, name)
            if (created) {
                WorkspaceActionResult(true, "Created pipeline '$name'.")
            } else {
                WorkspaceActionResult(false, "Could not create pipeline '$name' (already exists or invalid name).")
            }
        }
    )
)
```

#### B. `visiongraph.import_graph`
```kotlin
eocvSimApi.workspaceApi.registerProjectAction(
    WorkspaceActionDescriptor(
        id = "visiongraph.import_graph",
        title = "Import VisionGraph Pipeline...",
        description = "Import a .paperproj or .pvproj file into the active project.",
        submitLabel = "Import",
        fields = listOf(
            WorkspaceActionField.FileUpload(
                id = "file",
                label = "Graph File (.paperproj / .pvproj)",
                acceptExtensions = listOf("paperproj", "pvproj"),
                required = true
            ),
            WorkspaceActionField.Text(
                id = "name",
                label = "Target Name (optional)",
                placeholder = "Defaults to uploaded filename",
                required = false
            )
        ),
        onSubmit = { projectFs, inputs ->
            val uploaded = inputs.file("file")
                ?: return@WorkspaceActionDescriptor WorkspaceActionResult(false, "No file uploaded.")
            val targetOverride = inputs.string("name").ifEmpty { null }
            val importedName = visionGraphProjectManager.importProjectBytes(
                projectFs = projectFs,
                originalFilename = uploaded.filename,
                bytes = uploaded.bytes,
                targetNameOverride = targetOverride
            )
            if (importedName != null) {
                WorkspaceActionResult(true, "Imported '$importedName'.")
            } else {
                WorkspaceActionResult(false, "Failed to import '${uploaded.filename}'.")
            }
        }
    )
)
```

#### C. `visiongraph.migrate_legacy`
```kotlin
eocvSimApi.workspaceApi.registerProjectAction(
    WorkspaceActionDescriptor(
        id = "visiongraph.migrate_legacy",
        title = "Import Legacy Sandbox Graphs...",
        submitLabel = "Import",
        isEnabled = { visionGraphProjectManager.hasLegacySandboxProjects() },
        onSubmit = { _, _ ->
            val count = visionGraphProjectManager.migrateLegacySandboxProjects()
            WorkspaceActionResult(
                success = true,
                message = "Imported $count legacy VisionGraph pipeline(s) into ${eocvSimApi.workspaceApi.projectName}."
            )
        }
    )
)
```

---

### 3.4 Paso 3 — Auditoría de llamadas a `visualizerApi` y Swing

1. Buscar en `VisionBenchPlugin/src` todas las ocurrencias de `visualizerApi`, `JOptionPane`, `JFileChooser` y `SwingUtilities`:
   - Cualquier código ejecutado durante `onLoad()`, `onEnable()`, `onWorkspaceChangeHook` o `registerWorkspaceExtensions()` **no debe tocar `visualizerApi`**.
   - Para funcionalidades estrictamente visuales (ej. abrir el editor en Desktop), encapsular la obtención de `visualizerApi` dentro de `runCatching { eocvSimApi.visualizerApi }.getOrNull()` o únicamente dentro del callback de `"Edit Graph"` (que solo se dispara si el usuario lo ejecuta en Desktop).

---

## 4. Verificación

### 4.1 Compilación y análisis estático en `EasyVision`
1. Publicar/actualizar VisionBench localmente si aún no está en GitHub Packages:
   ```bash
   # En el repo VisionBench (EOCV-Sim):
   ./gradlew -PpublishVersion=2027.1.0-dev-1 publishToMavenLocal
   ```
2. Compilar el Fat JAR del plugin en `EasyVision`:
   ```bash
   ./gradlew :VisionBenchPlugin:shadowJar
   ```
   - Confirmar 0 errores de compilación.
   - Verificar con `grep` que `registerWorkspaceExtensions` y `VisionGraphProjectManager` ya no referencian `visualizerApi`, `JOptionPane` ni `JFileChooser`.

### 4.2 Pruebas en `VisionBenchServer` + Web UI (Headless)
1. Instalar el JAR generado (`VisionBenchPlugin/build/libs/VisionGraphPlugin-*-all.jar`) en la carpeta de plugins de VisionBench y arrancar `VisionBenchServer`.
2. Verificar que el servidor arranca **sin `UnsupportedOperationException`** en el log.
3. En la Web UI (`http://localhost:5800`):
   - **Test 1 (Inspección):** Verificar que `GET /api/workspace` devuelve `actions` con `fields` poblados para `visiongraph.new_graph` y `visiongraph.import_graph`.
   - **Test 2 (Crear pipeline):** Abrir `Pipelines -> + New ▾ -> VisionGraph -> New VisionGraph Pipeline...`. Confirmar que se abre el modal en Svelte con el campo `Pipeline Name`, crear `TestHeadlessGraph`, y verificar que:
     - `POST /api/workspace/action` responde `200 OK`.
     - Se crea el `.paperproj` en el proyecto activo.
     - `TestHeadlessGraph` aparece automáticamente en la lista `Pipelines` con badge `PLUGIN`.
   - **Test 3 (Importar pipeline):** Abrir `Pipelines -> + New ▾ -> VisionGraph -> Import VisionGraph Pipeline...`, subir un `.paperproj` existente y confirmar que se importa y aparece en `Pipelines`.

### 4.3 Pruebas de regresión en `VisionBenchDesktop` (Swing)
1. Arrancar `VisionBenchDesktop` con el mismo JAR del plugin.
2. Probar `Project -> VisionGraph -> New VisionGraph Pipeline...` (desde la barra superior y desde `ProjectHeaderBar`):
   - Confirmar que se abre el diálogo Swing generado automáticamente con el campo `Pipeline Name`, crea el grafo y muestra el mensaje de confirmación `WorkspaceActionResult.message`.
3. Probar `Project -> VisionGraph -> Import VisionGraph Pipeline...`:
   - Confirmar que el selector `Browse...` filtra por `.paperproj, .pvproj` e importa el archivo correctamente.
