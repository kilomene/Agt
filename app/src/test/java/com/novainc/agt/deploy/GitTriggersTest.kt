package com.novainc.agt.deploy

import com.novainc.agt.core.Deployment
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deploy triggers (deploy platform, items 2, 3, 4 and 7): GitLab
 * sources parse and fetch the GitLab way, the auto deploy
 * watcher redeploys only on a moved head and only when a
 * deployment's own interval says it is due, hook tokens verify
 * scoped to their one deployment and die on regeneration, and
 * every landed trigger is recorded on the deployment row.
 */
class GitTriggersTest {

    private fun gitDeployment(
        id: String = "d1",
        source: String = "https://github.com/owner/repo",
        autoDeploy: Boolean? = true,
        gitHead: String? = "aaa111",
        lastGitCheckAt: Long? = 0L,
        gitPollSeconds: Int? = 900,
        deletedAt: Long? = null,
        hookTokenHash: String? = null
    ) = Deployment(
        id = id, name = "app-$id", kind = "git", source = source,
        command = "run", workdir = "/root/deployments/$id",
        autoDeploy = autoDeploy, gitHead = gitHead,
        lastGitCheckAt = lastGitCheckAt, gitPollSeconds = gitPollSeconds,
        deletedAt = deletedAt, hookTokenHash = hookTokenHash
    )

    // ---- GitLab sources -------------------------------------------

    @Test fun gitLabPlainUrlParses() {
        val ref = GitRemote.parse("https://gitlab.com/group/project")
        assertEquals("gitlab.com", ref?.host)
        assertEquals(false, ref?.isGitHub)
        assertEquals("group/project", ref?.projectPath)
        assertEquals("main", ref?.branch)
    }

    @Test fun gitLabSubgroupsAndBranchFormParse() {
        val sub = GitRemote.parse("https://gitlab.com/group/sub/deep/repo.git")
        assertEquals("group/sub/deep/repo", sub?.projectPath)
        val branched = GitRemote.parse("https://gitlab.com/group/repo/-/tree/dev")
        assertEquals("group/repo", branched?.projectPath)
        assertEquals("dev", branched?.branch)
    }

    @Test fun gitLabArchiveUrlIsTheProjectArchivePath() {
        val ref = GitRemote.parse("https://gitlab.com/group/sub/repo/-/tree/dev")!!
        assertEquals(
            "https://gitlab.com/group/sub/repo/-/archive/dev/repo-dev.tar.gz",
            ref.archiveUrl()
        )
        // The engine's own URL gate accepts GitLab now, with the
        // same string the ref builds.
        assertEquals(
            ref.archiveUrl(),
            DeploymentEngine.gitTarballUrl("https://gitlab.com/group/sub/repo/-/tree/dev")
        )
    }

    @Test fun gitLabHeadApiUrlEncodesTheProjectPath() {
        val ref = GitRemote.parse("https://gitlab.com/group/sub/repo")!!
        assertEquals(
            "https://gitlab.com/api/v4/projects/group%2Fsub%2Frepo/repository/branches/main",
            ref.headApiUrl()
        )
    }

    @Test fun gitHubParsingIsUnchanged() {
        val ref = GitRemote.parse("https://github.com/kilomene/Agt/tree/dev")!!
        assertTrue(ref.isGitHub)
        assertEquals("kilomene/Agt", ref.projectPath)
        assertEquals("dev", ref.branch)
        assertEquals(
            "https://codeload.github.com/kilomene/Agt/tar.gz/refs/heads/dev",
            ref.archiveUrl()
        )
        assertEquals(
            "https://api.github.com/repos/kilomene/Agt/commits/dev",
            ref.headApiUrl()
        )
    }

    @Test fun unsupportedHostsAreRefused() {
        assertNull(GitRemote.parse("https://bitbucket.org/owner/repo"))
        assertNull(GitRemote.parse("owner/repo"))
        assertNull(GitRemote.parse("https://github.com/onlyowner"))
    }

    @Test fun headShaParsesPerHostAndRefusesErrorBodies() {
        assertEquals(
            "abc123",
            GitRemote.parseHeadSha(true, """{"sha":"abc123","commit":{}}""")
        )
        assertEquals(
            "def456",
            GitRemote.parseHeadSha(
                false, """{"name":"main","commit":{"id":"def456"}}"""
            )
        )
        assertNull(GitRemote.parseHeadSha(true, """{"message":"Not Found"}"""))
        assertNull(GitRemote.parseHeadSha(false, """{"message":"404 Not found"}"""))
        assertNull(GitRemote.parseHeadSha(true, "not json"))
    }

    // ---- Hook tokens ----------------------------------------------

    @Test fun rightTokenVerifiesAndWrongTokenIsRefused() {
        val token = HookTokens.generate()
        val hash = HookTokens.hash(token)
        assertTrue(HookTokens.verify(token, hash))
        assertFalse(HookTokens.verify("some-other-token", hash))
        assertFalse(HookTokens.verify("", hash))
        assertFalse(HookTokens.verify(null, hash))
    }

    @Test fun unarmedHookRefusesEverything() {
        val token = HookTokens.generate()
        assertFalse(HookTokens.verify(token, ""))
        assertFalse(HookTokens.verify(token, null))
    }

    @Test fun regenerationRevokesTheOldToken() {
        val first = HookTokens.generate()
        val second = HookTokens.generate()
        assertNotEquals(first, second)
        // The record now carries the second token's hash: the
        // first token is revoked by that act alone.
        val storedHash = HookTokens.hash(second)
        assertFalse(HookTokens.verify(first, storedHash))
        assertTrue(HookTokens.verify(second, storedHash))
    }

    @Test fun tokenForOneDeploymentIsRefusedOnAnother() {
        val tokenA = HookTokens.generate()
        val tokenB = HookTokens.generate()
        val a = gitDeployment(id = "da", hookTokenHash = HookTokens.hash(tokenA))
        val b = gitDeployment(id = "db", hookTokenHash = HookTokens.hash(tokenB))
        assertTrue(
            HookTokens.verify(tokenA, DeploymentEngine.storedHookTokenHash(a))
        )
        assertFalse(
            HookTokens.verify(tokenA, DeploymentEngine.storedHookTokenHash(b))
        )
    }

    @Test fun storedHashIsNotTheToken() {
        val token = HookTokens.generate()
        val hash = HookTokens.hash(token)
        assertNotEquals(token, hash)
        assertEquals(64, hash.length)
        // The hash itself presented as a token does not verify:
        // possession of the stored form gains nothing.
        assertFalse(HookTokens.verify(hash, hash))
    }

    // ---- Trigger recording -----------------------------------------

    @Test fun recordTriggerStampsSourceTimeAndHead() {
        val d = gitDeployment(gitHead = "aaa111")
        val stamped = DeployTriggers.recordTrigger(
            d, DeployTriggers.SOURCE_GITHUB_WEBHOOK, 5000L, "bbb222"
        )
        assertEquals("github-webhook", DeploymentEngine.storedLastTriggerSource(stamped))
        assertEquals(5000L, DeploymentEngine.storedLastTriggerAt(stamped))
        assertEquals("bbb222", DeploymentEngine.storedGitHead(stamped))
        // A trigger carrying no head leaves the recorded head be.
        val noHead = DeployTriggers.recordTrigger(
            d, DeployTriggers.SOURCE_DEPLOY_HOOK, 6000L
        )
        assertEquals("aaa111", DeploymentEngine.storedGitHead(noHead))
        assertEquals("deploy-hook", DeploymentEngine.storedLastTriggerSource(noHead))
    }

    @Test fun hookSourceNameMatchesProviderToHost() {
        val gh = gitDeployment(source = "https://github.com/owner/repo")
        val gl = gitDeployment(source = "https://gitlab.com/group/repo")
        assertEquals(
            "github-webhook", DeployTriggers.hookSourceName(gh, "github")
        )
        assertEquals(
            "gitlab-webhook", DeployTriggers.hookSourceName(gl, "gitlab")
        )
        // A label that does not match the deployment's own host
        // is never recorded as that provider's webhook.
        assertEquals(
            "deploy-hook", DeployTriggers.hookSourceName(gh, "gitlab")
        )
        assertEquals(
            "deploy-hook", DeployTriggers.hookSourceName(gl, "github")
        )
        assertEquals("deploy-hook", DeployTriggers.hookSourceName(gh, null))
        assertEquals("deploy-hook", DeployTriggers.hookSourceName(gh, "jenkins"))
    }

    // ---- The watcher ------------------------------------------------

    /** An in-memory store plus spies, wired as the runtime wires
     * the real ones. */
    private class Harness(
        deployments: List<Deployment>,
        var head: String?,
        var redeployFails: Boolean = false
    ) {
        var rows: List<Deployment> = deployments
        var fetches = 0
        val redeploys = mutableListOf<Pair<String, String>>()
        val watcher = GitAutoDeployWatcher(
            loadDeployments = { rows },
            saveDeployments = { rows = it },
            fetchHead = { fetches++; head },
            redeploy = { d, source ->
                if (redeployFails) throw IllegalStateException("boom")
                redeploys += d.id to source
            }
        )
        fun row(id: String): Deployment = rows.first { it.id == id }
    }

    @Test fun watcherRedeploysOnlyWhenTheHeadMoved() = runBlocking {
        val h = Harness(listOf(gitDeployment()), head = "bbb222")
        val done = h.watcher.checkOnce(now = 1_000_000L)
        assertEquals(listOf("d1"), done)
        assertEquals(listOf("d1" to "git-auto-deploy"), h.redeploys)
        val row = h.row("d1")
        assertEquals("bbb222", DeploymentEngine.storedGitHead(row))
        assertEquals("git-auto-deploy", DeploymentEngine.storedLastTriggerSource(row))
        assertEquals(1_000_000L, DeploymentEngine.storedLastTriggerAt(row))
        assertEquals(1_000_000L, DeploymentEngine.storedLastGitCheckAt(row))
    }

    @Test fun watcherLeavesAnUnmovedHeadAlone() = runBlocking {
        val h = Harness(listOf(gitDeployment()), head = "aaa111")
        val done = h.watcher.checkOnce(now = 1_000_000L)
        assertTrue(done.isEmpty())
        assertTrue(h.redeploys.isEmpty())
        // The check itself is still recorded, so the next one is
        // a full interval away.
        assertEquals(1_000_000L, DeploymentEngine.storedLastGitCheckAt(h.row("d1")))
        assertEquals("", DeploymentEngine.storedLastTriggerSource(h.row("d1")))
    }

    @Test fun firstSightingSetsTheBaselineOnly() = runBlocking {
        val h = Harness(
            listOf(gitDeployment(gitHead = null)), head = "ccc333"
        )
        val done = h.watcher.checkOnce(now = 2_000_000L)
        assertTrue(done.isEmpty())
        assertTrue(h.redeploys.isEmpty())
        assertEquals("ccc333", DeploymentEngine.storedGitHead(h.row("d1")))
    }

    @Test fun failedFetchRecordsTheCheckAndNothingElse() = runBlocking {
        val h = Harness(listOf(gitDeployment()), head = null)
        val done = h.watcher.checkOnce(now = 3_000_000L)
        assertTrue(done.isEmpty())
        assertTrue(h.redeploys.isEmpty())
        val row = h.row("d1")
        assertEquals(3_000_000L, DeploymentEngine.storedLastGitCheckAt(row))
        assertEquals("aaa111", DeploymentEngine.storedGitHead(row))
    }

    @Test fun failedRedeployKeepsTheOldHeadForTheNextInterval() = runBlocking {
        val h = Harness(
            listOf(gitDeployment()), head = "bbb222", redeployFails = true
        )
        val done = h.watcher.checkOnce(now = 4_000_000L)
        assertTrue(done.isEmpty())
        val row = h.row("d1")
        assertEquals("aaa111", DeploymentEngine.storedGitHead(row))
        assertEquals("", DeploymentEngine.storedLastTriggerSource(row))
        assertEquals(4_000_000L, DeploymentEngine.storedLastGitCheckAt(row))
    }

    @Test fun watcherRespectsEachDeploymentsOwnInterval() = runBlocking {
        // Checked 60 seconds ago on a 900 second interval: not
        // due, and the remote is never even asked.
        val recent = gitDeployment(lastGitCheckAt = 940_000L)
        val h = Harness(listOf(recent), head = "bbb222")
        val done = h.watcher.checkOnce(now = 1_000_000L)
        assertTrue(done.isEmpty())
        assertEquals(0, h.fetches)
        // The same row a full interval later is due.
        val doneLater = h.watcher.checkOnce(now = 1_900_000L)
        assertEquals(listOf("d1"), doneLater)
        assertEquals(1, h.fetches)
    }

    @Test fun pollIntervalIsFlooredSoARowCannotHammer() = runBlocking {
        // A row asking for a 10 second interval is clamped to
        // the 300 second floor: 60 seconds after its last check
        // it is still not due.
        val greedy = gitDeployment(gitPollSeconds = 10, lastGitCheckAt = 940_000L)
        assertEquals(
            DeploymentEngine.MIN_GIT_POLL_SECONDS,
            DeploymentEngine.storedGitPollSeconds(greedy)
        )
        val h = Harness(listOf(greedy), head = "bbb222")
        assertTrue(h.watcher.checkOnce(now = 1_000_000L).isEmpty())
        assertEquals(0, h.fetches)
    }

    @Test fun watcherSkipsOptedOutTemplateAndDeletedRows() = runBlocking {
        val optedOut = gitDeployment(id = "d2", autoDeploy = false)
        val deleted = gitDeployment(id = "d3", deletedAt = 123L)
        val template = Deployment(
            id = "d4", name = "t", kind = "static", source = "template:static",
            command = "run", workdir = "/root/deployments/d4",
            autoDeploy = true, gitHead = "aaa111", lastGitCheckAt = 0L
        )
        val h = Harness(listOf(optedOut, deleted, template), head = "bbb222")
        assertTrue(h.watcher.checkOnce(now = 1_000_000L).isEmpty())
        assertEquals(0, h.fetches)
        assertTrue(h.redeploys.isEmpty())
    }

    @Test fun headMovedNeedsARecordedHeadAndADifferentUpstream() {
        assertTrue(GitAutoDeployWatcher.headMoved("aaa", "bbb"))
        assertFalse(GitAutoDeployWatcher.headMoved("aaa", "aaa"))
        assertFalse(GitAutoDeployWatcher.headMoved("", "bbb"))
        assertFalse(GitAutoDeployWatcher.headMoved("aaa", null))
        assertFalse(GitAutoDeployWatcher.headMoved("aaa", ""))
    }

    @Test fun storedBranchFallsBackToTheUrlThenTheDefault() {
        val fromUrl = gitDeployment(source = "https://github.com/o/r/tree/dev")
        assertEquals("dev", DeploymentEngine.storedGitBranch(fromUrl))
        val plain = gitDeployment(source = "https://gitlab.com/g/r")
        assertEquals("main", DeploymentEngine.storedGitBranch(plain))
        val stored = gitDeployment(
            source = "https://github.com/o/r/tree/dev"
        ).copy(gitBranch = "release")
        assertEquals("release", DeploymentEngine.storedGitBranch(stored))
    }
}
