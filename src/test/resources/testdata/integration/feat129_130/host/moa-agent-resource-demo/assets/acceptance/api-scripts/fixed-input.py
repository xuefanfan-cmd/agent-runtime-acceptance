"""Fixed deployed input-contract probe; stdout is exactly one JSON object."""
import json
import os
import time
time.sleep(0.1)  # Give the independent process observer a bounded sampling window.
print(json.dumps({"snapshot": json.loads(os.environ["SKILL_INPUT"])}, ensure_ascii=False))
