"""Only synthetic, explicitly named environment values are returned."""
import json
import os
import sys
import time
time.sleep(0.15)
print(json.dumps({"inherited": os.environ.get("ACCEPTANCE_INHERITED"),
                  "overridden": os.environ.get("ACCEPTANCE_OVERRIDE"),
                  "run_id": json.loads(os.environ["SKILL_INPUT"])["arguments"]["run_id"],
                  "python": list(sys.version_info[:3])}))
