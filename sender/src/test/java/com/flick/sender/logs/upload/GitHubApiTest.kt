package com.flick.sender.logs.upload

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.time.Instant

class GitHubApiTest {

    private val token = "github" + "_pat_" + "Z".repeat(30)
    private val repo = RepoName("someone", "flick-logs")
    private val requests = ArrayList<HttpRequest>()

    private fun api(status: Int, body: String = "{}", headers: Map<String, String> = emptyMap()) = GitHubApi(
        transport = { request ->
            requests += request
            HttpReply(status, headers, body)
        },
        userAgent = "Flick/1.0.500",
    )

    private val file = OutboxFile(File("20261228T190005Z-p1of2.txt.gz"), "20261228T190005Z", 1, 2)

    private fun put(status: Int, body: String = "{}", headers: Map<String, String> = emptyMap()) = runBlocking {
        api(status, body, headers).put(repo, GitHubApi.path(file), GitHubApi.message(file), "AAAA", token)
    }

    @Test
    fun thePutRequest() {
        put(201)
        val request = requests.single()
        assertEquals("PUT", request.method)
        assertEquals(
            "https://api.github.com/repos/someone/flick-logs/contents/logs/2026/12/28/20261228T190005Z-p1of2.txt.gz",
            request.url,
        )
        assertEquals(
            listOf(
                "Authorization" to "Bearer $token",
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to "2022-11-28",
                "User-Agent" to "Flick/1.0.500",
            ),
            request.headers,
        )
        val json = JSONObject(request.body!!)
        assertEquals("Flick logs 20261228T190005Z part 1/2", json.getString("message"))
        assertEquals("AAAA", json.getString("content"))
        assertEquals(2, json.length())
    }

    @Test
    fun everyPutOutcome() {
        assertEquals(PutOutcome.DELIVERED, put(201).outcome)
        assertEquals(PutOutcome.DELIVERED, put(200).outcome)
        assertEquals(
            PutOutcome.ALREADY_THERE,
            put(422, """{"message":"Invalid request.\n\n\"sha\" wasn't supplied.","status":"422"}""").outcome,
        )
        assertEquals(PutOutcome.REJECTED, put(422, """{"message":"Validation Failed"}""").outcome)
        assertEquals(PutOutcome.TOKEN_REFUSED, put(401, """{"message":"Bad credentials"}""").outcome)
        assertEquals(PutOutcome.REPO_NOT_FOUND, put(404, """{"message":"Not Found"}""").outcome)
        assertEquals(PutOutcome.CONFLICT, put(409).outcome)
        assertEquals(PutOutcome.RATE_LIMITED, put(403, "{}", mapOf("x-ratelimit-remaining" to "0")).outcome)
        assertEquals(PutOutcome.RATE_LIMITED, put(403, """{"message":"You have exceeded a secondary rate limit."}""").outcome)
        assertEquals(PutOutcome.RATE_LIMITED, put(429, "{}", mapOf("retry-after" to "60")).outcome)
        assertEquals(PutOutcome.NO_PERMISSION, put(403, """{"message":"Resource not accessible by personal access token"}""").outcome)
        assertEquals(PutOutcome.RATE_LIMITED, put(429).outcome)
        assertEquals(PutOutcome.MOVED, put(301, "{}", mapOf("location" to "https://api.github.com/repositories/1")).outcome)
        assertEquals(PutOutcome.MOVED, put(307).outcome)
        assertEquals(PutOutcome.SERVER, put(500).outcome)
        assertEquals(PutOutcome.SERVER, put(503, "<html>").outcome)
        assertEquals(PutOutcome.REJECTED, put(400, "not json").outcome)
        val failing = GitHubApi({ throw IOException("down") }, "Flick/1")
        val network = runBlocking { failing.put(repo, "p", "m", "AAAA", token) }
        assertEquals(PutOutcome.NETWORK, network.outcome)
        assertNull(network.expiry)
    }

    @Test
    fun tokenExpiryFromEachAnswer() {
        val at = put(201, "{}", mapOf(GitHubApi.EXPIRY_HEADER to "2027-12-28 19:00:00 UTC")).expiry
        assertEquals(TokenExpiry.At(Instant.parse("2027-12-28T19:00:00Z").toEpochMilli()), at)
        assertEquals(TokenExpiry.None, put(201).expiry)
        assertEquals(TokenExpiry.Unknown, put(201, "{}", mapOf(GitHubApi.EXPIRY_HEADER to "soon")).expiry)
        // A 5xx may not be GitHub's own answer, and a 401 says nothing of a token's date.
        assertNull(put(502).expiry)
        assertNull(put(401).expiry)
        assertEquals(Instant.parse("2027-01-01T08:00:00Z").toEpochMilli(), GitHubApi.parseExpiry("2027-01-01 00:00:00 -0800"))
        assertEquals(Instant.parse("2027-01-01T00:00:00Z").toEpochMilli(), GitHubApi.parseExpiry("2027-01-01 00:00:00"))
        assertNull(GitHubApi.parseExpiry("2027-13-01 00:00:00 UTC"))
    }

    @Test
    fun theRepositoryCheck() = runBlocking {
        assertEquals(RepoCheck.Private, api(200, """{"private":true,"full_name":"x"}""").checkRepo(repo, token).outcome)
        assertEquals("GET", requests.last().method)
        assertEquals("https://api.github.com/repos/someone/flick-logs", requests.last().url)
        assertNull(requests.last().body)
        assertEquals(RepoCheck.Public, api(200, """{"private":false}""").checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.Public, api(200, """{}""").checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.Other(200), api(200, "nope").checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.TokenRefused, api(401).checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.NotVisible, api(404).checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.Unreachable, api(502).checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.Other(403), api(403).checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.RateLimited, api(403, "{}", mapOf("x-ratelimit-remaining" to "0")).checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.Moved, api(301).checkRepo(repo, token).outcome)
        assertEquals(RepoCheck.Unreachable, GitHubApi({ throw IOException() }, "Flick/1").checkRepo(repo, token).outcome)
    }

    @Test
    fun repositoryNamesAndTokens() {
        assertEquals(repo, RepoName.parse(" someone/flick-logs "))
        assertEquals(repo, RepoName.parse("https://github.com/someone/flick-logs.git"))
        assertEquals(repo, RepoName.parse("github.com/someone/flick-logs/"))
        assertNull(RepoName.parse("someone"))
        assertNull(RepoName.parse("someone/flick/logs"))
        assertNull(RepoName.parse("-bad/name"))
        assertNull(RepoName.parse("someone/.."))
        assertNull(RepoName.parse("some one/x"))
        assertEquals(token, TokenShape.clean("  $token\n"))
        assertNull(TokenShape.clean("short"))
        assertNull(TokenShape.clean("has space in the middle of it ok"))
        assertTrue(GitHubApi.alreadyExists("Invalid request.\n\n\"sha\" wasn't supplied."))
    }
}
