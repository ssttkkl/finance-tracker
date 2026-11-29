import re
import sys
from pathlib import Path

before, after = [Path(arg) / "FinanceTracker-business-domain.mjs" for arg in sys.argv[1:]]
getter = r"function get_pythonLowerCase\(\) \{(.*?)\n\}"
original, = re.findall(getter, before.read_text(), re.S)
candidate, = re.findall(getter, after.read_text(), re.S)
assert "getPropertyCallableRef" in original
assert "getPropertyCallableRef" not in candidate
assert "get_value_" in candidate
