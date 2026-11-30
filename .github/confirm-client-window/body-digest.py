"""Record the exact synthetic POST digest at the existing loopback proxy."""
import sys
from pathlib import Path

path = Path(sys.argv[1])
source = path.read_text()


def replace(anchor, replacement):
    global source
    assert source.count(anchor) == 1, anchor
    source = source.replace(anchor, replacement)


replace("import { execFile }", "import { createHash } from 'node:crypto';\nimport { execFile }")
replace("        incoming.on('data', chunk => { observation.bytes += chunk.length; });\n"
        "        incoming.on('end', () => note('client_body_complete', { bytes: observation.bytes }));",
        """        const digest = confirm ? createHash('sha256') : null;
        incoming.on('data', chunk => {
            observation.bytes += chunk.length;
            digest?.update(chunk);
        });
        incoming.on('end', () => {
            if (digest) observation.sha256 = digest.digest('hex');
            note('client_body_complete', { bytes: observation.bytes });
        });""")
path.write_text(source)
