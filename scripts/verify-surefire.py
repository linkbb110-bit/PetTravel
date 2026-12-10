"""Fail delivery verification when tests or the Docker inventory suite did not run."""

from pathlib import Path
from sys import argv
from xml.etree import ElementTree


def main(report_dir: Path) -> None:
    report_files = sorted(report_dir.glob("TEST-*.xml"))
    if not report_files:
        raise SystemExit(f"No Surefire reports in {report_dir}")

    suites = [ElementTree.parse(path).getroot() for path in report_files]
    totals = {key: sum(int(suite.get(key, "0")) for suite in suites)
              for key in ("tests", "failures", "errors", "skipped")}
    print("Full suite:", ", ".join(f"{key}={value}" for key, value in totals.items()))
    if totals["tests"] < 1 or any(totals[key] for key in ("failures", "errors", "skipped")):
        raise SystemExit("Expected a nonempty suite with no failures, errors or skips.")

    docker_suite = [suite for suite in suites if suite.get("name") ==
                    "com.nfu.pettravel.service.ExternalRedisMysqlInventoryIntegrationTest"]
    if len(docker_suite) != 1 or int(docker_suite[0].get("tests", "0")) < 4:
        raise SystemExit("Expected at least four real MySQL/Redis test cases.")
    print(f"Real MySQL/Redis suite: {docker_suite[0].get('tests')} executed.")


if __name__ == "__main__":
    main(Path(argv[1]) if len(argv) > 1 else Path("target/surefire-reports"))
