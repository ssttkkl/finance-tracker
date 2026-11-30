package com.finance.tracker.backend

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.AttributeKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

internal fun Route.snapshotGenerationProbeRoutes(database: Database, principalKey: AttributeKey<Principal>) {
    val environment = System.getenv()
    if (environment["FT_DIAGNOSTIC_SNAPSHOT_GENERATION"] != "1") return
    val postgres = URI.create(environment.getValue("FT_DATABASE_URL"))
    require(!database.sqlite && postgres.scheme in setOf("postgresql", "postgres") &&
        postgres.host == "127.0.0.1" && postgres.path.matches(Regex("/[a-z0-9_]+_test")))
    val probe = SnapshotGenerationProbe(database)
    val barrier = environment["FT_DIAGNOSTIC_SNAPSHOT_BARRIER_DIR"]?.let(Path::of)
    get(snapshotGenerationProbePath) {
        val principal = call.attributes[principalKey]
        val input = call.request.queryParameters
        val keys = setOf("workspace", "seq", "epoch", "generation", "reuse")
        if (input.names().any { it !in keys || input.getAll(it)?.size != 1 }) throw ReadPageFailure()
        val workspace = input["workspace"]?.takeIf { it == principal.workspaceId } ?: throw AccessFailure(true)
        val seq = input["seq"]?.takeIf { it.matches(Regex("0|[1-9][0-9]{0,18}")) } ?: throw ReadPageFailure()
        val epoch = input["epoch"]?.takeIf { it.length in 1..128 } ?: throw ReadPageFailure()
        val token = bearerToken(call.request.headers[HttpHeaders.Authorization])
        val generation = input["generation"]
        val reuse = input["reuse"]?.split(",")?.map { text ->
            text.toIntOrNull()?.takeIf { it in 0..14 && it.toString() == text } ?: throw ReadPageFailure()
        }.orEmpty()
        if (reuse != reuse.distinct().sorted() || generation == null && reuse.isNotEmpty()) throw ReadPageFailure()
        call.response.header(HttpHeaders.CacheControl, "no-store, no-transform")
        if (generation == null) {
            val (manifest, ready) = withContext(Dispatchers.IO) { probe.prepare(token, principal, workspace, seq, epoch) }
            call.response.header("X-FT-Probe-Ready", ready.toString())
            call.respond(manifest)
        } else {
            if (!generation.matches(Regex("[a-f0-9-]{36}"))) throw ReadPageFailure()
            withContext(Dispatchers.IO) { probe.authorizeBody(token, principal, workspace, seq, epoch, generation) }
            val observeGroups = barrier != null && call.request.headers["X-FT-Probe-Hold-After-Two-Groups"] == "1"
            call.respondOutputStream(ContentType.Application.OctetStream) {
                val target = this
                withContext(Dispatchers.IO) {
                    probe.writeBody(token, principal, workspace, seq, epoch, generation, reuse.toSet(), target) { group ->
                        if (observeGroups && group == 2) awaitProbeRelease(checkNotNull(barrier))
                    }
                }
            }
        }
    }
}

// Isolated fixture synchronization. The regular route and resource samples never set the hold header.
private fun awaitProbeRelease(directory: Path) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12)
    Files.createFile(directory.resolve("arrived"))
    while (!Files.exists(directory.resolve("release"))) {
        check(System.nanoTime() < deadline) { "Snapshot generation test barrier timed out" }
        Thread.sleep(20)
    }
}
