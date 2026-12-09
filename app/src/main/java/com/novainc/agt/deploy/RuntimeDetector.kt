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
 * package.json, so their own markers win over Node. The check
 * order IS the precedence, stated once here so a clash has one
 * answer: deno, bun, node, go, php, python, ruby, rust, java.
 * A repo carrying markers for two ecosystems resolves as the
 * one checked first: a repo with both package.json and
 * pyproject.toml is a Node project to this detector, because
 * Node is checked before Python.
 *
 * Lockfiles and wrapper scripts refine commands inside an
 * ecosystem, each only where the file is really there: a
 * composer.lock makes the PHP install the locked form, a
 * Gemfile.lock becomes the Ruby evidence, a Cargo.lock adds
 * the locked flag to the Rust build, and a Java build runs
 * through the project's own wrapper (mvnw, gradlew) when the
 * wrapper script is present and the bare tool when it is not.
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
        // Go: a module builds to one binary by convention. A
        // workspace file (go.work) is Go evidence on its own,
        // but the module commands and the binary start rest on
        // go.mod: a workspace alone names the runtime and
        // derives nothing else, rather than guessing which of
        // its modules is the application.
        if (root.has("go.mod") || root.has("go.work")) {
            val hasModule = root.has("go.mod")
            return DetectedRuntime(
                runtime = "go",
                evidence = if (hasModule) "go.mod" else "go.work",
                installCommand = if (hasModule) "go mod download" else null,
                buildCommand = if (hasModule) "go build -o app ." else null,
                startCommand = if (hasModule) "./app" else null
            )
        }
        // PHP: Composer for dependencies; Laravel's artisan when present.
        // With a lock file the install is the locked form; without
        // one there is nothing to install from yet, and resolving
        // (and writing) the lock is what composer update names.
        if (root.has("composer.json")) {
            return DetectedRuntime(
                runtime = "php",
                evidence = "composer.json",
                installCommand = if (root.has("composer.lock")) {
                    "composer install"
                } else {
                    "composer update"
                },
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
        // A lock file is the stronger evidence when it is there;
        // the install is bundle install either way, since Bundler
        // resolves against the lock when one exists.
        if (root.has("Gemfile")) {
            return DetectedRuntime(
                runtime = "ruby",
                evidence = if (root.has("Gemfile.lock")) "Gemfile.lock" else "Gemfile",
                installCommand = "bundle install",
                buildCommand = null,
                startCommand = null
            )
        }
        // Rust: Cargo builds into target/release under the package name.
        // A lock file pins the build to the recorded versions.
        if (root.has("Cargo.toml")) {
            val name = CARGO_NAME.find(File(root, "Cargo.toml").readText())
                ?.groupValues?.get(1)
            return DetectedRuntime(
                runtime = "rust",
                evidence = "Cargo.toml",
                installCommand = null,
                buildCommand = if (root.has("Cargo.lock")) {
                    "cargo build --release --locked"
                } else {
                    "cargo build --release"
                },
                startCommand = name?.let { "./target/release/$it" }
            )
        }
        // Java: Maven or Gradle builds; the run target is project specific.
        // The build runs through the project's own wrapper script
        // when the wrapper is really in the tree, and through the
        // bare tool when it is not: naming ./gradlew for a project
        // that carries no wrapper would offer a command that
        // cannot run.
        root.firstOf("pom.xml", "build.gradle", "build.gradle.kts")?.let { marker ->
            return DetectedRuntime(
                runtime = "java",
                evidence = marker,
                installCommand = null,
                buildCommand = when {
                    marker == "pom.xml" ->
                        if (root.has("mvnw")) "./mvnw package" else "mvn package"
                    root.has("gradlew") -> "./gradlew build"
                    else -> "gradle build"
                },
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
