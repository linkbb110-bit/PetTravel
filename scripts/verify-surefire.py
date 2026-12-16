"""Fail delivery verification when required test suites did not run."""

from pathlib import Path
from sys import argv
from xml.etree import ElementTree


REQUIRED_CONTAINER_SUITES = {
    "com.nfu.pettravel.migration.RouteSessionMysqlMigrationTest": 11,
    "com.nfu.pettravel.service.ExternalRedisMysqlInventoryIntegrationTest": 4,
    "com.nfu.pettravel.service.OrderPaymentDeadlineMysqlRedisIntegrationTest": 26,
    "com.nfu.pettravel.service.SessionBookingMysqlRedisIntegrationTest": 46,
    "com.nfu.pettravel.ai.agent.AgentMigrationTest": 1,
    "com.nfu.pettravel.ai.agent.AgentProposalMysqlTest": 2,
    "com.nfu.pettravel.ai.assistant.AssistantMysqlTest": 3,
    "com.nfu.pettravel.ai.knowledge.managed.KnowledgeCatalogMysqlTest": 2,
    "com.nfu.pettravel.ai.knowledge.managed.KnowledgeIndexContainersTest": 5,
    "com.nfu.pettravel.ai.knowledge.managed.QdrantKnowledgeStoreTest": 1,
    "com.nfu.pettravel.support.SupportTicketMigrationTest": 1,
    "com.nfu.pettravel.ops.OperationsMigrationTest": 1,
    "com.nfu.pettravel.member.MemberMigrationTest": 1,
    "com.nfu.pettravel.service.GatewayPaymentMysqlRedisIntegrationTest": 29,
}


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

    if totals["tests"] < 394:
        raise SystemExit("The PET-AI-009 baseline must remain covered.")

    for name, minimum in REQUIRED_CONTAINER_SUITES.items():
        reports = [suite for suite in suites if suite.get("name") == name]
        if len(reports) != 1 or int(reports[0].get("tests", "0")) < minimum:
            raise SystemExit(f"Expected at least {minimum} real container cases in {name}.")
        print(f"{name.rsplit('.', 1)[-1]}: {reports[0].get('tests')} executed.")


if __name__ == "__main__":
    main(Path(argv[1]) if len(argv) > 1 else Path("target/surefire-reports"))
