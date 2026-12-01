import sys
from pathlib import Path

path = Path(sys.argv[1]) / "node_modules/finance-tracker-cli/lib/ledger-snapshot.mjs"
text = path.read_text()
start = """        return readPlaintext ? readText(storageSlot, part) : walk(storageSlot, part, null);"""
replacement = """        if (!readPlaintext) return walk(storageSlot, part, null);
        trace('diagnostic_section_read_start', descriptor.bytes);
        const value = readText(storageSlot, part);
        trace('diagnostic_section_read_end', descriptor.bytes);
        return value;"""
assert text.count(start) == 1
text = text.replace(start, replacement)
start = """    function verifySections(slot, m) {
        requireSectionBlockCount(slot, m);
        for (const d of m.sections) {
            if (d.name !== 'binding_index') walkSection(slot, m, d, false);
        }
    }"""
assert text.count(start) == 1
replacement = """    function verifySections(slot, m) {
        trace('diagnostic_authority_start');
        requireSectionBlockCount(slot, m);
        for (const d of m.sections) {
            if (d.name !== 'binding_index') walkSection(slot, m, d, false);
        }
        trace('diagnostic_authority_end');
    }"""
text = text.replace(start, replacement)
start = """        validateNames(sections);
        return savepoint(() => {"""
assert text.count(start) == 1
text = text.replace(start, """        validateNames(sections);
        trace('diagnostic_publication_start');
        const published = savepoint(() => {""")
start = """            clearPrefix(blocksPrefix(slot));
            return true;
        });
    }"""
assert text.count(start) == 1
replacement = """            clearPrefix(blocksPrefix(slot));
            return true;
        });
        trace('diagnostic_publication_end');
        return published;
    }"""
text = text.replace(start, replacement)
path.write_text(text)
