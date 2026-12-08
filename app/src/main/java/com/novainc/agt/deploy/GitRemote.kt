package com.novainc.agt.deploy

import com.google.gson.JsonParser
import java.net.URLEncoder

/**
 * One parsed git remote: the host it lives on, the project path
 * under that host (owner/repo on GitHub, group/subgroup/repo on
 * GitLab), and the branch the deployment tracks. Parsing is pure
 * string work so the trigger engine and its tests share exactly
 * the shapes the deploy path accepts.
 *
 * Supported hosts: github.com, and GitLab instances (gitlab.com
 * or any host whose name contains "gitlab"). A self hosted GitLab
 * under a name without "gitlab" in it is not recognised, and the
 * parse refuses it rather than guessing at its API shape.
 */
data class GitRepoRef(
    val host: String,
    val isGitHub: Boolean,
    val projectPath: String,
    val branch: String
) {
    /** The archive download URL for the tracked branch: GitHub
     * codeload, or the GitLab project archive path. Both hand
     * back a tar.gz whose single top directory the extractor
     * strips, the same shape createFromGit has always consumed. */
    fun archiveUrl(): String =
        if (isGitHub) {
            "https://codeload.github.com/$projectPath/tar.gz/refs/heads/$branch"
        } else {
            val repo = projectPath.substringAfterLast("/")
            "https://$host/$projectPath/-/archive/$branch/$repo-$branch.tar.gz"
        }

    /** The API URL that answers with the tracked branch's head
     * commit: the GitHub commits endpoint, or the GitLab branch
     * endpoint. Both answer unauthenticated for public projects,
     * which is all the watcher ever polls. */
    fun headApiUrl(): String =
        if (isGitHub) {
            "https://api.github.com/repos/$projectPath/commits/$branch"
        } else {
            val project = URLEncoder.encode(projectPath, "UTF-8")
            val ref = URLEncoder.encode(branch, "UTF-8")
            "https://$host/api/v4/projects/$project/repository/branches/$ref"
        }
}

object GitRemote {

    const val DEFAULT_BRANCH = "main"

    /**
     * Parse a repo URL into its ref, or null when the URL is not
     * a repo on a supported host. Accepts the plain repo URL,
     * a trailing .git, and the branch forms the two hosts use:
     * github.com/owner/repo/tree/branch and
     * gitlab.example/group/repo/-/tree/branch. A branch is one
     * path segment, the same limit the GitHub form has always
     * had: a branch with a slash in its name cannot be named in
     * a URL here and the repo's default branch is tracked.
     */
    fun parse(url: String): GitRepoRef? {
        val cleaned = url.trim().removeSuffix("/").removeSuffix(".git")
        val noScheme = cleaned.removePrefix("https://").removePrefix("http://")
        if (noScheme == cleaned && !cleaned.contains("://")) {
            // No scheme at all: not a URL this engine fetches.
            return null
        }
        if (cleaned.contains("://") && noScheme == cleaned) return null
        val segments = noScheme.split("/").filter { it.isNotEmpty() }
        if (segments.size < 3) return null
        val host = segments[0]
        val rest = segments.drop(1)
        return when {
            host == "github.com" -> {
                if (rest.size < 2) return null
                val branch = if (rest.size >= 4 && rest[2] == "tree") {
                    rest[3]
                } else {
                    DEFAULT_BRANCH
                }
                GitRepoRef(host, true, "${rest[0]}/${rest[1]}", branch)
            }
            host == "gitlab.com" || host.contains("gitlab") -> {
                val treeAt = rest.indexOf("-")
                val pathParts: List<String>
                val branch: String
                if (treeAt >= 2 && rest.size >= treeAt + 3 &&
                    rest[treeAt + 1] == "tree"
                ) {
                    pathParts = rest.subList(0, treeAt)
                    branch = rest[treeAt + 2]
                } else {
                    pathParts = rest
                    branch = DEFAULT_BRANCH
                }
                if (pathParts.size < 2) return null
                GitRepoRef(host, false, pathParts.joinToString("/"), branch)
            }
            else -> null
        }
    }

    /**
     * The head commit SHA out of a head API response body, or
     * null when the body does not carry one. GitHub puts the SHA
     * at the top level; GitLab nests it under commit.id. A body
     * that is not JSON, or an error body from either host, reads
     * as null: the watcher treats it as a failed check, never as
     * a moved head.
     */
    fun parseHeadSha(isGitHub: Boolean, body: String): String? {
        return try {
            val root = JsonParser.parseString(body)
            if (!root.isJsonObject) return null
            val obj = root.asJsonObject
            val sha = if (isGitHub) {
                obj.get("sha")?.takeIf { it.isJsonPrimitive }?.asString
            } else {
                obj.getAsJsonObject("commit")
                    ?.get("id")?.takeIf { it.isJsonPrimitive }?.asString
            }
            sha?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }
}
