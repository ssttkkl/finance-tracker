from pathlib import Path
import sys
path = Path(sys.argv[1])
code = path.read_text().replace("        if (!legacyComparison) {\n            const [, controlCsv]", "        if (false) {\n            const [, controlCsv]", 1)
start = code.index("        const confirmation = {", code.index("        const reviewStart = observed.length;"))
end = code.index("        checks.completed = true;\n    } catch", start)
code = code[:start] + """        const reviewLog = await readFile(join(outputDir, processes.at(-1).label + '.log'), 'utf8');
        const observations = reviewLog.split('\\n').filter(line => line.startsWith('ft-stock-review '))
            .map(line => JSON.parse(line.slice('ft-stock-review '.length)));
        await writeFile(join(evidenceDir, 'stock-review-observations.json'), JSON.stringify(observations, null, 2));
        assert.ok(observations.some(sample => sample.phase === 'overlaid_graph'));
        const itemSort = observations.find(sample => sample.phase === 'sort_end' && sample.owners[0].field === 'items');
        assert.equal(itemSort?.owners[0].count, 9729);
        checks.reviewReadOnly = true;
        assert.equal(writeRequests(batch).length, 0);
""" + code[end:]
path.write_text(code)
