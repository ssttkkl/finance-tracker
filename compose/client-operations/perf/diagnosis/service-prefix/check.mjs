import assert from 'node:assert/strict';
import { readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';

const [original, evidence] = process.argv.slice(2);
const load = path => JSON.parse(readFileSync(path, 'utf8'));
const report = load(join(evidence, 'large-details.json'));
assert.equal(report.checks.diagnosticPrefixCompleted, true);
assert.equal(report.checks.controls.cancelled, true);
assert.equal(report.checks.controls.recovered, true);
assert.deepEqual(report.fixture.files.map(({file, sha256}) => ({file, sha256})), load(join(original, 'official-files.json')));

const observed = report.requestReports.flatMap(({label, requests, errors}) => {
    assert.deepEqual(errors, [], label);
    return requests.map(({route, status, requestDecodedBytes, responseDecodedBytes}) =>
        ({label, route, status, requestDecodedBytes, responseDecodedBytes}));
});
// Poll count depends on worker scheduling. Preserve both first and terminal status forms.
function collapsePolls(rows) {
    return rows.filter((item, index) => {
        const previous = rows[index - 1];
        return !previous || item.route !== 'status' || JSON.stringify(previous) !== JSON.stringify(item);
    });
}
const originalRequests = load(join(original, 'official-prefix.json'));
const observedShape = collapsePolls(observed);
const originalShape = collapsePolls(originalRequests);
const normalizeLabels = rows => rows.map(row => ({...row, label: row.label.replace(/^\d+-/, '')}));
const compared = { originalRequests: originalRequests.length, observedRequests: observed.length,
    originalShape: normalizeLabels(originalShape), observedShape: normalizeLabels(observedShape),
    originalArchiveSha: '0b08dd034c2d4ca9bf3ba3e6aa06e32441daf5cbcea661b5dd69bcb6ab5e93d5',
    observedArchiveSha: report.packageSha256,
    originalTransportSha: '363026aef00d7146ef0fe42d52369e4b534edb02e72dafc8c901ea3e23dcaafb',
    observedTransportSha: report.installedTransport.sha256,
};
writeFileSync(join(evidence, 'shape-check.json'), JSON.stringify(compared, null, 2));
assert.deepEqual(compared.observedShape, compared.originalShape);
assert.equal(compared.observedTransportSha, compared.originalTransportSha);
