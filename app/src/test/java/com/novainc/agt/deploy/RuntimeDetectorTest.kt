package com.novainc.agt.deploy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Runtime detection (deploy platform, item 1): each ecosystem's
 * marker files decide the runtime, the lockfile chooses the
 * package manager, Deno and Bun win over the package.json they
 * live beside, and anything unrecognised stays honestly unknown
 * with no guessed commands.
 */
class RuntimeDetectorTest {

    @get:Rule val tmp = TemporaryFolder()

    private fun project(vararg files: Pair<String, String>): File {
        val root = tmp.newFolder()
        for ((name, content) in files) {
            val f = File(root, name)
            f.parentFile?.mkdirs()
            f.writeText(content)
        }
        return root
    }

    @Test fun nodeWithStartScript() {
        val root = project("package.json" to """{"scripts":{"start":"node server.js"}}""")
        val d = RuntimeDetector.detect(root)
        assertEquals("node", d.runtime)
        assertEquals("package.json", d.evidence)
        assertEquals("npm install", d.installCommand)
        assertEquals("npm start", d.startCommand)
    }

    @Test fun nodeLockfilesChooseTheManager() {
        val pnpm = project(
            "package.json" to "{}",
            "pnpm-lock.yaml" to "lockfileVersion: 9"
        )
        assertEquals("pnpm install", RuntimeDetector.detect(pnpm).installCommand)
        val yarn = project(
            "package.json" to "{}",
            "yarn.lock" to "# yarn"
        )
        assertEquals("yarn install", RuntimeDetector.detect(yarn).installCommand)
    }

    @Test fun nodeFallsBackToEntryFile() {
        val root = project("package.json" to "{}", "server.js" to "// app")
        assertEquals("node server.js", RuntimeDetector.detect(root).startCommand)
    }

    @Test fun bunWinsOverNode() {
        val root = project(
            "package.json" to """{"scripts":{"start":"bun index.ts"}}""",
            "bun.lockb" to "binary"
        )
        val d = RuntimeDetector.detect(root)
        assertEquals("bun", d.runtime)
        assertEquals("bun.lockb", d.evidence)
        assertEquals("bun install", d.installCommand)
        assertEquals("bun run start", d.startCommand)
    }

    @Test fun denoWinsOverNode() {
        val root = project(
            "deno.json" to "{}",
            "package.json" to "{}",
            "main.ts" to "// deno"
        )
        val d = RuntimeDetector.detect(root)
        assertEquals("deno", d.runtime)
        assertEquals("deno run --allow-net main.ts", d.startCommand)
    }

    @Test fun goModule() {
        val root = project("go.mod" to "module example.com/app")
        val d = RuntimeDetector.detect(root)
        assertEquals("go", d.runtime)
        assertEquals("go mod download", d.installCommand)
        assertEquals("go build -o app .", d.buildCommand)
        assertEquals("./app", d.startCommand)
    }

    @Test fun phpLaravelAndPlain() {
        val laravel = project(
            "composer.json" to "{}",
            "artisan" to "#!/usr/bin/env php"
        )
        assertEquals(
            "php artisan serve --host=0.0.0.0 --port=\${PORT:-8080}",
            RuntimeDetector.detect(laravel).startCommand
        )
        val plain = project(
            "composer.json" to "{}",
            "public/index.php" to "<?php"
        )
        assertEquals(
            "php -S 0.0.0.0:\${PORT:-8080} -t public",
            RuntimeDetector.detect(plain).startCommand
        )
    }

    @Test fun pythonVariants() {
        val req = project(
            "requirements.txt" to "flask",
            "app.py" to "# app"
        )
        val d = RuntimeDetector.detect(req)
        assertEquals("python", d.runtime)
        assertEquals("pip install -r requirements.txt", d.installCommand)
        assertEquals("python app.py", d.startCommand)
        val django = project(
            "requirements.txt" to "django",
            "manage.py" to "# manage"
        )
        assertEquals(
            "python manage.py runserver 0.0.0.0:\${PORT:-8080}",
            RuntimeDetector.detect(django).startCommand
        )
    }

    @Test fun pythonEntryPointsBeyondRequirements() {
        val pyproject = project(
            "pyproject.toml" to "[project]\nname = \"app\"",
            "main.py" to "# main"
        )
        val pd = RuntimeDetector.detect(pyproject)
        assertEquals("python", pd.runtime)
        assertEquals("pyproject.toml", pd.evidence)
        assertEquals("pip install .", pd.installCommand)
        assertEquals("python main.py", pd.startCommand)

        val pipfile = project("Pipfile" to "[[source]]")
        val fd = RuntimeDetector.detect(pipfile)
        assertEquals("python", fd.runtime)
        assertEquals("Pipfile", fd.evidence)
        assertEquals("pipenv install", fd.installCommand)
        assertNull(fd.startCommand)

        val setup = project(
            "setup.py" to "from setuptools import setup",
            "app.py" to "# app"
        )
        val sd = RuntimeDetector.detect(setup)
        assertEquals("python", sd.runtime)
        assertEquals("setup.py", sd.evidence)
        assertEquals("pip install .", sd.installCommand)
        assertEquals("python app.py", sd.startCommand)
    }

    @Test fun nodeWinsOverPythonWhenBothMarkersExist() {
        // The documented precedence: Node is checked before
        // Python, so a repo carrying both markers resolves as
        // Node.
        val root = project(
            "package.json" to "{}",
            "pyproject.toml" to "[project]\nname = \"app\""
        )
        val d = RuntimeDetector.detect(root)
        assertEquals("node", d.runtime)
        assertEquals("package.json", d.evidence)
        assertEquals("npm install", d.installCommand)
    }

    @Test fun goWorkspaceBesideModuleKeepsModuleCommands() {
        val root = project(
            "go.work" to "go 1.22\n\nuse .",
            "go.mod" to "module example.com/app"
        )
        val d = RuntimeDetector.detect(root)
        assertEquals("go", d.runtime)
        assertEquals("go.mod", d.evidence)
        assertEquals("go mod download", d.installCommand)
        assertEquals("go build -o app .", d.buildCommand)
        assertEquals("./app", d.startCommand)
    }

    @Test fun goWorkspaceAloneNamesGoAndDerivesNothing() {
        // A workspace with no root module: the runtime is
        // honestly Go, but which module is the application is
        // not written anywhere, so no command is derived.
        val root = project("go.work" to "go 1.22\n\nuse ./api")
        val d = RuntimeDetector.detect(root)
        assertEquals("go", d.runtime)
        assertEquals("go.work", d.evidence)
        assertNull(d.installCommand)
        assertNull(d.buildCommand)
        assertNull(d.startCommand)
    }

    @Test fun phpComposerLockChoosesTheInstallForm() {
        val locked = project(
            "composer.json" to "{}",
            "composer.lock" to "{}"
        )
        assertEquals(
            "composer install",
            RuntimeDetector.detect(locked).installCommand
        )
        val unlocked = project("composer.json" to "{}")
        assertEquals(
            "composer update",
            RuntimeDetector.detect(unlocked).installCommand
        )
    }

    @Test fun rubyLockfileIsTheEvidence() {
        val locked = project(
            "Gemfile" to "source 'https://rubygems.org'",
            "Gemfile.lock" to "GEM"
        )
        val d = RuntimeDetector.detect(locked)
        assertEquals("ruby", d.runtime)
        assertEquals("Gemfile.lock", d.evidence)
        assertEquals("bundle install", d.installCommand)
        val plain = project("Gemfile" to "source 'https://rubygems.org'")
        assertEquals("Gemfile", RuntimeDetector.detect(plain).evidence)
    }

    @Test fun rustLockfileLocksTheBuild() {
        val locked = project(
            "Cargo.toml" to "[package]\nname = \"myserver\"\nversion = \"0.1.0\"",
            "Cargo.lock" to "# lock"
        )
        val d = RuntimeDetector.detect(locked)
        assertEquals("rust", d.runtime)
        assertEquals("cargo build --release --locked", d.buildCommand)
        assertEquals("./target/release/myserver", d.startCommand)
    }

    @Test fun javaWrappersAreChosenWhenPresent() {
        val mavenWrapper = project(
            "pom.xml" to "<project/>",
            "mvnw" to "#!/bin/sh"
        )
        assertEquals(
            "./mvnw package",
            RuntimeDetector.detect(mavenWrapper).buildCommand
        )
        val gradleWrapper = project(
            "build.gradle" to "// build",
            "gradlew" to "#!/bin/sh"
        )
        assertEquals(
            "./gradlew build",
            RuntimeDetector.detect(gradleWrapper).buildCommand
        )
        val gradleKtsWrapper = project(
            "build.gradle.kts" to "// build",
            "gradlew" to "#!/bin/sh"
        )
        assertEquals(
            "./gradlew build",
            RuntimeDetector.detect(gradleKtsWrapper).buildCommand
        )
        // No wrapper in the tree: the bare tool is the honest
        // command, never a wrapper script that is not there.
        val gradleBare = project("build.gradle" to "// build")
        assertEquals(
            "gradle build",
            RuntimeDetector.detect(gradleBare).buildCommand
        )
    }

    @Test fun rustUsesPackageName() {
        val root = project(
            "Cargo.toml" to "[package]\nname = \"myserver\"\nversion = \"0.1.0\""
        )
        val d = RuntimeDetector.detect(root)
        assertEquals("rust", d.runtime)
        assertEquals("cargo build --release", d.buildCommand)
        assertEquals("./target/release/myserver", d.startCommand)
    }

    @Test fun rubyAndJavaAreKnownButDoNotGuessStart() {
        val ruby = project("Gemfile" to "source 'https://rubygems.org'")
        val rd = RuntimeDetector.detect(ruby)
        assertEquals("ruby", rd.runtime)
        assertEquals("bundle install", rd.installCommand)
        assertNull(rd.startCommand)
        val java = project("pom.xml" to "<project/>")
        val jd = RuntimeDetector.detect(java)
        assertEquals("java", jd.runtime)
        assertEquals("mvn package", jd.buildCommand)
        assertNull(jd.startCommand)
    }

    @Test fun emptyProjectIsUnknown() {
        val d = RuntimeDetector.detect(project())
        assertEquals("unknown", d.runtime)
        assertEquals("", d.evidence)
        assertNull(d.installCommand)
        assertNull(d.buildCommand)
        assertNull(d.startCommand)
    }
}
