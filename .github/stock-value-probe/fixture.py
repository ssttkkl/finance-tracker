import importlib.util
from pathlib import Path
import sys

fixture_code = Path(sys.argv[1])
spec = importlib.util.spec_from_file_location("large_cash_fixture", fixture_code)
fixture = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)
root, backend = Path(sys.argv[2]), Path(sys.argv[3])
root.mkdir()
for size in (128,):
    def documents():
        indices = [0, *range(5, size + 5)]
        yield fixture.statement('bank', 'ccb_debit', 'xls', '900000000000001234', [fixture.bank_row(i) for i in indices])
        bad_source = fixture.alipay_row(size + 100)
        bad_source["交易订单号"] = ""
        purchase = fixture.alipay_row(1000)
        purchase.update({"交易对方": "合成退款商户", "商家订单号": "perf-layout-refund", "收/付款方式": "支付宝余额", "金额": "10.00"})
        refund = dict(purchase)
        refund.update({"交易订单号": purchase["交易订单号"] + "_1", "交易时间": fixture.alipay_row(1001)["交易时间"],
                       "收/支": "收入", "金额": "3.00", "交易分类": "退款", "交易状态": "退款成功"})
        yield fixture.statement('alipay', 'alipay', 'csv', 'synthetic@example.test',
                                [fixture.alipay_row(i) for i in indices] + [purchase, refund])
        yield fixture.statement('alipay-bad', 'alipay', 'csv', 'synthetic@example.test', [bad_source])
        tail = range(size + 5 - size // 4, size + 7)
        yield fixture.statement('alipay-overlap', 'alipay', 'csv', 'synthetic@example.test', [fixture.alipay_row(i) for i in tail])
    fixture.documents = documents
    fixture.generate(root / str(size), backend)
