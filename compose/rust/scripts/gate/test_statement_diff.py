"""账单差分脚本的隔离与报告边界。"""

from pathlib import Path
import runpy
from unittest.mock import Mock, patch
import unittest

from verification_db import sqlite_query

gate = runpy.run_path(str(Path(__file__).with_name("real-vs-desensitized.py")))


class StatementDiffTest(unittest.TestCase):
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
        first = dict(receipt_id="r", batch_id="b", inserted=1, drafts=0, ledger_seq=3)
        replay = dict(replayed=True, receipt_id="r", result_summary=dict(first, entries=1))
        self.assertTrue(gate["same_receipt"](first, replay))
        self.assertFalse(gate["same_receipt"](first, dict(replay, receipt_id="other")))
        for key in ("batch_id", "inserted", "drafts", "ledger_seq"):
            changed = dict(replay, result_summary=dict(replay["result_summary"], **{key: "other"}))
            self.assertFalse(gate["same_receipt"](first, changed))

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
        with sqlite3.connect(":memory:") as db:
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
