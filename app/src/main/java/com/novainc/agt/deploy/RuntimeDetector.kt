package com.novainc.agt.deploy

import java.io.File

/**
 * Automatic runtime detection (deploy platform, item 1): given a
 * project directory, decide what kind of application it is from
 * the marker files its ecosystem leaves behind, and derive the
 * conventional commands the build phase will offer for it: the
 * dependency install step, the build step where the runtime has
 * one by convention, and the start command where one can be
 * derived honestly.
 *
 * Pure logic over the file tree (java.io only, no Android), so
 * the whole table is unit tested on the JVM. Detection is
 * conservative: a command is returned only when the marker files
 * actually support it. An unknown project, or a known runtime
 * whose start cannot be derived, returns nulls for the missing
 * pieces and lets the deploy flow ask, never guesses.
 *
 * Order matters: specific ecosystems are checked before the
 * general ones they build on. Deno and Bun both live beside a
 * package.json, so their own markers win over Node.
 */
data class DetectedRuntime(
    /** node, bun, deno, python, go, php, ruby, rust, java or unknown. */
    val runtime: String,
    /** The marker file that decided the runtime, empty for unknown. */
    val evidence: String,
    /** Dependency install step for the build phase, or null. */
    val installCommand: String?,
    /** Build step where the runtime has one by convention, or null. */
    val buildCommand: String?,
    /** Conventional start command, or null when none can be derived. */
    val startCommand: String?
)

object RuntimeDetector {

    private val START_SCRIPT = Regex(""""start"\s*:\s*"([^"]+)"""")
    private val MAIN_FIELD = Regex(""""main"\s*:\s*"([^"]+)"""")
    private val CARGO_NAME = Regex("""(?m)^\[package\]\s*\n\s*name\s*=\s*"([^"]+)"""")

    private fun File.has(name: String) = File(this, name).exists()

    private fun File.firstOf(vararg names: String): String? =
        names.firstOrNull { has(it) }

    fun detect(root: File): DetectedRuntime {
        // Deno: its own config or lockfile, ahead of package.json.
        root.firstOf("deno.json", "deno.jsonc", "deno.lock")?.let { marker ->
            val entry = root.firstOf("main.ts", "mod.ts", "server.ts", "main.js")
            return DetectedRuntime(
                runtime = "deno",
                evidence = marker,
                installCommand = null,
                buildCommand = null,
                startCommand = entry?.let { "deno run --allow-net $it" }
            )
        }
        // Bun: its lockfile, ahead of plain Node.
        root.firstOf("bun.lockb", "bun.lock")?.let { marker ->
            val pkg = readPackageJson(root)
            return DetectedRuntime(
                runtime = "bun",
                evidence = marker,
                installCommand = "bun install",
                buildCommand = null,
                startCommand = when {
                    pkg.startScript != null -> "bun run start"
                    else -> root.firstOf("index.ts", "index.js", "server.ts", "server.js")
                        ?.let { "bun $it" }
                }
            )
        }
        // Node: package.json, with the lockfile choosing the manager.
        if (root.has("package.json")) {
            val pkg = readPackageJson(root)
            val install = when {
                root.has("pnpm-lock.yaml") -> "pnpm install"
                root.has("yarn.lock") -> "yarn install"
                else -> "npm install"
            }
            return DetectedRuntime(
                runtime = "node",
                evidence = "package.json",
                installCommand = install,
                buildCommand = null,
                startCommand = when {
                    pkg.startScript != null -> "npm start"
                    pkg.mainField != null -> "node ${pkg.mainField}"
                    else -> root.firstOf("server.js", "index.js", "app.js")
                        ?.let { "node $it" }
                }
            )
        }
        // Go: a module builds to one binary by convention.
        if (root.has("go.mod")) {
            return DetectedRuntime(
                runtime = "go",
                evidence = "go.mod",
                installCommand = "go mod download",
                buildCommand = "go build -o app .",
                startCommand = "./app"
            )
        }
        // PHP: Composer for dependencies; Laravel's artisan when present.
        if (root.has("composer.json")) {
            return DetectedRuntime(
                runtime = "php",
                evidence = "composer.json",
                installCommand = "composer install",
                buildCommand = null,
                startCommand = when {
                    root.has("artisan") ->
                        "php artisan serve --host=0.0.0.0 --port=\${PORT:-8080}"
                    root.has("public/index.php") ->
                        "php -S 0.0.0.0:\${PORT:-8080} -t public"
                    else -> null
                }
            )
        }
        // Python: the dependency file picks the installer.
        val pyMarker = root.firstOf("requirements.txt", "pyproject.toml", "Pipfile", "setup.py")
        if (pyMarker != null) {
            return DetectedRuntime(
                runtime = "python",
                evidence = pyMarker,
                installCommand = when (pyMarker) {
                    "requirements.txt" -> "pip install -r requirements.txt"
                    "Pipfile" -> "pipenv install"
                    else -> "pip install ."
                },
                buildCommand = null,
                startCommand = when {
                    root.has("manage.py") ->
                        "python manage.py runserver 0.0.0.0:\${PORT:-8080}"
                    root.has("main.py") -> "python main.py"
                    root.has("app.py") -> "python app.py"
                    else -> null
                }
            )
        }
        // Ruby: Bundler; the start varies too much to derive honestly.
        if (root.has("Gemfile")) {
            return DetectedRuntime(
                runtime = "ruby",
                evidence = "Gemfile",
                installCommand = "bundle install",
                buildCommand = null,
                startCommand = null
            )
        }
        // Rust: Cargo builds into target/release under the package name.
        if (root.has("Cargo.toml")) {
            val name = CARGO_NAME.find(File(root, "Cargo.toml").readText())
                ?.groupValues?.get(1)
            return DetectedRuntime(
                runtime = "rust",
                evidence = "Cargo.toml",
                installCommand = null,
                buildCommand = "cargo build --release",
                startCommand = name?.let { "./target/release/$it" }
            )
        }
        // Java: Maven or Gradle builds; the run target is project specific.
        root.firstOf("pom.xml", "build.gradle", "build.gradle.kts")?.let { marker ->
            return DetectedRuntime(
                runtime = "java",
                evidence = marker,
                installCommand = null,
                buildCommand = if (marker == "pom.xml") "mvn package"
                    else "./gradlew build",
                startCommand = null
            )
        }
        return DetectedRuntime("unknown", "", null, null, null)
    }

    private data class PackageJson(val startScript: String?, val mainField: String?)

    /** The two package.json fields detection needs, read with plain
     * patterns so this unit stays free of any JSON dependency. */
    private fun readPackageJson(root: File): PackageJson {
        val f = File(root, "package.json")
        if (!f.exists()) return PackageJson(null, null)
        val text = f.readText()
        return PackageJson(
            startScript = START_SCRIPT.find(text)?.groupValues?.get(1),
            mainField = MAIN_FIELD.find(text)?.groupValues?.get(1)
        )
    }
}
