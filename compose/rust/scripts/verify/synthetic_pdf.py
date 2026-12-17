"""用标准中文字体生成测试账单，测试环境需安装 pypdf[crypto]。"""
import io
from pypdf import PdfWriter
from pypdf.generic import DictionaryObject, NameObject, DecodedStreamObject, ArrayObject, NumberObject

CREDIT = ["中国工商银行信用卡历史明细（电子版）",
          "入账日期交易卡号收支交易币种交易金额入账币种入账金额账户余额对方户名对方账号摘要交易场所",
          "2024-11-1918:32:245276610034020851借人民币41.76人民币41.76-41.76消费小店"]
DEBIT = ["中国工商银行借记账户历史明细（电子版）",
         "交易日期账号储种序号币种钞汇摘要地区收入/支出金额余额对方户名对方账号渠道",
         "2026-08-0612:34:241614020101021984636活期00000人民币钞银联入账1614+28,579.2829,945.14小店6236****0523网上银行"]


def statement(lines, password=None, algorithm="AES-128"):
    def obj(**fields):
        return DictionaryObject({NameObject("/"+k): v for k, v in fields.items()})

    writer = PdfWriter()
    page = writer.add_blank_page(width=1200, height=800)
    font = obj(Type=NameObject("/Font"), Subtype=NameObject("/Type0"),
               BaseFont=NameObject("/STSong-Light"), Encoding=NameObject("/UniGB-UCS2-H"),
               DescendantFonts=ArrayObject([obj(Type=NameObject("/Font"), Subtype=NameObject("/CIDFontType0"),
                   BaseFont=NameObject("/STSong-Light"), DW=NumberObject(1000))]))
    page[NameObject("/Resources")] = obj(Font=obj(F=font))
    stream = DecodedStreamObject()
    stream.set_data("".join(f"BT /F 12 Tf 10 {740-i*20} Td <{s.encode('utf-16-be').hex()}> Tj ET\n"
                            for i,s in enumerate(lines)).encode())
    page[NameObject("/Contents")] = writer._add_object(stream)
    if password:
        writer.encrypt(password, "test-owner", algorithm=algorithm)
    out = io.BytesIO()
    writer.write(out)
    return out.getvalue()
