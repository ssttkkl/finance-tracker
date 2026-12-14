#!/usr/bin/env python3
"""语料审计：证明「比城市更细的定位」与个人身份 0 命中，并守住脱敏的双射。

口径（用户定稿：**城市是允许的地板，比城市更细的一律不许出现**）：
- 保留：城市级线索（`北京`、`国网北京市电力公司`）、全国性品牌与连锁主体（`便利蜂`、`京客隆超市`、
  `高德打车`、`美团`）、金额、日期时间、币种、收/支、交易分类、交易状态、付款方式组成、单独 4 位卡尾号；
- 剥离：门店/分店片段、区县街道小区门牌商圈、医疗与药房机构、异地城市、账号型商户、
  P2P 对方与个人形态户名、自由文本里的姓名/称谓/地址/电话/邮箱/邮编、完整卡号与「前后四位都露出」的账号。

隐私检查项（任一命中即失败，退出码 1）：
1. P2P 行（转账/红包/群收款/还款/收款/信用借还）的对方必须是 `测试对象NNNNNN`；
2. P2P 行的自由描述必须是 `测试说明NNNNNN`（整格替换，不允许残留昵称）；
3. 任何单元格不得出现真实邮箱、手机号、18 位证件号，或长度 ≥8 且不以 `9900` 开头的数字串；
4. 任何单元格不得出现 `X师傅` / `发给X` / `转账备注:X` 这类裸人称；
5. 语料目录里若有 `p2p_tokens.txt`（生成器写出的 P2P 对方原件），则这些原件在整个语料里
   必须 0 命中——这是「提交前可证明」的那一条。

双射检查项（语料目录里有 `map.json` 时生效，退出码 1 表示失败）：
6. `map.json` 必须是函数：同一原始值只登记一次、只对应一个占位；
7. 占位必须单射：不同原始值不得共用同一占位；
8. 被映射列的每个非空单元格都必须出现在对应列组的占位集合里（漏改即失败）。

P2P 判据与生成器 `make-fixtures-full.py` 的 `is_p2p` 完全一致：类型/分类/摘要列认
转账/转帐/红包/群收款四类词，描述列只认转账类（商户行里的「感谢红包」是营销语，不是人对人转账）。

用法：audit-corpus.py <语料目录>
覆盖：合成语料、本机真实语料、入库切片都适用（自动按表头识别来源）。
"""

import json
import os
import re
import sys

try:
    import openpyxl
    import xlrd
except ImportError:  # pragma: no cover
    print("需要 openpyxl + xlrd 才能自检语料（pip install openpyxl xlrd xlwt）", file=sys.stderr)
    sys.exit(2)

EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+")
PHONE = re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)")
PERSON_ID = re.compile(r"(?<![\dA-Za-z])\d{17}[\dXx](?![\dA-Za-z])")
LONG_DIGITS = re.compile(r"(?<!\d)\d{8,}(?!\d)")
BARE_NAME = re.compile(r"(?:[\u4e00-\u9fa5A-Za-z]{1,4}师傅|发给[^\s,，;；]{1,20}|转账备注[:：]\s*[^\s,，;；]{1,20})")
PSEUDONYM = re.compile(r"^测试对象\d{6}$")
# 自由描述允许「测试说明NNNNNN + 语义后缀」：后缀是交易语义不是身份
# （`测试说明000025 微信转账 微信 转账`、`测试说明000107 解冻`）。
DESCRIPTION = re.compile(r"^(?:测试说明|测试对象)\d{6}(\s.*)?$")
# 抬头里的 `起始日期：20260501` 是 8 位日期，不是卡号。
DATE_DIGITS = re.compile(r"^(?:19|20)\d{2}(?:0[1-9]|1[0-2])(?:0[1-9]|[12]\d|3[01])$")

# 只把「人对人」的四类当 P2P：还款/收款对银行与平台也会出现，按 P2P 处理会误伤机构行。
P2P_TYPE_HINTS = ("转账", "转帐", "红包", "群收款")
# 描述列不认「红包」：商户行里的「感谢红包」是营销语，不是人对人转账。
P2P_DESC_HINTS = ("转账", "转帐", "群收款")

# 北京各区县与片区别名：比城市更细，命中即失败。
DISTRICTS = ("朝阳", "海淀", "东城", "西城", "丰台", "石景山", "通州", "昌平", "大兴", "顺义",
             "房山", "门头沟", "怀柔", "平谷", "密云", "延庆", "亦庄", "劲松", "南磨房", "小营",
             "惠新", "关庄", "鼎成", "亚运村", "望京", "和平里", "中关村")
# 只允许常驻城市的城市级线索：出现别的城市本身就是定位。无属地品牌（12306/中国电信）不受影响。
FOREIGN_CITIES = ("贵阳", "上海", "广州", "深圳", "天津", "杭州", "成都", "武汉", "西安", "南京",
                  "重庆", "苏州", "郑州", "长沙", "青岛", "大连", "厦门", "昆明", "合肥", "福州",
                  "济南", "沈阳", "哈尔滨", "石家庄", "太原", "南昌", "南宁", "兰州", "银川",
                  "西宁", "乌鲁木齐", "呼和浩特", "拉萨", "海口", "长春")
MEDICAL = ("医院", "诊所", "门诊", "药房", "药店", "口腔", "眼科", "牙科", "儿科", "妇产",
           "精神", "肿瘤", "皮肤", "中医", "体检", "挂号", "处方", "科室")
MEDICAL_ALLOWED_PREFIX = ("样例医院", "样例门诊", "样例药房")
# 门店/分店/门牌/商圈片段。括号本身不算地址（`（云闪付APP）`、`（北京）` 是品牌括注），
# 只有括号里也含地址/门店词时才算。
STORE = re.compile(r"(?:\d+号院|\d+号楼|小区|商圈|\d+弄|\d+巷|(?:路|街|道|胡同)\d+|路店|街店|门店|分店|连锁店|店$)")
PAREN = re.compile(r"[（(]([^）)]*)[）)]")
ADDRESS_WORDS = ("路", "街", "胡同", "号院", "号楼", "小区", "商圈", "弄", "巷", "店", "院")
# 公司法定名里的城市（`杭州今日卖场供应链有限公司`）是主体名而不是定位线索。
COMPANY_TAIL = ("公司", "有限", "集团", "科技", "信息", "技术", "网络", "供应链", "商贸", "贸易",
                "投资", "银行", "保险", "证券", "分行", "支行")
# 账号型商户：`ve**店`、`ke**店` 这类把账号截断当店名的写法。
MASKED_STORE = re.compile(r"[A-Za-z]{1,4}\*")
COUNTERPARTY_COLUMNS = ("交易对方", "对方户名", "对方", "对方账号与户名")
DESCRIPTION_COLUMNS = ("商品", "商品说明", "备注", "交易地点/附言", "交易场所", "地区", "附言")
ACCOUNT_COLUMNS = ("对方账号",)
ORDER_COLUMNS = ("交易订单号", "商家订单号", "交易单号", "商户单号")
PLACEHOLDERS = ("", "/", "-", "--")

# 列 → map.json 的列组，用于「漏改」断言。
GROUP_OF_COLUMN = {
    "交易对方": "对方", "对方户名": "对方", "对方": "对方", "对方账号与户名": "对方",
    "商品": "商品说明", "商品说明": "商品说明", "交易地点/附言": "商品说明",
    "交易场所": "商品说明", "地区": "商品说明", "附言": "商品说明",
    "备注": "备注",
    "对方账号": "账号",
    "交易订单号": "订单号", "商家订单号": "订单号", "交易单号": "订单号", "商户单号": "订单号",
}


def normalized(row):
    return ["".join(str(cell).split()) if cell is not None else "" for cell in row]


def load_rows(path):
    """读出一份账单的 (表头, 行, 抬头)；CSV 按 GB18030，XLSX/XLS 直接读第一张表。"""
    extension = os.path.splitext(path)[1].lower()
    if extension == ".csv":
        text = open(path, "rb").read().decode("gb18030", "replace")
        lines = text.splitlines()
        rows = [[cell.strip() for cell in line.split(",")] for line in lines]
    elif extension == ".xlsx":
        sheet = openpyxl.load_workbook(path, data_only=True).worksheets[0]
        rows = [[("" if cell is None else str(cell)) for cell in row]
                for row in sheet.iter_rows(values_only=True)]
    elif extension == ".xls":
        sheet = xlrd.open_workbook(path).sheet_by_index(0)
        rows = [[str(sheet.cell_value(row, col)) for col in range(sheet.ncols)]
                for row in range(sheet.nrows)]
    else:
        return None
    offset = None
    for index, row in enumerate(rows):
        cells = normalized(row)
        if any("交易时间" in cell or "商品说明" in cell or "入账日期" in cell for cell in cells) or \
                (any("交易日期" in cell for cell in cells)
                 and any("交易金额" in cell or "收入/支出金额" in cell for cell in cells)):
            offset = index
            break
    if offset is None:
        return None
    return normalized(rows[offset]), rows[offset + 1:], rows[:offset]


def is_p2p(header, row):
    typed, described = [], []
    for name in ("交易类型", "交易分类", "摘要"):
        if name in header:
            index = header.index(name)
            if index < len(row):
                typed.append(str(row[index] or ""))
    for name in ("商品", "商品说明", "备注"):
        if name in header:
            index = header.index(name)
            if index < len(row):
                described.append(str(row[index] or ""))
    if any(hint in text for text in typed for hint in P2P_TYPE_HINTS):
        return True
    return any(hint in text for text in described for hint in P2P_DESC_HINTS)


def scan_cell(label, text, findings):
    text = str(text or "")
    if not text.strip():
        return
    for match in EMAIL.findall(text):
        if "example.invalid" not in match:
            findings.append("%s 真实邮箱: %s" % (label, match))
    if PHONE.search(text):
        findings.append("%s 疑似手机号: %s" % (label, text[:40]))
    if PERSON_ID.search(text):
        findings.append("%s 疑似证件号: %s" % (label, text[:40]))
    for match in LONG_DIGITS.findall(text):
        if match.startswith("9900") or DATE_DIGITS.match(match):
            continue
        findings.append("%s 疑似完整卡号/账号: %s" % (label, match))
    if BARE_NAME.search(text):
        findings.append("%s 疑似裸人称: %s" % (label, text[:40]))
    stripped = text
    for prefix in MEDICAL_ALLOWED_PREFIX:
        stripped = stripped.replace(prefix, "")
    for word in MEDICAL:
        if word in stripped:
            findings.append("%s 疑似具体医疗机构/科室: %s" % (label, text[:40]))
            break
    for word in DISTRICTS:
        if word in text:
            findings.append("%s 含区县/片区线索（%s）: %s" % (label, word, text[:40]))
            break
    for city in FOREIGN_CITIES:
        if city not in text:
            continue
        if not any(tail in text for tail in COMPANY_TAIL):
            findings.append("%s 含异地城市（%s）: %s" % (label, city, text[:40]))
        break
    if MASKED_STORE.search(text):
        findings.append("%s 疑似账号型商户: %s" % (label, text[:40]))
    match = STORE.search(text)
    if match:
        findings.append("%s 含门店/门牌片段（%s）: %s" % (label, match.group(0), text[:40]))
    for inner in PAREN.findall(text):
        if any(word in inner for word in ADDRESS_WORDS):
            findings.append("%s 括号内含门牌/门店（%s）: %s" % (label, inner, text[:40]))


def check_bijection(corpus, findings):
    """map.json 的双射断言：同一原值同一占位、不同原值不同占位、被映射列不漏改。"""
    path = os.path.join(corpus, "map.json")
    if not os.path.exists(path):
        return None
    try:
        document = json.load(open(path, encoding="utf-8"))
    except json.JSONDecodeError as error:
        findings.append("map.json 无法解析: %s" % error)
        return None
    seen = {}
    originals = 0
    for group, block in document.get("columns", {}).items():
        for item in block.get("entries", []):
            original = item.get("original")
            placeholder = item.get("placeholder")
            originals += 1
            if original in seen and seen[original] != placeholder:
                findings.append("map.json 同一原值出现两个占位（%s）: %s" % (group, original))
            seen[original] = placeholder
    by_placeholder = {}
    for original, placeholder in seen.items():
        owner = by_placeholder.get(placeholder)
        if owner is not None and owner != original:
            findings.append("map.json 占位被两个原值共用: %s ← %s / %s" % (placeholder, owner, original))
        by_placeholder[placeholder] = original
    return {group: {item["placeholder"] for item in block.get("entries", [])}
            for group, block in document.get("columns", {}).items()}, originals, len(by_placeholder)


def check_unmapped(header, rows, placeholders, findings, name):
    """被映射列的非空单元格必须落在对应列组的占位集合里：漏改即失败。"""
    for column, group in GROUP_OF_COLUMN.items():
        if column not in header or group not in placeholders:
            continue
        index = header.index(column)
        allowed = placeholders[group]
        for number, row in enumerate(rows, start=1):
            if index >= len(row):
                continue
            value = str(row[index] or "").strip()
            if value in PLACEHOLDERS or value in allowed:
                continue
            findings.append("%s 第 %d 行 %s 未脱敏（不在 map.json 的『%s』占位里）: %s" % (
                name, number, column, group, value[:40]))


def main():
    if len(sys.argv) < 2:
        sys.exit("用法: audit-corpus.py <语料目录>")
    corpus = os.path.abspath(sys.argv[1])
    tokens_path = os.path.join(corpus, "p2p_tokens.txt")
    tokens = []
    if os.path.exists(tokens_path):
        tokens = [line.strip() for line in open(tokens_path, encoding="utf-8") if line.strip()]

    findings = []
    bijection = None
    documents = 0
    p2p_rows = 0
    bijection = check_bijection(corpus, findings)

    for name in sorted(os.listdir(corpus)):
        path = os.path.join(corpus, name)
        if not os.path.isfile(path):
            continue
        loaded = load_rows(path)
        if loaded is None:
            continue
        documents += 1
        header, rows, preamble = loaded
        for line in preamble:
            for cell in line:
                scan_cell("%s 抬头" % name, cell, findings)
        counterparty_indexes = [header.index(column) for column in COUNTERPARTY_COLUMNS if column in header]
        description_indexes = [header.index(column) for column in DESCRIPTION_COLUMNS if column in header]
        for number, row in enumerate(rows, start=1):
            if not any(str(cell).strip() for cell in row):
                continue
            p2p = is_p2p(header, row)
            if p2p:
                p2p_rows += 1
            for index in counterparty_indexes:
                if index >= len(row):
                    continue
                value = str(row[index] or "").strip()
                if value in PLACEHOLDERS:
                    continue
                if "对方账号与户名" == header[index] and "/" in value:
                    value = value.rsplit("/", 1)[-1].strip()
                if p2p and not PSEUDONYM.match(value):
                    findings.append("%s 第 %d 行 P2P 对方未脱敏: %s" % (name, number, value[:40]))
                scan_cell("%s 第 %d 行 对方" % (name, number), value, findings)
            for index in description_indexes:
                if index >= len(row):
                    continue
                value = str(row[index] or "").strip()
                if value in PLACEHOLDERS:
                    continue
                if p2p and not DESCRIPTION.match(value):
                    findings.append("%s 第 %d 行 P2P 自由描述无脱敏前缀: %s" % (name, number, value[:40]))
                scan_cell("%s 第 %d 行 描述" % (name, number), value, findings)
        if bijection:
            placeholders, _originals, _placeholders = bijection
            check_unmapped(header, rows, placeholders, findings, name)

    for token in tokens:
        for name in sorted(os.listdir(corpus)):
            path = os.path.join(corpus, name)
            if not os.path.isfile(path) or os.path.splitext(name)[1].lower() not in (".csv", ".xlsx", ".xls"):
                continue
            loaded = load_rows(path)
            if loaded is None:
                continue
            header, rows, preamble = loaded
            blob = "\n".join(str(cell) for line in preamble for cell in line)
            blob += "\n" + "\n".join(str(cell) for row in rows for cell in row)
            if token in blob:
                findings.append("%s 仍出现 P2P 对方原件: %s" % (name, token[:40]))

    if findings:
        print("语料隐私自检失败：%d 处" % len(findings))
        for item in findings[:20]:
            print("  " + item)
        return 1
    summary = "语料隐私自检通过：%d 份文件 / %d 行 P2P / 原件 0 命中" % (documents, p2p_rows)
    if bijection:
        summary += " / 双射 %d 个原值 → %d 个占位（无撞值、无漏改）" % (bijection[1], bijection[2])
    print(summary)
    return 0


if __name__ == "__main__":
    sys.exit(main())
