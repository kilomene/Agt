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
