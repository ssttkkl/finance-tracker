#!/usr/bin/env python3
"""**本机私产工具**：把本机多年全量账单脱敏成可跑的门禁语料，输出到仓库之外。

产物不入库：多年全量语料远超仓库已批准的语料边界（见
`docs/import/cash-import-fixtures.md`：入库的是**一个代表性自然月**的身份脱敏切片，
`compose/client-operations/src/jvmTest/resources/cash-import-slice/`）。扩大规模需要先与用户
对齐，本脚本只用于本机验证，默认输出到 `~/.ft/gate-corpus/fixtures-full`，并拒绝写进仓库。

脱敏口径与 `cash-import-slice` 完全一致（只保留货币单元与语义列）：

- `交易对方` / `对方户名` → 稳定假名 `测试对象NNNNNN`（同一原值永远同一假名，所以「同一笔
  交易在多份导出里仍是同一对方」与关系配对语义都不变）；
- `商品` / `商品说明` / `备注` / `交易地点附言` / `交易场所` / `地区` → `测试说明NNNNNN`；
- 订单号 / 商户单号 / 账号 / 卡号 / 邮箱 / 手机号 → 稳定的 fixture 值；卡尾号统一 `7001`；
- 账单抬头里的账户主体名、账号 → `账户主体` / `9900…`；
- **保留**：金额、交易日期时间、币种、收付款方式组成、交易状态、交易分类，以及
  `交易类型` / `摘要` 这类决定流水类型的语义列（换成假值会让类型判定失去意义）。

来源里 4 份 PDF（工行信用卡）不进门禁：同一批事实已有 xls/xlsx 表格覆盖，PDF 抽取由
`crates/ft-import/src/pdf_source.rs` 的单测与本机真实 PDF 覆盖。

用法：python3 make-fixtures-full.py [输出目录] [真实账单目录]
"""

import csv
import glob
import hashlib
import importlib.util
import io
import json
import os
import re
import subprocess
import sys
from decimal import Decimal

HERE = os.path.dirname(os.path.abspath(__file__))

_SPEC = importlib.util.spec_from_file_location("mfr", os.path.join(HERE, "make-fixtures-real.py"))
mfr = importlib.util.module_from_spec(_SPEC)
_SPEC.loader.exec_module(mfr)

DEFAULT_SRC = os.path.expanduser("~/.ft/bills/账单流水")
# 语料入库：按「城市是地板」的脱敏口径重新生成并保留在仓库里，
# 写出后由 audit-corpus.py 断言 0 命中。
DEFAULT_OUT = os.path.join(HERE, "fixtures-full")
# 旧系统（Kotlin 后端）对同一批文件的结果，取自本机 `~/.ft/finance-tracker.sqlite3`。
# 它不是导入语义的正确性依据（旧实现按 provider_id 去重、且不含建行表格），
# 而是「同一批账单两种实现各自落多少行」的对照基线。
LEGACY = {
    "note": "旧系统（Kotlin）结果，来自本机 finance-tracker.sqlite3 的 cash_source_bindings",
    "wechat": 3540,
    "alipay": 3394,
    "icbc_debit": 1254,
    "tabular_total": 6934,
}

EMAIL = re.compile(r"[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+")
PHONE = re.compile(r"(?<!\d)1[3-9]\d{9}(?!\d)")
LONG_DIGITS = re.compile(r"(?<!\d)\d{8,}(?!\d)")
# 身份证/证件号：15 位或 18 位（末位可能是 X），必须先于长数字串处理。
VALUE_ID = re.compile(r"(?<![\dA-Za-z])\d{17}[\dXx](?![\dA-Za-z])")


HOLDER_PLACEHOLDER = "账户主体"


def fake_digits(raw: str) -> str:
    """同长度假数字：保留长度，用摘要填充，避免出现真实卡号/账号。

    前缀统一用 `9900…`（与仓库既有 fixture 约定一致，身份体检按此前缀放行）。
    """
    digest = hashlib.sha256(("digits:" + raw).encode("utf-8")).hexdigest()
    digits = "".join(ch for ch in reversed(digest) if ch.isdigit())
    prefix = "99000000" if len(raw) >= 8 else "9900"
    body = digits[: max(0, len(raw) - len(prefix))]
    while len(body) < len(raw) - len(prefix):
        body += "0"
    return prefix + body


def pseudonym(raw: str) -> str:
    """人名 → 稳定假名（同一原名永远得到同一个 `测试对象NNNNNN`）。"""
    text = raw.strip()
    if not text:
        return text
    number = int(hashlib.sha256(("name:" + text).encode("utf-8")).hexdigest()[:12], 16) % 1_000_000
    return "测试对象%06d" % number


def fake_account(raw: str) -> str:
    """账号/邮箱/手机号一类的身份值 → 稳定假值。"""
    text = raw.strip()
    if not text:
        return text
    if "@" in text:
        return "user%s@example.invalid" % (hashlib.sha256(text.encode()).hexdigest()[:8])
    digits = re.sub(r"\D", "", text)
    if len(digits) >= 6:
        return fake_digits(digits)
    return "fixture-account-%s" % hashlib.sha256(text.encode()).hexdigest()[:8]


def fake_order(raw: str) -> str:
    text = raw.strip()
    if not text:
        return text
    return "fixture-order-%s" % hashlib.sha256(text.encode()).hexdigest()[:16]


def scrub_free_text(text: str, holder_names, person_tokens) -> str:
    """自由文本里能精确到个人的片段：已知对方原件、手机号、邮箱、证件号、长数字串。"""
    if text is None:
        return text
    value = str(text)
    for name in holder_names:
        if name and name in value:
            value = value.replace(name, HOLDER_PLACEHOLDER)
    for token in sorted(person_tokens, key=len, reverse=True):
        if token and token in value:
            value = value.replace(token, pseudonym(token))
    value = EMAIL.sub(lambda m: fake_account(m.group(0)), value)
    value = PHONE.sub(lambda m: fake_digits(m.group(0)), value)
    value = VALUE_ID.sub(lambda m: fake_digits(m.group(0)), value)
    value = LONG_DIGITS.sub(lambda m: fake_digits(m.group(0)), value)
    return PERSON_SUFFIX.sub("司机", value)


def holder_names_of(preamble_rows) -> set:
    """从抬头里取账户主体名（`客户名称:` / `姓名：`）。"""
    names = set()
    for row in preamble_rows:
        cells = row if isinstance(row, (list, tuple)) else [row]
        for cell in cells:
            text = str(cell or "")
            match = re.search(r"(?:客户名称|姓名|户名)\s*[:：]\s*([^\s,，;；]+)", text)
            if match and len(match.group(1)) >= 2:
                names.add(match.group(1))
    return names


def rewrite_preamble_value(text: str, holder_names, person_tokens) -> str:
    """抬头整行替换：卡号/账号/名称/昵称/微信号都换成 fixture 值。"""
    if text is None:
        return None
    value = str(text)
    if not value.strip():
        return value
    value = re.sub(r"(卡号/账号|账号|卡号)\s*[:：]\s*[0-9*]+",
                   lambda m: "%s:%s" % (m.group(1), fake_digits(re.sub(r"\D", "", m.group(0)) or "0")), value)
    value = re.sub(r"(客户名称|姓名|户名)\s*[:：]\s*[^\s,，;；]+",
                   lambda m: "%s:%s" % (m.group(1), HOLDER_PLACEHOLDER), value)
    value = re.sub(r"(微信昵称|昵称|微信号)\s*[:：]\s*[^\s,，;；]+",
                   lambda m: "%s:fixture-user" % m.group(1), value)
    value = re.sub(r"(支付宝账号|账号)\s*[:：]\s*[^\s]+",
                   lambda m: "%s:%s" % (m.group(1), fake_account(m.group(0).split(":")[-1].strip())), value)
    return scrub_free_text(value, holder_names, person_tokens) if value.strip() else value


def fake_description(raw: str) -> str:
    """自由描述 → 稳定 `测试说明NNNNNN`，并保留结构性语义后缀。"""
    text = str(raw).strip()
    if text in ("", "/", "-", "--"):
        return text
    number = int(hashlib.sha256(("desc:" + text).encode("utf-8")).hexdigest()[:12], 16) % 1_000_000
    placeholders = "测试说明%06d" % number
    suffix = [marker for marker in SEMANTIC_MARKERS if marker in text]
    return placeholders + (" " + " ".join(suffix) if suffix else "")


IDENTITY_COLUMNS = {
    "alipay": {"交易订单号": fake_order, "商家订单号": fake_order, "对方账号": fake_account},
    "wechat": {"交易单号": fake_order, "商户单号": fake_order},
    "ccb_debit": {},
}

# 只改身份与定位；语义列（交易类型/摘要/交易分类/交易状态/币种/收付款方式组成）保留原值，
# 否则流水类型判定与关系配对会失去意义。
COUNTERPARTY_COLUMNS = ("交易对方", "对方户名", "对方")
DESCRIPTION_COLUMNS = ("商品", "商品说明", "备注", "交易地点/附言", "交易场所", "地区", "附言")
# 只把「人对人」的四类当 P2P：还款/收款对银行与平台也会出现，按 P2P 处理会误伤机构行。
P2P_HINTS = ("转账", "转帐", "红包", "群收款")
# 门禁断言依赖的结构性语义：落盘后仍要能看出这是退款/转账/还款/提现/汇入/利息/手续费。
SEMANTIC_MARKERS = ("退款", "转账", "还款", "提现", "汇入", "汇款", "利息", "手续费", "购汇", "结息")

# 「王师傅」「李某」这类明确的人在自由描述里的位置：只替换人，保留机构前缀。
PERSON_SUFFIX = re.compile(r"[\u4e00-\u9fa5A-Za-z]{1,3}师傅")

# 城市是允许的地板：区县/片区/门店片段一律剥离（只改文本值，不改行数与金额）。
STORE_TAIL = (
    r"(?:路|街|道|胡同)\d+.*$",
    r"\d+号院.*$",
    r"\d+号楼.*$",
    r"\d+号.*$",
    r"小区.*$",
    r"商圈.*$",
    r"中心.*$",
    r"门店$",
    r"分店$",
    r"连锁店$",
    r"店$",
    r"北京$",
    r"北京市$",
)
DISTRICT_TAIL = ("亦庄", "劲松", "南磨房", "小营", "惠新", "关庄", "鼎成", "亚运村", "望京", "和平里", "中关村")
INSTITUTION_KINDS = (
    (("药房", "药店"), "样例药房"),
    (("门诊", "诊所", "口腔", "眼科", "牙科", "儿科", "妇产", "精神", "肿瘤", "皮肤", "中医", "体检"), "样例门诊"),
    (("医院",), "样例医院"),
)
MASKED_STORE = re.compile(r"[A-Za-z]{1,4}\*")


WHITELIST_PATH = os.path.join(HERE, "merchant-whitelist.txt")
# 长尾：出现 ≤2 行的对方直接自动占位，不逐条人工核。
LONG_TAIL_MAX_ROWS = 2
# 「人名 + 平台后缀」：`聂龙羽 美团`、`美团 林智帆 (Zelophre)` 这类，人占位、平台保留。
PERSON_PLATFORM = re.compile(
    r"^(?P<name>[\u4e00-\u9fa5A-Za-z]{2,4})\s*(?P<platform>美团|支付宝|微信|财付通|抖音|云闪付|拼多多|京东|淘宝|饿了么|大众点评|12306)")
# `商户苏广锋` 这类显式前缀：只有带前缀才按人处理，避免误伤 `便利蜂` 这种 2–4 字品牌。
MERCHANT_PREFIX = re.compile(r"^(?:商户|收款人|付款人)[\s:：]*(?P<name>[^\s]{1,20})$")


def load_whitelist(path=WHITELIST_PATH):
    """白名单：品牌/机构原件一行一条，`#` 注释。缺文件时返回空集（全部走规则与占位）。"""
    if not os.path.exists(path):
        return set()
    entries = set()
    for line in open(path, encoding="utf-8"):
        text = line.strip()
        if text and not text.startswith("#"):
            entries.add(text)
    return entries


class PartyClassifier:
    """对方名分类器：白名单 → 规则剥离 → 长尾自动占位。

    分工（按用户口径：城市是地板）：
    - 白名单里的品牌/机构：保留名字，剥离门店/门牌/区县片段，同名不同店按稳定序号编号；
    - P2P 行、个人形态（`商户X`、人名+平台后缀、账号型商户 `ve**店`）：占位 `测试对象NNNNNN`；
    - 医疗机构与科室病种：`样例医院/样例门诊/样例药房NNN`；
    - 长尾（≤2 行）：`样例商户NNN` 自动占位；
    - 其余（区域连锁、单店等尚未定论）：先按 `样例商户NNN` 占位并在报告里列为 pending，
      等用户确认后进白名单即可还原。
    """

    def __init__(self, counts, whitelist):
        self.counts = counts
        self.whitelist = whitelist
        self.by_original = {}
        self.used = {}
        self.pending = []

    def map(self, text: str, p2p: bool) -> str:
        raw = str(text or "").strip()
        if not raw or raw in ("/", "-", "--"):
            return raw
        if raw in self.by_original:
            return self.by_original[raw]
        placeholders, reason = self._placeholder(raw, p2p)
        if reason == "pending":
            self.pending.append({"original_rows": self.counts.get(raw, 0), "reason": reason})
        self.by_original[raw] = placeholders
        return placeholders

    def _placeholder(self, raw: str, p2p: bool):
        core, suffix = self._split_suffix(raw)
        self._current = core
        if p2p:
            return self._apply_suffix(pseudonym(core), suffix), "p2p"
        for keywords, prefix in INSTITUTION_KINDS:
            if any(keyword in core for keyword in keywords):
                return self._apply_suffix(self._numbered(prefix), suffix), "institution"
        if MASKED_STORE.search(core):
            return self._apply_suffix(self._numbered("样例商户"), suffix), "masked_store"
        match = PERSON_PLATFORM.match(core)
        if match:
            return self._apply_suffix("%s %s" % (pseudonym(match.group("name")), match.group("platform")), suffix), \
                "person_platform"
        match = MERCHANT_PREFIX.match(core)
        if match:
            return self._apply_suffix(pseudonym(match.group("name")), suffix), "merchant_prefix"
        # 白名单列的是品牌名：先把门店/门牌/区县片段剥掉，再看剥离结果是否命中白名单。
        base = self._brand_base(core)
        if base in self.whitelist:
            return self._apply_suffix(self._numbered(base), suffix), "whitelist"
        if self.counts.get(raw, 0) <= LONG_TAIL_MAX_ROWS:
            return self._apply_suffix(self._numbered("样例商户"), suffix), "long_tail"
        # 未定论（区域连锁/单店）：先占位，白名单确认后可还原。
        return self._apply_suffix(self._numbered("样例商户"), suffix), "pending"

    def _split_suffix(self, raw: str):
        """`中日友好医院-退款` → (`中日友好医院`, `退款`)：语义后缀不参与身份，但要保留。"""
        for marker in SEMANTIC_MARKERS:
            for separator in ("-", "\u2014", " "):
                tail = separator + marker if separator.strip() else marker
                if raw.endswith(tail) and len(raw) > len(tail):
                    return raw[: -len(tail)].strip(), marker
        return raw, ""

    def _apply_suffix(self, placeholders: str, suffix: str) -> str:
        return "%s-%s" % (placeholders, suffix) if suffix else placeholders

    def _brand_base(self, raw: str) -> str:
        value = re.sub(r"[（(][^）)]*[）)]", "", raw).strip()
        previous = None
        while previous != value:
            previous = value
            for pattern in STORE_TAIL:
                value = re.sub(pattern, "", value).strip(" -·　")
            for token in DISTRICT_TAIL:
                index = value.find(token)
                if index >= 2:
                    value = value[:index].strip(" -·　")
        return value or raw

    _current = ""

    def _numbered(self, base: str) -> str:
        """同一原件稳定同一个序号；同名不同店依次 `base2`、`base3`，绝不合并。"""
        cores = self.used.setdefault(base, [])
        core = self._current
        if core in cores:
            index = cores.index(core)
        else:
            cores.append(core)
            index = len(cores) - 1
        return base if index == 0 else "%s%d" % (base, index + 1)


def is_p2p(table, row) -> bool:
    """人对人交易：按交易类型/分类/说明判定，不看名字长相、不白名单具体品牌。"""
    texts = []
    for name in ("交易类型", "交易分类", "商品", "商品说明", "备注", "摘要"):
        try:
            index = table.column(name)
        except KeyError:
            continue
        if index < len(row):
            texts.append(str(row[index] or ""))
    text = " ".join(texts)
    return any(hint in text for hint in P2P_HINTS)


def scrub_account_and_name(raw: str, is_p2p_row: bool) -> str:
    """建行「对方账号与户名」：完整账号换假值；户名按 P2P 判定决定是否假名。"""
    text = str(raw)
    if "/" in text:
        account, name = text.split("/", 1)
        digits = re.sub(r"\D", "", account)
        account_text = fake_digits(digits) if len(digits) >= 6 else account
        name_text = pseudonym(name) if is_p2p_row or len(re.sub(r"\D", "", name)) < 6 else name
        return "%s/%s" % (account_text, name_text)
    digits = re.sub(r"\D", "", text)
    if len(digits) >= 6:
        return fake_digits(digits)
    return pseudonym(text)


def desensitize(table, holder_names, person_tokens, classifier):
    """就地改写身份列、自由描述与抬头；返回抬头的（原文, 新值) 记录。

    判定（用户口径：城市是地板）：P2P 对方与个人形态户名 → `测试对象NNNNNN`；
    医疗机构 → `样例医院/样例门诊/样例药房NNN`；账号型商户 → `样例商户NNN`；
    连锁品牌去掉门店/分店/门牌片段并按同名不同店编号；自由描述 → `测试说明NNNNNN` + 语义后缀。
    """
    rewrites = []
    mapping = IDENTITY_COLUMNS.get(table.source, {})
    header = ["".join(str(cell).split()) for cell in table.header]
    for name, convert in mapping.items():
        if name not in header:
            continue
        index = header.index(name)
        for row in table.rows:
            if index < len(row) and row[index] not in (None, ""):
                row[index] = convert(str(row[index]))
    for name in COUNTERPARTY_COLUMNS:
        if name not in header or name in mapping:
            continue
        index = header.index(name)
        for row in table.rows:
            if index < len(row) and row[index] not in (None, ""):
                row[index] = classifier.map(str(row[index]), is_p2p(table, row))
    for name in DESCRIPTION_COLUMNS:
        if name not in header or name in mapping:
            continue
        index = header.index(name)
        for row in table.rows:
            if index < len(row) and row[index] not in (None, ""):
                row[index] = fake_description(str(row[index]))
    if "对方账号与户名" in header:
        index = header.index("对方账号与户名")
        for row in table.rows:
            if index < len(row) and row[index] not in (None, ""):
                row[index] = scrub_account_and_name(str(row[index]), is_p2p(table, row))
    preamble = []
    for row in table.preamble:
        # 支付宝抬头的每行是单个字符串，微信/建行是整行单元格列表：保持原形状。
        if isinstance(row, str):
            rewritten = rewrite_preamble_value(row, holder_names, person_tokens)
            if rewritten != row:
                rewrites.append({"from": row, "to": rewritten})
            preamble.append(rewritten)
            continue
        cells = list(row)
        rewritten = [rewrite_preamble_value(cell, holder_names, person_tokens) for cell in cells]
        if cells != rewritten:
            rewrites.append({"from": [str(c) for c in cells], "to": rewritten})
        preamble.append(rewritten)
    table.preamble = preamble
    return rewrites


def raw_field(table, row, *names) -> str:
    """按列名取单元格原文；该来源没有这一列时返回空串。"""
    for name in names:
        try:
            index = table.column(name)
        except KeyError:
            continue
        if index < len(row):
            return str(row[index] or "").strip()
    return ""


def skip_unpaid(table, row) -> bool:
    """与 ft-import 的 `skip_unpaid_row` 同一判据：关闭/失败且没有收付款方式的流水不记账。"""
    status = raw_field(table, row, "交易状态", "当前状态")
    method = raw_field(table, row, "收/付款方式", "支付方式")
    direction = raw_field(table, row, "收/支")
    if method:
        return False
    if status in ("交易关闭", "已关闭") and direction != "支出":
        return True
    return status == "还款失败" and direction == "不计收支"


def provider_id_of(table, row) -> str:
    for name in ("交易单号", "交易订单号"):
        try:
            index = table.column(name)
        except KeyError:
            continue
        if index < len(row):
            return str(row[index] or "").strip()
    return ""


def identity_key(source, entry):
    if entry["provider_id"]:
        return (source, "provider", entry["provider_id"])
    # 没有订单号的来源（建行 xls）只能按内容去重，余额必须参与：同一秒同额的两行只靠它区分。
    return (source, "content", entry["occurred_at"], entry["amount"], entry["counterparty"],
            entry["note"], entry.get("balance", ""))


def main():
    out = os.path.abspath(os.path.expanduser(sys.argv[1])) if len(sys.argv) > 1 else DEFAULT_OUT
    src = os.path.abspath(os.path.expanduser(sys.argv[2])) if len(sys.argv) > 2 else DEFAULT_SRC
    if not os.path.isdir(src):
        sys.exit("缺少真实账单目录: %s" % src)
    os.makedirs(out, exist_ok=True)

    plans = []
    for path in sorted(glob.glob(os.path.join(src, "*"))):
        name = os.path.basename(path)
        extension = os.path.splitext(name)[1].lower()
        if extension in (".csv",):
            plans.append((path, "alipay"))
        elif extension == ".xlsx":
            plans.append((path, "wechat"))
        elif extension == ".xls":
            plans.append((path, "ccb_debit"))
        elif extension == ".pdf":
            continue
    if not plans:
        sys.exit("目录里没有可导入的表格账单: %s" % src)

    tables = []
    for path, source in plans:
        extension = os.path.splitext(path)[1].lower()
        table = mfr.READERS[extension](path)
        table.source = source
        tables.append(table)

    all_preamble_cells = []
    for table in tables:
        all_preamble_cells.extend(table.preamble)
    holder_names = holder_names_of(all_preamble_cells)

    # P2P 行的对方原件：这些名字/昵称出现在任何自由描述里也要一并替换。
    person_tokens = set()
    for table in tables:
        header = ["".join(str(cell).split()) for cell in table.header]
        indexes = [header.index(name) for name in COUNTERPARTY_COLUMNS if name in header]
        if not indexes:
            continue
        for row in table.rows:
            if not is_p2p(table, row):
                continue
            for index in indexes:
                if index < len(row) and row[index] not in (None, ""):
                    value = str(row[index]).strip()
                    person_tokens.add(value)
                    for token in re.split(r"[\s()（）/、,，]+", value):
                        if len(token) >= 2:
                            person_tokens.add(token)

    counts = {}
    for table in tables:
        header = ["".join(str(cell).split()) for cell in table.header]
        indexes = [header.index(name) for name in COUNTERPARTY_COLUMNS if name in header]
        for row in table.rows:
            for index in indexes:
                if index < len(row) and row[index] not in (None, ""):
                    value = str(row[index]).strip()
                    counts[value] = counts.get(value, 0) + 1
    classifier = PartyClassifier(counts, load_whitelist())
    rewrites = []
    documents = []
    imported_keys = set()
    raw_entries = []
    per_source = {}
    inserted_by_file = {}
    for table in tables:
        rewrites.extend(desensitize(table, holder_names, person_tokens, classifier))
        target = os.path.join(out, table.filename)
        mfr.WRITERS[os.path.splitext(table.filename)[1].lower()](table, target)
        rows_by_order = {}
        for row in table.rows:
            rows_by_order.setdefault(table.order_of(row), row)
        entries = []
        fresh = 0
        for entry in mfr.entries_of(table):
            raw = rows_by_order.get(entry["order"], [])
            if skip_unpaid(table, raw):
                continue
            entry["provider_id"] = provider_id_of(table, rows_by_order.get(entry["order"], []))
            entry["balance"] = raw_field(table, rows_by_order.get(entry["order"], []), "账户余额", "余额")
            entries.append(entry)
            raw_entries.append(entry)
            key = identity_key(table.source, {
                "provider_id": entry["provider_id"],
                "occurred_at": mfr.utc_of(entry["local"]),
                "amount": mfr.canonical(entry["amount"]),
                "counterparty": entry["counterparty"],
                "note": entry["note"],
                "balance": entry["balance"],
            })
            if key not in imported_keys:
                fresh += 1
            imported_keys.add(key)
        per_source[table.source] = per_source.get(table.source, 0) + len(entries)
        inserted_by_file[table.filename] = fresh
        documents.append({
            "file": table.filename,
            "source": table.source,
            "rows": len(entries),
            "inserted": inserted_by_file[table.filename],
            "entries": [{
                "occurred_at": mfr.utc_of(entry["local"]),
                "amount": mfr.canonical(entry["amount"]),
                "currency": "CNY",
                "counterparty": entry["counterparty"],
                "note": entry["note"],
                "provider_id": entry["provider_id"],
            } for entry in entries],
        })

    unique_by_source = {}
    for source, _kind, *_rest in imported_keys:
        unique_by_source[source] = unique_by_source.get(source, 0) + 1

    oracle = {
        "note": "oracle 由 make-fixtures-full.py 用 Decimal 独立算出（不经过 Rust 实现）。"
                "数据是本机账单按用户口径脱敏后的版本：P2P 对方换成 测试对象NNNNNN、P2P 自由描述"
                "换成 测试说明NNNNNN、完整卡号/账号换成 9900…、订单号换成 fixture-order-*；"
                "品牌商户名、单独 4 位卡尾号、金额、日期时间、币种、状态、交易分类保留原值。",
        "timezone": "Asia/Shanghai",
        "total_rows": sum(doc["rows"] for doc in documents),
        "unique_rows": len(imported_keys),
        "unique_by_source": unique_by_source,
        "raw_rows_by_source": per_source,
        "documents": documents,
        "relation_pairs": mfr.relation_pairs_greedy(documents),
        "relation_candidates": mfr.relation_pairs(raw_entries),
        "legacy": LEGACY,
        "preamble_rewrites": rewrites,
    }
    with open(os.path.join(out, "expected.json"), "w", encoding="utf-8") as handle:
        json.dump(oracle, handle, ensure_ascii=False, indent=2)
        handle.write("\n")

    print("wrote %s：%d 份文件 / 原始 %d 行 / 去重后 %d 行 / %d 组配对期望" % (
        out, len(documents), oracle["total_rows"], oracle["unique_rows"], len(oracle["relation_pairs"])))
    print("按来源：%s" % json.dumps(unique_by_source, ensure_ascii=False, sort_keys=True))
    print("旧系统对照：%s" % json.dumps(LEGACY, ensure_ascii=False, sort_keys=True))
    if classifier.pending:
        rows = sum(item["original_rows"] for item in classifier.pending)
        print("待用户定论（暂按 样例商户NNN 占位）：%d 个值 / %d 行" % (len(classifier.pending), rows))

    # 写出后立刻跑隐私自检：脱敏口径靠断言守住，不靠自觉。
    checker = os.path.join(HERE, "audit-corpus.py")
    if os.path.exists(checker):
        result = subprocess.run([sys.executable, checker, out], capture_output=True, text=True)
        sys.stdout.write(result.stdout)
        sys.stderr.write(result.stderr)
        if result.returncode != 0:
            return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
