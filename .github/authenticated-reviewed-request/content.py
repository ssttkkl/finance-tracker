import sys
from pathlib import Path

path = Path(sys.argv[1])
source = path.read_text()
anchor = "            observation.key = incoming.headers['idempotency-key'] ?? null;"
assert source.count(anchor) == 1
path.write_text(source.replace(anchor, anchor + """
            observation.contentLength = incoming.headers['content-length'] ?? null;
            observation.encoding = incoming.headers['content-encoding'] ?? 'identity';"""))
