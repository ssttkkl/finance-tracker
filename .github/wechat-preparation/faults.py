from pathlib import Path
import re
import sys
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

fixture = Path(sys.argv[1])
out = Path(sys.argv[2])
out.mkdir()
sheet = 'xl/worksheets/sheet1.xml'
strings = 'xl/sharedStrings.xml'
book = 'xl/workbook.xml'
rels = 'xl/_rels/workbook.xml.rels'
info = '[Content_Types].xml'
with ZipFile(fixture) as z:
    contents = {name: z.read(name).decode() for name in z.namelist()}

def modified(name, entries={}, *, remove=(), extra={}, late=()):
    with ZipFile(out / (name + '.xlsx'), 'w') as z:
        def write(path, content):
            entry = ZipInfo(path, (2000, 1, 1, 0, 0, 0))
            entry.compress_type = ZIP_DEFLATED
            z.writestr(entry, content)

        for path, content in contents.items():
            if path not in remove and path not in late:
                write(path, entries.get(path, content))
        for path in late:
            write(path, entries.get(path, contents[path]))
        for path, content in extra.items():
            write(path, content)

body = contents[sheet]
old, = re.findall(r'<c r="I821".*?</c>', body)
modified('late-invalid-value', {sheet: body.replace(old, old[:-4].replace('t="inlineStr"', 't="z"') + '</c>')})
modified('late-unreadable-provider', {sheet: body.replace(old, '<c r="I821" t="inlineStr"><is><t>/</t></is></c>')})
modified('late-shared-bad-index', {sheet: body.replace(old, '<c r="I821" t="s"><v>9999999</v></c>')}, late=(strings,))
modified('shared-part-last', late=(strings,))
metadata = contents[strings]
found, = re.findall(r'共\s*[\d,]+\s*笔', metadata)
bad_count = metadata.replace(found, '共99999999999999笔')
modified('bad-metadata', {strings: bad_count})
modified('bad-tail-and-metadata', {strings: bad_count,
    sheet: body.replace(old, '<c r="I821" t="s"><v>9999999</v></c>')})
modified('row-limit', {sheet: body.replace('r="821"', 'r="200001"').replace('821"', '200001"')})
alt_sheet = 'xl/worksheets/sheet2.xml'
new_book = contents[book].replace('</sheets>', '<sheet name="Other" sheetId="2" r:id="rId999"/></sheets>')
new_rels = contents[rels].replace('</Relationships>',
      '<Relationship Id="rId999" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet2.xml"/></Relationships>')
new_info = contents[info].replace('</Types>',
      '<Override PartName="/xl/worksheets/sheet2.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>')
modified('two-sheets', {book:new_book, rels:new_rels, info:new_info},extra={alt_sheet:body})
modified('inactive-malformed-sheet', {book:new_book, rels:new_rels, info:new_info},extra={alt_sheet:body[:-8]})
