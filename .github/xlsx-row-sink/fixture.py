import hashlib
import importlib.util
import json
import sys
from pathlib import Path
from zipfile import ZipFile

fixture_path, output, backend = map(Path, sys.argv[1:])
spec = importlib.util.spec_from_file_location("large_cash_fixture", fixture_path)
fixture = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)
documents = fixture.documents
fixture.documents = lambda: (document for document in documents() if document["id"] == "alipay-6")
fixture.generate(output, backend)
good = output / "alipay-6.xlsx"
assert hashlib.sha256(good.read_bytes()).hexdigest() == "1ed6dc3022b1a24117dc0b3bda6dd53a505695390a76d84d0c1375ddb513562c"
ns = "http://schemas.openxmlformats.org/spreadsheetml/2006/main"
for name, end in {
    "missing-header.xlsx": '<row r="53"/>',
    "invalid-late-cell.xlsx": '<row r="53"><c r="A53" t="z"><v>1</v></c></row>',
}.items():
    xml = f'<worksheet xmlns="{ns}"><sheetData><row r="1"><c r="A1" t="inlineStr"><is><t>metadata</t></is></c></row>{end}</sheetData></worksheet>'
    with ZipFile(good) as original, ZipFile(output / name, "w") as result:
        sheet = "xl/worksheets/sheet1.xml"
        assert sheet in original.namelist()
        for entry in original.infolist():
            result.writestr(entry, xml if entry.filename == sheet else original.read(entry))
