from pathlib import Path
import sys

home = Path(sys.argv[1]) / 'compose/backend/src/main/kotlin/com/finance/tracker/backend'
probe = home/'FrozenIngressProbe.kt'
probe.write_text('''package com.finance.tracker.backend

import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.measureNanoTime

internal object FrozenIngressProbe {
    private val memory = ManagementFactory.getMemoryMXBean()
    private val scope = Path.of("/sys/fs/cgroup", Files.readString(Path.of("/proc/self/cgroup"))
        .lineSequence().first { it.startsWith("0::") }.removePrefix("0::/"))
    fun mark(phase: String, size: Int) {
        if (size < 50_000_000) return
        val heap = memory.heapMemoryUsage
        val current = Files.readString(scope.resolve("memory.current")).trim()
        val pieces = Files.readAllLines(scope.resolve("memory.stat")).filter {
            it.startsWith("anon ") || it.startsWith("file ")
        }
        println("frozen_ingress phase=$phase bytes=$size epochMs=${System.currentTimeMillis()} current=$current " +
            "used=${heap.used} committed=${heap.committed} ${pieces.joinToString(" ")} pid=${ProcessHandle.current().pid()}")
    }
}
''')
f=home/'CashImportProtocol.kt'
s=f.read_text().replace('        val bytes = decodeBoundedBody(channel, contentEncoding, limit)','        val bytes = decodeBoundedBody(channel, contentEncoding, limit)\n        FrozenIngressProbe.mark("received_contiguous", bytes.size)')
s=s.replace('            val upload = withContext(Dispatchers.IO) {','            FrozenIngressProbe.mark("received_segments", received.size)\n            val upload = withContext(Dispatchers.IO) {')
s=s.replace('            text("base_ledger_seq"), text("rules_version"))','            text("base_ledger_seq"), text("rules_version")).also { FrozenIngressProbe.mark("full_validation", bytes.size) }')
f.write_text(s)
f=home/'CashWriteSetByteRanges.kt'
s=f.read_text().replace('        val layout = scan.layout()','        val layout = scan.layout()\n        FrozenIngressProbe.mark("range_layout", bytes.size)')
s=s.replace('CashImportWriteSetUpload(bytes, digest.finish(), base.content, rules.content)','CashImportWriteSetUpload(bytes, digest.finish(), base.content, rules.content).also { FrozenIngressProbe.mark("range_digest", bytes.size) }')
f.write_text(s)
f=home/'CashImportConfirmationRepository.kt'
s=f.read_text().replace('            ).use { statement ->','            ).use { statement ->\n                FrozenIngressProbe.mark("pg_statement", payload.utf8Size)',1)
idx=s.index('statement.executeUpdate()')+len('statement.executeUpdate()')
s=s[:idx]+'\n                    FrozenIngressProbe.mark("pg_sent", payload.utf8Size)'+s[idx:]
f.write_text(s)
