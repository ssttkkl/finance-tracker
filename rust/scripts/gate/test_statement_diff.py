"""账单差分脚本的隔离与报告边界。"""

from contextlib import closing
from pathlib import Path
import runpy
from unittest.mock import Mock, patch
import unittest

from verification_db import sqlite_query

gate = runpy.run_path(str(Path(__file__).with_name("real-vs-desensitized.py")))


class StatementDiffTest(unittest.TestCase):
    def test_ccb_pairing_uses_exact_summary_and_direction(self):
        generator = runpy.run_path(str(Path(__file__).with_name("make-fixtures-real.py")))
        table = generator["Table"]("example.xls", "ccb_debit", ["摘要", "交易金额"], [], 0)
        for summary, value, role in [
            ("无卡自助交易", "-25", "expense"), ("充值", "-25", "expense"),
            ("缴费", "-25", "expense"), ("ATM取款", "-25", "transfer"),
            ("ATM存款", "25", "transfer"), ("消费退货", "25", "refund"),
            ("无卡自助交易", "25", None), ("ATM取款", "25", None),
            ("ATM存款", "-25", None), ("代理收款", "25", None),
        ]:
            with self.subTest(summary=summary, value=value):
                self.assertEqual(generator["relation_role"](table, [summary, value]), role)

    def test_debit_fixture_includes_a_synthetic_card_header(self):
        from tempfile import TemporaryDirectory
        import openpyxl
        generator = runpy.run_path(str(Path(__file__).with_name("make-fixtures-real.py")))
        table = generator["Table"]("sample.xlsx", "icbc_debit", ["序号", "币种"], [[1, "人民币"]], 0)
        with TemporaryDirectory() as folder:
            path = Path(folder) / table.filename
            generator["write_icbc"](table, path)
            workbook = openpyxl.load_workbook(path, read_only=True)
            try:
                header, *body = workbook.active.values
            finally:
                workbook.close()
        self.assertEqual(header, ("卡号", "990000******0000"))
        self.assertEqual(body, [tuple(table.header), tuple(table.rows[0])])

    def test_partial_refunds_need_a_unique_order_and_fit_the_purchase(self):
        from datetime import datetime, timedelta
        from decimal import Decimal
        expectations = runpy.run_path(str(Path(__file__).with_name("make-fixtures-real.py")))["relation_expectations"]
        def item(order, amount, minute):
            return dict(order=order, source="alipay", role="expense" if amount.startswith("-") else "refund",
                        local=datetime(2026, 4, 1) + timedelta(minutes=minute), amount=Decimal(amount),
                        currency="CNY", counterparty="店", note="")
        paid = item("order", "-100", 0)
        one, two = item("order_1", "30.01", 1), item("order*2", "20.02", 2)
        for batches in ([[paid, one, two]], [[one, two], [paid]], [[paid, one], [two], [one, two]]):
            pairs, _ = expectations(batches)
            self.assertCountEqual([p["amount"] for p in pairs], ["30.01", "20.02"])
        pairs, candidates = expectations([[paid, dict(one, counterparty="平台退款")]])
        self.assertEqual([p["amount"] for p in candidates], ["30.01"])
        self.assertEqual(pairs, candidates)
        for extra in (item("order_3", "50", 3), item("order", "-65", 0)):
            self.assertEqual(expectations([[paid, extra, one, two]])[0], [])
        self.assertEqual(expectations([[paid, item("order2_1", "30", 1)]])[0], [])
        for extra in (item("order_3", "100", 3), item("other", "-30.01", 4)):
            extra["local"] = paid["local"]
            self.assertEqual(expectations([[paid, one, item("order_4", "80", 5), extra]]), ([], []))

    def test_partial_refund_amounts_and_state(self):
        from fixture_mappings import relation_issues
        def row(amount, kind):
            return dict(amount=amount, record_type=kind, currency="CNY", account_id=1, source_type="alipay",
                        counterparty="商户", occurred_at="2026-04-01T12:00:00Z")
        rows = {1:row("-100","consumption"), 2:row("30","refund"), 3:row("71","refund")}
        link = dict(id=1, primary_transaction_id=1, secondary_transaction_id=2, primary_role="expense",
                    secondary_role="refund", kind="refund_offset", state="draft", applied_amount="30")
        self.assertEqual(relation_issues([link], rows), [])
        for bad in (dict(link,state="confirmed"),dict(link,applied_amount="10"),dict(link,secondary_role="expense")):
            self.assertTrue(relation_issues([bad], rows))
        self.assertTrue(relation_issues([link, dict(link,id=2,secondary_transaction_id=3,applied_amount="71")], rows))

    def test_transfer_return_keeps_original_type_and_same_account(self):
        from fixture_mappings import relation_issues
        sent = dict(amount="-8", record_type="transfer_out", record_subtype="ordinary_transfer",
                    currency="CNY", account_id=1, occurred_at="2026-04-01T12:00:00Z")
        back = dict(sent, amount="8", record_type="transfer_reversal", record_subtype="not_applicable",
                    occurred_at="2026-04-02T12:00:00Z")
        link = dict(id=1, primary_transaction_id=1, secondary_transaction_id=2, primary_role="p2p_out",
                    secondary_role="p2p_in", kind="refund_offset", state="confirmed", applied_amount="8")
        legacy = dict(sent, record_type="transfer_reversal", record_subtype="not_applicable")
        for original in (sent, legacy):
            self.assertEqual(relation_issues([link], {1:original, 2:back}), [])
        self.assertTrue(relation_issues([link], {1:sent, 2:dict(back, account_id=2)}))
        for subtype in ("cross_border_remittance", "internal_account_transfer"):
            self.assertTrue(relation_issues([link], {1:dict(sent, record_subtype=subtype), 2:back}))

    def test_refund_keeps_only_masked_order_evidence(self):
        generator = runpy.run_path(str(Path(__file__).with_name("make-fixtures-full.py")))
        mapping = generator["Bijection"](set())
        for value in ("private", "private_1", "private*2", "privateX_1"):
            mapping.plan_order(value)
        mapping.build()
        masked = mapping.mapping
        self.assertEqual(len(set(masked.values())), 4)
        for value in ("private_1", "private*2"):
            self.assertTrue(masked[value].startswith(masked["private"] + "_"))
        self.assertFalse(masked["privateX_1"].startswith(masked["private"] + "_"))
        self.assertNotIn("private", str(list(masked.values())))

    def test_bank_headers_keep_structure_but_never_the_account_number(self):
        generator = runpy.run_path(str(Path(__file__).with_name("make-fixtures-full.py")))
        rewrite = generator["rewrite_preamble_value"]
        tokens = {"中国", "/", "甲某"}
        title = "中国建设银行个人活期账户全部交易明细"
        self.assertEqual(rewrite(title, set(), tokens), title)
        number = "6222000012345678901"
        field = rewrite("卡号/账号：" + number, set(), tokens)
        self.assertRegex(field, r"^卡号/账号:9900[0-9]{15}$")
        self.assertNotIn(number, field)
        extra = rewrite("卡号/账号：" + number + " 甲某", set(), tokens)
        self.assertNotIn("甲某", extra)
        self.assertNotIn(number, extra)

    def test_only_explicit_local_test_database(self):
        for url in ("", "postgresql://localhost/ledger", "postgresql://example.org/ledger_test",
                    "postgresql://localhost/ledger_test?host=example.org", "postgresql:///ledger_test"):
            with self.subTest(url=url), self.assertRaises(SystemExit):
                gate["local_postgres"](url)
        self.assertEqual(gate["local_postgres"]("postgresql://127.0.0.1:3344/diff_test").port, 3344)

    def test_different_receipt_with_same_counts(self):
        first = dict(receipt_id="r", batch_id="b", inserted=1, updated=2, drafts=0, ledger_seq=3)
        self.assertTrue(gate["same_receipt"](first, dict(first)))
        for key in first:
            self.assertFalse(gate["same_receipt"](first, dict(first, **{key: "other"})))
        self.assertFalse(gate["same_receipt"](first, dict(first, replayed=True)))
        self.assertFalse(gate["same_receipt"](first, dict(first, drafts=False)))
        self.assertFalse(gate["same_receipt"]({}, {}))

    def test_cleanup_after_failure(self):
        env = {"FT_TEST_POSTGRES_URL": "postgresql://localhost/ft_test"}
        manage = gate["temporary_database"]
        query = Mock(side_effect=[[], SystemExit(), []])
        with patch.dict("os.environ", env), patch("verification_db.pg_query", query):
            with self.assertRaises(ValueError), manage("postgres", ""):
                raise ValueError()
            create, drop, retry = query.call_args_list
            self.assertEqual(create.args[1].replace("CREATE", "DROP"), drop.args[1])
            self.assertEqual(drop, retry)
            query.reset_mock()
            query.side_effect = SystemExit()
            with self.assertRaises(SystemExit), manage("postgres", ""):
                self.fail()
            self.assertEqual(query.call_count, 1)

    def test_text_mapping_preserves_whitespace(self):
        from fixture_mappings import map_cell
        original = "  商户　"
        masked = map_cell(original, {"商户": "样例"})
        self.assertEqual(masked, "  样例　")
        self.assertEqual(map_cell(masked, {"样例": "商户"}), original)
        self.assertEqual(map_cell("  ", {"": "样例"}), "  ")

    def test_receipt_comparison_ignores_account_setup(self):
        import sqlite3
        import json
        from types import SimpleNamespace
        with closing(sqlite3.connect(":memory:")) as db:
            db.execute("CREATE TABLE cash_mutation_receipts(id,created_at,operation_kind,result_summary)")
            summary = dict(inserted=2, entries=2, ledger_seq=2, drafts=0)
            db.executemany("INSERT INTO cash_mutation_receipts VALUES(?,?,?,?)", [
                (1,1,"account_create",'{"account_id":"1"}'), (2,2,"import_confirm",json.dumps(summary))])
            def query(sql):
                return list(db.execute(sql)) if "cash_mutation_receipts" in sql else []
            result = gate["collect"](SimpleNamespace(query=query, when=str), str)
            self.assertEqual(result[4], [("import_confirm", gate["receipt_shape"](summary))])

    def test_receipt_draft_count(self):
        receipt = dict(inserted=2, entries=2, ledger_seq=1, drafts=0)
        shape = gate["receipt_shape"]
        self.assertNotEqual(shape(receipt), shape(dict(receipt, drafts=1)))

    def test_duplicate_header_rejected_before_masking(self):
        from fixture_mappings import check_columns
        with self.assertRaises(ValueError):
            check_columns(["备注", "备 注"], {"备注"})

    def test_embedded_line_break_and_separator(self):
        row = sqlite_query(":memory:", "SELECT 'a' || char(10) || 'b', char(31)")
        self.assertEqual(row, [["a\nb", "\x1f"]])

    def test_args_and_precision(self):
        self.assertEqual(gate["arguments"](["/tmp", "--pg"]).rounds, 4)
        with self.assertRaises(SystemExit):
            gate["arguments"]([str(gate["ROOT"])])
        amount = "123456789012345678.123456789012345678"
        self.assertEqual(gate["canonical"](amount), amount)

    def test_difference_prints_counts_only(self):
        from collections import Counter
        problems = gate["FAILURES"]
        self.addCleanup(problems.clear)
        result = dict(facts=Counter(["PRIVATE"]), relations=Counter(["PRIVATE"]), entries={},
                      components={}, trajectory=[], ledger_seq=1, replay_new=0, receipts=[],
                      first_receipt={}, replay_same_key={"replayed": True, "result_summary": {"inserted": 1}},
                      per_file={"PRIVATE": {"inserted": 1, "parsed": 1, "review_total": 1}})
        other = dict(result, facts=Counter(), relations=Counter(),
                     per_file={"PRIVATE": {"inserted": 2, "parsed": 2, "review_total": 2}})
        gate["compare_round"](1, result, other, ["PRIVATE"])
        self.assertGreaterEqual(len(problems), 5)
        self.assertNotIn("PRIVATE", str(problems))


if __name__ == "__main__":
    unittest.main()
