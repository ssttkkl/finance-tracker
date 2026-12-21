"""用标准中文字体生成测试账单，测试环境需安装 pypdf[crypto]。"""
import io
from pypdf import PdfWriter
from pypdf.generic import DictionaryObject, NameObject, DecodedStreamObject, ArrayObject, NumberObject

CREDIT = ["中国工商银行信用卡历史明细（电子版）",
          "入账日期交易卡号收支交易币种交易金额入账币种入账金额账户余额对方户名对方账号摘要交易场所",
          "2025-01-0110:00:010000000000000101借人民币70.07人民币70.07-70.07消费小店"]
DEBIT = ["中国工商银行借记账户历史明细（电子版）",
         "交易日期账号储种序号币种钞汇摘要地区收入/支出金额余额对方户名对方账号渠道",
         "2025-02-0111:00:010000000000000000201活期00000人民币钞银联入账0001+12,345.6713,345.67小店0000****0301网上银行"]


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
