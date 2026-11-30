package com.finance.tracker.business.domain

import com.finance.tracker.business.contracts.CashStatementDocument
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class BankStatementTextReaderTest {
    @Test fun ccbRowsKeepDeclarationSequenceAndWorkbookPadding() {
        val records = listOf(listOf("中国建设银行个人活期账户全部交易明细"),
            listOf("卡号/账号：12345678 起始日期：20260101 结束日期：20260131"),
            listOf("序号", "交易日期", "交易金额", "账户余额", "摘要"),
            listOf("1", "20260102", "-1.00", "100.00"))
        val doc = CashBankStatementTextReader.readCcb(records)
        assertEquals("", doc.rows.single().payload?.get("摘要"))
        assertEquals(4, doc.rows.single().position)
        assertEquals(true, doc.coverage.complete)
        assertEquals("2025-12-31T16:00:00+00:00", doc.coverage.start)
        assertEquals("2026-01-31T16:00:00+00:00", doc.coverage.end)
        assertEquals("day", doc.coverage.timePrecision)
        assertEquals(4, records[3].size)
    }

    @Test fun coverageUsesCollectedOrderAndKeepsPhysicalPositions() {
        val declaration = listOf(
            listOf("中国建设银行个人活期账户全部交易明细"),
            listOf("卡号/账号：12345678 起始日期：20260101 结束日期：20260131"),
            listOf("序号", "交易日期", "交易金额", "账户余额"),
        )
        fun row(sequence: String) = listOf(sequence, "20260102", "-1.00", "100.00")
        val complete = CashBankStatementTextReader.readCcb(declaration + listOf(row("1"), emptyList(), row(" 2 ")))
        assertEquals(listOf(4, 6), complete.rows.map { it.position })
        assertEquals(true, complete.coverage.complete)
        assertEquals("bank-declared-range-sequence-v1", complete.coverage.evidence)
        for (entries in listOf(
            listOf(row("1"), row("1")),
            listOf(row("1"), row("3")),
            listOf(row("2"), row("1")),
            listOf(row("1"), row("")),
            listOf(row("1"), row("2") + "unexpected"),
        )) {
            val document = CashBankStatementTextReader.readCcb(declaration + entries)
            assertEquals(listOf(4, 5), document.rows.map { it.position })
            assertEquals(false, document.coverage.complete)
            assertEquals("", document.coverage.evidence)
        }
        assertEquals(true, CashBankStatementTextReader.readCcb(declaration).coverage.complete)
    }

    @Test fun ccbCapturePreservesV1AndLateRowDiagnostics() {
        val source = CashBankStatementTextReader.readCcb(listOf(
            listOf("中国建设银行个人活期账户全部交易明细"),
            listOf("卡号/账号：12345678 起始日期：20260101 结束日期：20260131"),
            listOf("序号", "交易日期", "交易金额", "账户余额", "摘要", "币别", "rows"),
            listOf("1", "20260102", "-1.00", "100.00", "合法流水", "人民币", """"rows":[]"""),
            listOf("2", "20261301", "2.00", "102.00", "日期有误", "人民币"),
        ))
        val filename = """账单"rows":[].xls"""
        val small = byteArrayOf(0, 1, 2, -1)
        val json = Json { encodeDefaults = true }
        fun prepared(bytes: ByteArray, document: CashStatementDocument = source): String {
            val full = captureCashStatement("file", filename, null, 0, "ccb_debit", bytes,
                normalizeLocalCashStatement(document))
            val actual = prepareCcbXlsCapture("file", filename, null, 0, "ccb_debit", bytes, document)()
            assertEquals(json.encodeToString(full), actual)
            return actual
        }
        val capture = decodeStoredCashImportFile(prepared(small))
        assertEquals(sha256Hex(small), capture.digest)
        prepared(ByteArray(4 * 1024 * 1024 + 1))
        val wideFirst = source.rows.first().let { row -> row.copy(
            payload = checkNotNull(row.payload) + ("rows" to "x".repeat(4 * 1024 * 1024)),
        ) }
        prepared(small, source.copy(rows = listOf(wideFirst) + source.rows.drop(1)))
        val document = checkNotNull(capture.document)
        val rows = document.rows
        assertEquals(listOf(4, 5), rows.map { it.position })
        assertEquals(emptyList(), rows.first().issueCodes)
        assertEquals(listOf("time_unreadable"), rows.last().issueCodes)
        assertFalse(document.coverage.complete)
    }

    @Test fun asiaCoverageUsesTheSameOrdinalAndPreservesTheDeclaredCount() {
        val declaration = "銀行名稱\t工銀亞洲\n銀行賬號\t1234567890\n幣種\tHKD\n總筆數\t2\n日期\t2026-08-01\t-\t2026-08-31\n" +
            "序號\t交易時間\t\t起息日期\t業務類型\t摘要\t收入金額\t支出金額\t餘額\t對方賬號\t對方戶名\t憑證號\t匯率\t備註\t交易場所\n"
        val fields = "\t2026-08-15\t10:00:00\t2026-08-15\t消费\t消费\t\t-20.00\t1000.00\t6222\t商户\tv1\t\t\t\n"
        val valid = CashBankStatementTextReader.readAsia(declaration + "1" + fields + "\n2" + fields)
        assertEquals(listOf(7, 9), valid.rows.map { it.position })
        assertEquals(true, valid.coverage.complete)
        val repeated = CashBankStatementTextReader.readAsia(declaration + "1" + fields + "\n1" + fields)
        assertEquals(false, repeated.coverage.complete)
    }

    @Test fun tsvByteEntryKeepsInputAndSourceRejection() {
        assertEquals("statement_input_invalid", assertFailsWith<StatementDocumentFailure> {
            readIcbcAsiaStatementDocument(byteArrayOf())
        }.code)
        assertEquals("statement_source_unsupported", assertFailsWith<StatementDocumentFailure> {
            readIcbcAsiaStatementDocument("ordinary utf8".encodeToByteArray())
        }.code)
    }
    @Test fun utf16MalformedPairsAndHistoricalCoverageKeepTheirNativeSemantics() {
        fun bigEndian(vararg units: Int): ByteArray = byteArrayOf(0xfe.toByte(), 0xff.toByte()) +
            units.flatMap { listOf((it ushr 8).toByte(), it.toByte()) }.toByteArray()
        assertEquals("\ufffd", decodeBankStatementUtf16(bigEndian(0xd800, 0x41)))
        assertEquals("\ufffdA", decodeBankStatementUtf16(bigEndian(0xdc00, 0x41)))
        assertEquals("😀", decodeBankStatementUtf16(bigEndian(0xd83d, 0xde00)))
        assertEquals("\ufffd", decodeBankStatementUtf16(bigEndian(0xd800) + byteArrayOf(0x41)))
        assertEquals("\ufeff", decodeBankStatementUtf16(bigEndian(0xfeff)))
        val records = listOf(listOf("中国建设银行个人活期账户全部交易明细"),
            listOf("卡号/账号：12345678 起始日期：00000101 结束日期：00000101"),
            listOf("序号", "交易日期", "交易金额", "账户余额"), listOf("1", "00000101", "1.00", "1.00"))
        val coverage = CashBankStatementTextReader.readCcb(records).coverage
        assertEquals("-0001-12-31T15:54:17+00:00", coverage.start)
        assertEquals("0000-01-01T15:54:17+00:00", coverage.end)
        assertEquals(true, coverage.complete)
    }

}
