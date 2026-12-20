#!/usr/bin/env python3
"""把本机全量账单按「逐格双射」脱敏成入库门禁语料，并独立重算 oracle。

口径（用户定稿，见 `docs/import/cash-import-fixtures.md`）：**城市是地板，比城市更细的一律不许出现**。

脱敏只做一件事：**逐格双射替换**。
- 同一个原始字符串 → 永远同一个占位（跨文件、跨轮次确定）；
- 不同的原始字符串 → 必须得到不同占位（单射）；
- 不做任何跨写法归并：`麦当劳` 与 `北京麦当劳食品有限公司`、`Zelophre` 与
  `美团 林智帆 (Zelophre)` 在原始语料里是两个值，脱敏后仍是两个值。它们「是不是同一个
  对象」由导入链路自己判断（两侧跑同一套代码，判断自然一致）；脱敏替它归并会让两侧永远对不上。

双射之外必须保住「结构特征」，因为导入链路按文字特征分支：
- 决策词原样保留（`退款`、`转账`、`还款`、`提现`、`汇入`、`汇款`、`利息`、`手续费`、
  `购汇`、`结息`、`冲正`、`红包`…）：`crates/ft-import/src/record_type.rs` 的 `classify`
  与 `tabular.rs` 的 `apply_account_transfer` 都按子串判分支，占位丢词就会分叉；
- 平台前缀词保留（`支付宝-`、`微信支付-`、`财付通-`、`云闪付`、`美团 `…）；
- 形态特征保留：是否非空、是否纯数字/纯遮挡（`*`）、是否以 `/` 或 `-` 开头结尾——例如建行
  「对方账号与户名」的户名全是数字/`*` 时 `split_ccb_counterparty` 会保留整格，占位必须
  同样是纯数字/遮挡形态，否则两侧落库的对方不同。

白名单 `merchant-whitelist.txt` 是**单值**语义：一行一个原始值，命中即保留主体名
（门店/路名/号院/铺号剥离后按同名不同店编号：`便利蜂`、`便利蜂2`、`便利蜂3`）。
未命中的落 `样例商户NNN`，医疗机构落 `样例医院/样例门诊/样例药房 + 序号`，P2P 与个人形态
落 `测试对象NNNNNN`。

产物：
- 14 份脱敏账单（文件名保留原样，便于与本机原件对照）；
- `expected.json`：oracle 由本脚本用 Decimal 独立算出（不经过 Rust 实现，也不回填实测输出）；
- `map.json`：原始值 → 占位，按列分开（对方/商品说明/备注/账号/订单号），供差分验收折算。
  它**含原始值**（原名/账号/订单号），只在本机生成、已被 `.gitignore` 排除，绝不入库。

用法：python3 make-fixtures-full.py [输出目录] [真实账单目录]
"""

import glob
import hashlib
import importlib.util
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
# 语料入库：按「城市是地板」的口径重新生成并保留在仓库里，写出后由 audit-corpus.py 断言 0 命中。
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
VALUE_ID = re.compile(r"(?<![\dA-Za-z])\d{17}[\dXx](?![\dA-Za-z])")

HOLDER_PLACEHOLDER = "账户主体"

# 空值形态：保持原样，不进映射表的改写逻辑。
EMPTY_VALUES = ("", "/", "-", "--")

# 决策词：`classify` / `apply_account_transfer` / 关系匹配按子串判分支，占位必须原样保住。
SEMANTIC_TOKENS = (
    "已全额退款", "退款成功", "零钱通取出", "零钱通转出", "购买理财通", "信用卡还款",
    "零钱通存取", "银证转账", "账户存取", "信用借还", "投资理财", "购买理财",
    "零钱提现", "零钱充值", "退款", "退货", "冲正", "转账", "转帐", "转出", "转入",
    "取出", "赎回", "到账", "充值", "提现", "还款", "红包", "基金", "余额宝", "余利宝",
    "理财通", "利息", "结息", "手续费", "年费", "工本费", "购汇", "结汇", "外币",
    "银转证", "证转银", "汇入", "汇款", "入账", "跨行",
)

# 平台前缀词：原值里有就保留，否则来源线索会丢。
PLATFORM_WORDS = (
    "微信支付", "财付通", "支付宝", "云闪付", "京东支付", "网联", "银联", "抖音支付",
    "美团", "京东", "拼多多", "淘宝", "饿了么", "高德", "滴滴", "快手", "抖音",
)
PLATFORM_SEPARATORS = ("-", "—", "－", "　", " ")

# 医疗机构：用户定稿「医院这个不管了，不脱敏了」——整类保留原名（含分店/区县后缀）。
# 代价是「就医地点可定位」重新存在（医院名 = 区县 + 专科方向），已在文档与 README 登记。
MEDICAL_WORDS = ("医院", "门诊", "药房", "药店", "诊所", "口腔", "眼科", "牙科", "儿科", "妇产",
                 "精神", "肿瘤", "皮肤", "中医", "体检", "挂号", "处方", "科室", "卫生院", "保健院")

# 判断遮挡/长尾值是不是商户：命中即 样例商户NNN，否则按个人落 测试对象NNNNNN。
MERCHANT_INDICATORS = (
    "公司", "有限", "集团", "银行", "证券", "基金", "保险", "商城", "平台", "商户", "业务",
    "中心", "超市", "便利店", "便利", "餐厅", "饭店", "餐饮", "咖啡", "茶", "馆", "店",
    "厂", "行", "铺", "商行", "商社", "市场", "生鲜", "药房", "医院", "门诊", "诊所",
    "科技", "网络", "信息", "供应链", "商贸", "贸易", "实业", "投资", "服务", "工作室",
    "铁路", "电信", "电力", "自来水", "交通", "金融", "会员", "卡券", "项目", "理处",
)

# 门店/分店/门牌/商圈片段：只做「单个值内部」的剥离，不产生跨值归并。
STORE_TAIL = (
    r"（[^）]*）", r"\([^)]*\)",
    r"(?:路|街|道|胡同)\d+.*$",
    r"\d+号院.*$", r"\d+号楼.*$", r"\d+号.*$",
    r"小区.*$", r"商圈.*$", r"中心.*$",
    r"\d+层.*$", r"\d+楼.*$",
    r"门店$", r"分店$", r"连锁店$", r"店$",
    r"北京$", r"北京市$",
)
DISTRICT_TAIL = ("亦庄", "劲松", "南磨房", "小营", "惠新", "关庄", "鼎成", "亚运村", "望京",
                 "和平里", "中关村", "世纪村", "时代", "南锣鼓巷", "双井", "国贸")

WHITELIST_PATH = os.path.join(HERE, "merchant-whitelist.txt")
VOCABULARY_PATH = os.path.join(HERE, "semantic-vocabulary.txt")
# 「人名 + 平台后缀」：`聂龙羽 美团` 这类，人占位、平台保留。
PERSON_PLATFORM = re.compile(
    r"^(?P<name>[\u4e00-\u9fa5A-Za-z]{2,4})\s*(?P<platform>美团|支付宝|微信|财付通|抖音|云闪付|拼多多|京东|淘宝|饿了么|大众点评|12306)$")
# `商户苏广锋` 这类显式前缀：只有带前缀才按人处理，避免误伤 `便利蜂` 这种 2–4 字品牌。
MERCHANT_PREFIX = re.compile(r"^(?:商户|收款人|付款人)[\s:：]*(?P<name>[^\s]{1,20})$")

# 只把「人对人」的四类当 P2P：还款/收款对银行与平台也会出现，按 P2P 处理会误伤机构行。
P2P_TYPE_HINTS = ("转账", "转帐", "红包", "群收款")
# 描述列不认「红包」：商户行里的「感谢红包」是营销语，不是人对人转账。
P2P_DESC_HINTS = ("转账", "转帐", "群收款")

# 语义列：本身决定 record_type/状态/方式，默认原样保留；只有出现「比城市更细」的定位或身份片段时才改写。
SEMANTIC_COLUMNS = ("交易类型", "摘要", "交易分类", "交易状态", "当前状态",
                    "收/付款方式", "支付方式")
# 必须整格占位的描述列：来源里这些列最常带门店/地址/医疗机构/人名。
COUNTERPARTY_COLUMNS = ("交易对方", "对方户名", "对方")
DESCRIPTION_COLUMNS = ("商品", "商品说明", "交易地点/附言", "交易场所", "地区", "附言")
REMARK_COLUMNS = ("备注",)
ACCOUNT_COLUMNS = ("对方账号",)
ORDER_COLUMNS = ("交易订单号", "商家订单号", "交易单号", "商户单号")
CCB_CELL = "对方账号与户名"

GROUP_OF_DESCRIPTION = {
    "商品": "商品说明", "商品说明": "商品说明", "交易地点/附言": "商品说明",
    "交易场所": "商品说明", "地区": "商品说明", "附言": "商品说明",
}
GROUP_OF_SEMANTIC = {
    "交易类型": "其他文本", "摘要": "其他文本", "交易分类": "其他文本",
    "交易状态": "其他文本", "当前状态": "其他文本",
    "收/付款方式": "其他文本", "支付方式": "其他文本",
}


def sanitize(text: str) -> str:
    """统一全角/半角空白并去掉表情装饰符；`**` 等可见字符一律保留。"""
    value = str(text).replace("\u3000", " ").replace("\xa0", " ")
    value = re.sub(r"[\U0001F000-\U0001FAFF\u2600-\u27BF\uFE0F]", "", value)
    return re.sub(r"\s+", " ", value).strip()


def split_semantic_suffix(text: str):
    """`中日友好医院-退款` → (`中日友好医院`, `退款`)：语义后缀不参与身份，但要保留。"""
    for marker in SEMANTIC_TOKENS:
        for separator in ("-", "—", " ", ""):
            tail = separator + marker
            if text.endswith(tail) and len(text) > len(tail):
                return text[: -len(tail)].strip(" -—　"), marker
    return text, ""


def split_platform_prefixes(text: str):
    """剥掉开头的平台词（必须跟分隔符），返回 (前缀片段, 余下内容)。"""
    prefixes = []
    value = text
    changed = True
    while changed:
        changed = False
        for word in PLATFORM_WORDS:
            if not value.startswith(word) or len(value) <= len(word):
                continue
            rest = value[len(word):]
            separator = ""
            for candidate in PLATFORM_SEPARATORS:
                if rest.startswith(candidate):
                    separator = candidate
                    break
            if not separator:
                continue
            remainder = rest[len(separator):].strip()
            if not remainder:
                continue
            prefixes.append(word + separator)
            value = remainder
            changed = True
            break
    return prefixes, value


def strip_store_tail(text: str) -> str:
    """剥离门店/门牌/商圈/区县片段：单个值内部的改写，不做跨值归并。"""
    value = text
    previous = None
    while previous != value:
        previous = value
        for pattern in STORE_TAIL:
            value = re.sub(pattern, "", value).strip(" -—·　")
        for token in DISTRICT_TAIL:
            index = value.find(token)
            if index >= 2:
                value = value[:index].strip(" -—·　")
    return value or text


def load_vocabulary(path=VOCABULARY_PATH):
    """语义词表：`交易类型` 里允许原样保留的通用类型词（与审计共用同一份文件）。"""
    if not os.path.exists(path):
        return set()
    return {line.strip() for line in open(path, encoding="utf-8")
            if line.strip() and not line.strip().startswith("#")}


def load_whitelist(path=WHITELIST_PATH):
    """白名单是单值语义：一行一个原始值，`#` 注释。缺文件时返回空集。"""
    if not os.path.exists(path):
        return set()
    return {line.strip() for line in open(path, encoding="utf-8")
            if line.strip() and not line.strip().startswith("#")}


def match_brand(text: str, whitelist):
    """剥离门店片段后按白名单取主体名；返回命中的白名单条目或 None。"""
    stripped = strip_store_tail(text)
    for candidate in (text, stripped):
        if candidate in whitelist:
            return candidate
    matches = [
        entry for entry in whitelist
        if entry and (
            stripped.startswith(entry) or stripped.endswith(entry)
            or (len(entry) >= 3 and entry in stripped)
        )
    ]
    return max(matches, key=len) if matches else None


def tokens_of(text: str):
    """原值里出现的决策词，按 SEMANTIC_TOKENS 的固定顺序保留。"""
    return tuple(token for token in SEMANTIC_TOKENS if token in text)


# 与 audit-corpus.py 的扫描同源：这里判「要不要改写」，那边判「有没有残留」。
DISTRICTS = ("朝阳", "海淀", "东城", "西城", "丰台", "石景山", "通州", "昌平", "大兴", "顺义",
             "房山", "门头沟", "怀柔", "平谷", "密云", "延庆", "亦庄", "劲松", "南磨房", "小营",
             "惠新", "关庄", "鼎成", "亚运村", "望京", "和平里", "中关村")
FOREIGN_CITIES = ("贵阳", "上海", "广州", "深圳", "天津", "杭州", "成都", "武汉", "西安", "南京",
                  "重庆", "苏州", "郑州", "长沙", "青岛", "大连", "厦门", "昆明", "合肥", "福州",
                  "济南", "沈阳", "哈尔滨", "石家庄", "太原", "南昌", "南宁", "兰州", "银川",
                  "西宁", "乌鲁木齐", "呼和浩特", "拉萨", "海口", "长春")
STORE_PATTERN = re.compile(
    r"(?:\d+号院|\d+号楼|小区|商圈|\d+弄|\d+巷|(?:路|街|道|胡同)\d+|路店|街店|门店|分店|连锁店|店$)")
PAREN_PATTERN = re.compile(r"[（(]([^）)]*)[）)]")
ADDRESS_WORDS = ("路", "街", "胡同", "号院", "号楼", "小区", "商圈", "弄", "巷", "店", "院")
MASKED_STORE_PATTERN = re.compile(r"[A-Za-z]{1,4}\*")
BARE_NAME_PATTERN = re.compile(
    r"(?:[\u4e00-\u9fa5A-Za-z]{1,4}师傅|发给[^\s,，;；]{1,20}|转账备注[:：]\s*[^\s,，;；]{1,20})")
COMPANY_WORDS = ("公司", "有限", "集团", "科技", "信息", "技术", "网络", "供应链", "商贸", "贸易",
                 "投资", "银行", "保险", "证券", "分行", "支行")


def violates(text: str) -> bool:
    """是否含「比城市更细」的定位片段或身份片段——命中就必须改写，不命中才允许原样保留。

    `富丽华大酒店-退款` 这类：定位片段在语义后缀之前，所以先剥后缀再判。
    """
    raw = str(text or "")
    if not raw.strip():
        return False
    core, _suffix = split_semantic_suffix(raw)
    for value in {raw, core}:
        if _violates_text(value):
            return True
    return False


def _violates_text(value: str) -> bool:
    if not value.strip():
        return False
    if is_medical(value):
        # 医疗整类保留原名（含分店/区县后缀），不再视为违规。
        return False
    # 公司法定名属于身份，不是定位；`③` 要求抹掉。
    if any(word in value for word in ("公司", "有限", "股份")):
        return True
    if any(word in value for word in MEDICAL_WORDS):
        return True
    for word in DISTRICTS:
        if word in value:
            return True
    for city in FOREIGN_CITIES:
        if city in value and not any(word in value for word in COMPANY_WORDS):
            return True
    if STORE_PATTERN.search(value) or MASKED_STORE_PATTERN.search(value):
        return True
    for inner in PAREN_PATTERN.findall(value):
        if any(word in inner for word in ADDRESS_WORDS):
            return True
    if EMAIL.search(value) or PHONE.search(value) or VALUE_ID.search(value) or LONG_DIGITS.search(value):
        return True
    return False


def is_medical(text: str) -> bool:
    return any(word in str(text) for word in MEDICAL_WORDS)


def merchant_like(text: str) -> bool:
    return any(word in text for word in MERCHANT_INDICATORS)


def is_person_name(text: str) -> bool:
    """2–4 个汉字的裸名（无公司/店类标志）——银行户名里的真实人名就是这种形态。"""
    return bool(re.fullmatch(r"[\u4e00-\u9fa5]{2,4}", text)) and not merchant_like(text)


def digits_or_mask_only(text: str) -> bool:
    return bool(text) and all(ch.isdigit() or ch == "*" for ch in text)


def fake_digits(raw: str) -> str:
    """同长度假数字：保留长度，用摘要填充，避免出现真实卡号/账号。"""
    digest = hashlib.sha256(("digits:" + raw).encode("utf-8")).hexdigest()
    digits = "".join(ch for ch in reversed(digest) if ch.isdigit())
    prefix = "99000000" if len(raw) >= 8 else "9900"
    body = digits[: max(0, len(raw) - len(prefix))]
    while len(body) < len(raw) - len(prefix):
        body += "0"
    return prefix + body


def fake_account(raw: str) -> str:
    text = raw.strip()
    if not text:
        return text
    if "@" in text:
        digest = hashlib.sha256(text.encode()).hexdigest()
        # 字母与数字交错，避免出现 ≥8 位的纯数字串（那是卡号/账号的特征）。
        return "user%sx%s@example.invalid" % (digest[:4], digest[4:8])
    digits = re.sub(r"\D", "", text)
    if len(digits) >= 6:
        return fake_digits(digits)
    if "*" in text or (digits and len(digits) <= 4 and digits == text):
        # 已遮挡的账号、单独 4 位卡尾号：按定论⑥原样保留。
        return text
    return "fixture-account-%s" % hashlib.sha256(text.encode()).hexdigest()[:8]


def fake_order(raw: str) -> str:
    text = raw.strip()
    if not text or text in EMPTY_VALUES:
        return text
    return "fixture-order-%s" % hashlib.sha256(text.encode()).hexdigest()[:16]


class Bijection:
    """逐格双射：原始值 → 占位。先登记规格，再按原值字典序确定性分配编号，最后断言单射。"""

    def __init__(self, whitelist, holder_names=(), person_tokens=()):
        self.whitelist = whitelist
        self.holder_names = set(holder_names)
        self.person_tokens = set(person_tokens)
        self.specs = {}       # 原始值 → 规格
        self.columns = {}     # 列组 → {原始值: 占位}
        self.mapping = {}     # 原始值 → 占位（全局）
        self.stats = {}
        self.pending = set()  # 未进白名单、按 样例商户 落地的原值

    # ---------- 登记 ----------
    def _record(self, value, group):
        self.columns.setdefault(group, {})
        self.columns[group].setdefault(value, None)

    def plan_counterparty(self, value, p2p, group="对方", from_holder=False):
        value = str(value)
        self._record(value, group)
        if value in self.specs or not value or value in EMPTY_VALUES:
            return
        self.specs[value] = self._classify(value, p2p, from_holder)

    def plan_ccb_cell(self, cell, p2p):
        cell = str(cell)
        self._record(cell, "对方")
        if cell in self.specs or not cell:
            return
        if "/" in cell:
            account, name = cell.rsplit("/", 1)
            account, name = account.strip(), name.strip()
            self.plan_counterparty(name, p2p, from_holder=True)
            self.specs[cell] = ("cell", account, name)
        else:
            # 没有账号段：整格就是户名，直接按对方值分类（同一原值得同一占位）。
            self.plan_counterparty(cell, p2p, from_holder=True)

    def plan_semantic(self, value, group, vocabulary=None):
        """语义列与备注：默认原样保留；命中「比城市更细」的定位或身份片段时按对方规则改写。

        `交易类型` 传 `vocabulary`（闭词表）：表外的值一律改写，不靠正则猜哪行是商户名。
        """
        value = str(value)
        self._record(value, group)
        if value in self.specs or not value or value in EMPTY_VALUES:
            return
        if vocabulary is not None and value not in vocabulary:
            self.specs[value] = self._classify(value, False)
        elif violates(value) or has_identity(value, self.holder_names, self.person_tokens):
            self.specs[value] = self._classify(value, False)
        else:
            self.specs[value] = ("identity",)

    def plan_description(self, value, group):
        value = str(value)
        self._record(value, group)
        if value in self.specs or not value or value in EMPTY_VALUES:
            return
        self.specs[value] = ("desc",)

    def plan_remark(self, value, holder_names, person_tokens):
        value = str(value)
        self._record(value, "备注")
        if value in self.specs or not value or value in EMPTY_VALUES:
            return
        # 备注列不参与事实推导（导入取「商品」/「商品说明」/「摘要」）；只有含身份片段时才整格占位。
        self.specs[value] = ("desc",) if has_identity(value, holder_names, person_tokens) else ("identity",)

    def plan_account(self, value):
        value = str(value)
        self._record(value, "账号")
        if value in self.specs or not value or value in EMPTY_VALUES:
            return
        self.specs[value] = ("account",)

    def plan_order(self, value):
        value = str(value)
        self._record(value, "订单号")
        if value in self.specs or not value or value in EMPTY_VALUES:
            return
        self.specs[value] = ("order",)

    def tail_of(self, value, suffix):
        """后缀与决策词都要留在占位里：`样例医院2-退款`、`样例商户3 转账`。"""
        parts = []
        if suffix:
            parts.append("-" + suffix)
        extra = [token for token in tokens_of(value) if token != suffix]
        if extra:
            parts.append(" " + " ".join(extra))
        return "".join(parts)

    def _classify(self, value, p2p, from_holder=False):
        if from_holder and digits_or_mask_only(value):
            # 银行户名全是数字/遮挡时 `split_ccb_counterparty` 会保留整格，占位必须同形态；
            # 其它列没有这个分支，纯数字对方仍按 P2P/商户规则处理。
            return ("masked_digits", value)
        core, suffix = split_semantic_suffix(value)
        prefixes, core = split_platform_prefixes(core)
        prefix = "".join(prefixes)
        if not core:
            return ("identity",)
        if is_medical(value):
            # 整类保留原名：连同 `-退款` 这类后缀一起原样留着。
            return ("identity",)
        if p2p:
            return ("person", prefix, suffix)
        if MERCHANT_PREFIX.match(core) or PERSON_PLATFORM.match(core):
            return ("person", prefix, suffix)
        if "*" in core:
            # 定论⑤：账号型商户（`ve**店`）与遮挡人形一律落 测试对象。
            return ("person", prefix, suffix)
        brand = match_brand(core, self.whitelist)
        if brand:
            return ("numbered", brand, prefix, suffix)
        if from_holder and is_person_name(core):
            # 银行户名里的真实人名（无公司/店类标志的 2–4 字）落 测试对象。
            return ("person", prefix, suffix)
        return ("numbered", "样例商户", prefix, suffix)

    # ---------- 分配 ----------
    def build(self):
        descriptions, people, masked, by_base = [], [], [], {}
        for original, spec in self.specs.items():
            family = spec[0]
            if family == "desc":
                descriptions.append(original)
            elif family == "person":
                people.append(original)
            elif family == "masked_digits":
                masked.append(original)
            elif family == "numbered":
                by_base.setdefault(spec[1], []).append(original)

        descriptions.sort()
        for index, original in enumerate(descriptions, start=1):
            tokens = tokens_of(original)
            placeholder = "测试说明%06d" % index
            if tokens:
                placeholder += " " + " ".join(tokens)
            self._set(original, placeholder, "desc")

        people.sort()
        for index, original in enumerate(people, start=1):
            # 定论⑤：P2P/个人形态落 测试对象NNNNNN——不带平台前缀与语义后缀，
            # 这样同一原值落进描述列时也满足「描述必须是 测试说明/测试对象 + 序号」的断言。
            self._set(original, "测试对象%06d" % index, "person")

        masked.sort()
        for index, original in enumerate(masked, start=1):
            self._set_masked(original, index)

        for base, originals in by_base.items():
            originals.sort()
            bare = base in originals
            next_index = 2 if bare else 1
            for original in originals:
                _, _, prefix, suffix = self.specs[original]
                if bare and original == base:
                    numbered = base
                else:
                    numbered = "%s%d" % (base, next_index)
                    next_index += 1
                placeholder = prefix + numbered + self.tail_of(original, suffix)
                self._set(original, placeholder, "brand" if base != "样例商户" else "merchant")
                if base == "样例商户":
                    self.pending.add(original)

        for original, spec in self.specs.items():
            if spec[0] == "account":
                self._set(original, fake_account(original), "account")
            elif spec[0] == "order":
                self._set(original, fake_order(original), "order")
            elif spec[0] == "identity":
                self._set(original, original, "identity")
        for original, spec in self.specs.items():
            if spec[0] != "cell":
                continue
            _, account, name = spec
            if account:
                account_text = fake_account(account) if account else ""
                self._set(original, "%s/%s" % (account_text, self.mapping.get(name, name)), "cell")
            else:
                self._set(original, self.mapping.get(name, name), "cell")

        self.assert_injective()
        for group, entries in self.columns.items():
            for original in list(entries):
                entries[original] = self.mapping.get(original, original)

    def _set_masked(self, original, index):
        """纯数字/遮挡形态：保留遮挡位，数字位用序号填充，保证不同原值不撞占位。"""
        masked = "".join("*" for ch in original if ch == "*")
        width = max(1, len([ch for ch in original if ch.isdigit()]))
        value = index
        while True:
            placeholder = masked + str(value).zfill(width)
            if placeholder not in self.mapping.values() and placeholder not in self.specs:
                break
            value += 1
        self._set(original, placeholder, "masked_digits")

    def _set(self, original, placeholder, family):
        self.mapping[original] = placeholder
        self.stats[family] = self.stats.get(family, 0) + 1

    def assert_injective(self):
        seen = {}
        for original, placeholder in self.mapping.items():
            other = seen.get(placeholder)
            if other is not None and other != original:
                raise SystemExit("双射失败：占位 %r 被 %r 与 %r 共用" % (placeholder, other, original))
            seen[placeholder] = original

    def placeholder(self, value):
        return self.mapping.get(value, value)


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
            value = value.replace(token, "测试对象")
    value = EMAIL.sub(lambda m: fake_account(m.group(0)), value)
    value = PHONE.sub(lambda m: fake_digits(m.group(0)), value)
    value = VALUE_ID.sub(lambda m: fake_digits(m.group(0)), value)
    value = LONG_DIGITS.sub(lambda m: fake_digits(m.group(0)), value)
    return value


def has_identity(text: str, holder_names, person_tokens) -> bool:
    if EMAIL.search(text) or PHONE.search(text) or VALUE_ID.search(text) or LONG_DIGITS.search(text):
        return True
    if BARE_NAME_PATTERN.search(text):
        return True
    if any(name and name in text for name in holder_names):
        return True
    return any(token and token in text for token in person_tokens)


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


def raw_field(table, row, *names) -> str:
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


def is_p2p(table, row) -> bool:
    """人对人交易：类型/分类/摘要认四类词，描述列只认转账类（商户「感谢红包」不算）。"""
    typed, described = [], []
    for name in ("交易类型", "交易分类", "摘要"):
        try:
            index = table.column(name)
        except KeyError:
            continue
        if index < len(row):
            typed.append(str(row[index] or ""))
    for name in ("商品", "商品说明", "备注"):
        try:
            index = table.column(name)
        except KeyError:
            continue
        if index < len(row):
            described.append(str(row[index] or ""))
    if any(hint in text for text in typed for hint in P2P_TYPE_HINTS):
        return True
    return any(hint in text for text in described for hint in P2P_DESC_HINTS)


def identity_key(source, provider_id, digest, position):
    if provider_id:
        return (source, "provider", provider_id)
    # 语料中的建行文件没有可靠交易号。文件内序号不跨文件使用，重传同一文件才复用位置。
    if source != "ccb_debit":
        raise ValueError("缺少平台交易号")
    return (source, "occurrence", digest, position)


def main():
    out = os.path.abspath(os.path.expanduser(sys.argv[1])) if len(sys.argv) > 1 else DEFAULT_OUT
    src = os.path.abspath(os.path.expanduser(sys.argv[2])) if len(sys.argv) > 2 else DEFAULT_SRC
    if not os.path.isdir(src):
        sys.exit("缺少真实账单目录: %s" % src)
    os.makedirs(out, exist_ok=True)

    plans = []
    for path in sorted(glob.glob(os.path.join(src, "*"))):
        extension = os.path.splitext(path)[1].lower()
        if extension == ".csv":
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

    holder_names = holder_names_of([cell for table in tables for cell in table.preamble])

    # P2P 行的对方原件：这些名字/昵称出现在任何自由描述里也要一并替换。
    person_tokens = set()
    p2p_values = set()
    for table in tables:
        header = ["".join(str(cell).split()) for cell in table.header]
        indexes = [header.index(name) for name in COUNTERPARTY_COLUMNS if name in header]
        for row in table.rows:
            if not is_p2p(table, row):
                continue
            for index in indexes:
                if index < len(row) and row[index] not in (None, ""):
                    value = str(row[index]).strip()
                    p2p_values.add(value)
                    person_tokens.add(value)
                    for token in re.split(r"[\s()（）/、,，]+", value):
                        if len(token) >= 2:
                            person_tokens.add(token)
            if CCB_CELL in header:
                index = header.index(CCB_CELL)
                if index < len(row) and row[index] not in (None, ""):
                    cell = str(row[index]).strip()
                    p2p_values.add(cell.rsplit("/", 1)[-1].strip())

    VOCABULARY = load_vocabulary()
    mapping = Bijection(load_whitelist(), holder_names, person_tokens)

    # 第一遍：登记规格。优先级 对方 > 建行整格 > 描述 > 备注 > 账号 > 订单号。
    for table in tables:
        header = ["".join(str(cell).split()) for cell in table.header]
        for name in COUNTERPARTY_COLUMNS:
            if name not in header:
                continue
            index = header.index(name)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    value = str(row[index]).strip()
                    mapping.plan_counterparty(value, value in p2p_values, from_holder=(name == "对方户名"))
        if CCB_CELL in header:
            index = header.index(CCB_CELL)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    mapping.plan_ccb_cell(str(row[index]).strip(), str(row[index]).rsplit("/", 1)[-1].strip() in p2p_values)
    for table in tables:
        header = ["".join(str(cell).split()) for cell in table.header]
        for name in DESCRIPTION_COLUMNS:
            if name not in header:
                continue
            index = header.index(name)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    mapping.plan_description(str(row[index]).strip(), GROUP_OF_DESCRIPTION[name])
        for name in SEMANTIC_COLUMNS:
            if name not in header:
                continue
            index = header.index(name)
            vocabulary = VOCABULARY if name == "交易类型" else None
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    mapping.plan_semantic(str(row[index]).strip(), GROUP_OF_SEMANTIC[name], vocabulary)
        for name in REMARK_COLUMNS:
            if name not in header:
                continue
            index = header.index(name)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    mapping.plan_semantic(str(row[index]).strip(), "备注")
        for name in ACCOUNT_COLUMNS:
            if name not in header:
                continue
            index = header.index(name)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    mapping.plan_account(str(row[index]).strip())
        for name in ORDER_COLUMNS:
            if name not in header:
                continue
            index = header.index(name)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    mapping.plan_order(str(row[index]).strip())

    for value, spec in list(mapping.specs.items()):
        if spec[0] == "account":
            mapping.mapping[value] = fake_account(value)
        elif spec[0] == "order":
            mapping.mapping[value] = fake_order(value)
    mapping.build()

    rewrites = []
    documents = []
    imported_keys = set()
    batches = []
    per_source = {}
    inserted_by_file = {}

    for table in tables:
        header = ["".join(str(cell).split()) for cell in table.header]
        for name in COUNTERPARTY_COLUMNS:
            if name not in header:
                continue
            index = header.index(name)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    row[index] = mapping.placeholder(str(row[index]).strip())
        if CCB_CELL in header:
            index = header.index(CCB_CELL)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    row[index] = mapping.placeholder(str(row[index]).strip())
        for name in DESCRIPTION_COLUMNS + SEMANTIC_COLUMNS + REMARK_COLUMNS + ACCOUNT_COLUMNS + ORDER_COLUMNS:
            if name not in header:
                continue
            index = header.index(name)
            for row in table.rows:
                if index < len(row) and row[index] not in (None, ""):
                    row[index] = mapping.placeholder(str(row[index]).strip())

        preamble = []
        for row in table.preamble:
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

        target = os.path.join(out, table.filename)
        mfr.WRITERS[os.path.splitext(table.filename)[1].lower()](table, target)
        rows_by_order = {}
        for row in table.rows:
            rows_by_order.setdefault(table.order_of(row), row)
        entries = []
        batch = []
        versions = {}
        with open(target, "rb") as saved:
            file_digest = hashlib.sha256(saved.read()).hexdigest()
        for position, entry in enumerate(mfr.entries_of(table)):
            raw = rows_by_order.get(entry["order"], [])
            if skip_unpaid(table, raw):
                continue
            entry["provider_id"] = provider_id_of(table, raw)
            entry["balance"] = raw_field(table, raw, "账户余额", "余额")
            entries.append(entry)
            batch.append(dict(entry, source=table.source, role=mfr.relation_role(table, table.rows[position]),
                              counterparty=mfr.ccb_counterparty(table.source, entry["counterparty"])))
            key = identity_key(table.source, entry["provider_id"], file_digest, position)
            versions.setdefault(key, set()).add((mfr.utc_of(entry["local"]), mfr.canonical(entry["amount"])))
        # 同一支付宝订单的金额或时间冲突时，整组退出预计流水。
        accepted = {key for key, facts in versions.items()
                    if table.source != "alipay" or len(facts) == 1}
        batches.append(batch)
        fresh = len(accepted - imported_keys)
        imported_keys.update(accepted)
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

    # map.json：原始值 → 占位，按列分开；差分验收按它折算。
    columns = {}
    for group in ("对方", "商品说明", "备注", "账号", "订单号", "其他文本"):
        entries = mapping.columns.get(group, {})
        items = sorted(({"original": original, "placeholder": placeholder}
                        for original, placeholder in entries.items()),
                       key=lambda item: (item["placeholder"], item["original"]))
        columns[group] = {"count": len(items), "entries": items}
    changed = sum(1 for original, placeholder in mapping.mapping.items() if original != placeholder)
    corpus_map = {
        "note": "原始值 → 占位（逐格双射）。同一原始值恒等同一占位；不同原始值不得共用占位。"
                "差分验收按本表把脱敏侧折算回原始侧再逐字段比较。",
        "generator": "make-fixtures-full.py",
        "bijection": {
            "originals": len(mapping.mapping),
            "placeholders": len(set(mapping.mapping.values())),
            "changed": changed,
            "kept_verbatim": len(mapping.mapping) - changed,
            "families": mapping.stats,
        },
        "columns": columns,
    }
    with open(os.path.join(out, "map.json"), "w", encoding="utf-8") as handle:
        json.dump(corpus_map, handle, ensure_ascii=False, indent=2)
        handle.write("\n")

    pairs, candidates = mfr.relation_expectations(batches)
    oracle = {
        "note": "oracle 由 make-fixtures-full.py 用 Decimal 独立算出（不经过 Rust 实现，也不回填实测输出）。"
                "语料是本机账单按「城市是地板」口径逐格双射脱敏后的版本：对方/商品说明/备注/账号/订单号"
                "换成占位，金额、日期时间、币种、收/支、交易分类、交易状态、付款方式组成保持原值。",
        "timezone": "Asia/Shanghai",
        "total_rows": sum(doc["rows"] for doc in documents),
        "unique_rows": len(imported_keys),
        "unique_by_source": unique_by_source,
        "raw_rows_by_source": per_source,
        "documents": documents,
        "relation_pairs": pairs,
        "relation_candidates": candidates,
        "legacy": LEGACY,
        "preamble_rewrites": rewrites,
    }
    with open(os.path.join(out, "expected.json"), "w", encoding="utf-8") as handle:
        json.dump(oracle, handle, ensure_ascii=False, indent=2)
        handle.write("\n")

    print("wrote %s：%d 份文件 / 原始 %d 行 / 去重后 %d 行 / %d 组配对期望" % (
        out, len(documents), oracle["total_rows"], oracle["unique_rows"], len(oracle["relation_pairs"])))
    print("按来源：%s" % json.dumps(unique_by_source, ensure_ascii=False, sort_keys=True))
    print("双射：%d 个原值 → %d 个占位（改写 %d / 原样 %d），分组 %s" % (
        corpus_map["bijection"]["originals"], corpus_map["bijection"]["placeholders"],
        changed, len(mapping.mapping) - changed,
        json.dumps(mapping.stats, ensure_ascii=False, sort_keys=True)))
    if mapping.pending:
        sample = sorted(mapping.pending)[:15]
        print("未进白名单、按 样例商户 落地：%d 个值，例如 %s" % (len(mapping.pending), ", ".join(sample)))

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
