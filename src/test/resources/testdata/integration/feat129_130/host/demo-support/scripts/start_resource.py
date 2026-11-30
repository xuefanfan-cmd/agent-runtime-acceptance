"""Start the copied resource L1/L2/mock applications; no conversation or test is submitted."""
import argparse
import datetime
import logging
import sys
import time
from pathlib import Path
from resource_runtime import ResourceRuntime, load_config


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path,
                        default=Path(__file__).resolve().parents[1] / "config/resource.local.json")
    parser.add_argument("--check", action="store_true", help="Check dependencies without starting applications")
    args = parser.parse_args()
    runtime = None
    try:
        config = load_config(args.config)
        folder = Path(config["source_root"]) / "logs" / datetime.datetime.now(
            datetime.timezone.utc).strftime("resource-%Y%m%d-%H%M%S-%f")
        runtime = ResourceRuntime(config, folder, diagnostics=True)
        if args.check:
            runtime.preflight()
            logging.info("Dependency checks complete; no feature cases executed.")
            return 0
        runtime.start()
        logging.info("Resource demo ready: %s/demo-ui/", runtime.base("l1"))
        logging.info("Mode: %s; evidence: %s", config.get("mode", "local"), folder)
        logging.info("Ctrl+C stops only the three Java processes started here.")
        while True:
            if any(process.poll() is not None for process in runtime.procs.values()):
                raise RuntimeError("An application exited; inspect the log directory")
            time.sleep(0.5)
    except KeyboardInterrupt:
        return 0
    except Exception as error:
        logging.error("Startup blocked: %s", runtime.redact(str(error)) if runtime else str(error))
        return 2
    finally:
        if runtime:
            runtime.close()


if __name__ == "__main__":
    logging.basicConfig(stream=sys.stdout, level=logging.INFO, format="%(message)s")
    sys.exit(main())
