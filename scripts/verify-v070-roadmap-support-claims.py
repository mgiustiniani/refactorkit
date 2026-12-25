#!/usr/bin/env python3
"""Fail closed when the v0.7.0 support projection outruns its open roadmap rows."""

from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

from qualification_temurin import ACTIVE_TEMURIN_21

OPEN_PLAN_ROWS = {
    "kotlin-depth": "- [ ] Move declaration/file/package with import and Java interoperability updates.",
    "typescript-advanced": "- [ ] Source-file relocation using exact `getEditsForFileRename` authority,",
    "maven-module-depth": "- [ ] Continue Java change-signature, move/package/module, extract/inline and",
    "maven-module-ownership": "- [ ] Add transactional Java ownership migration across Maven reactor modules",
    "maven-module-native": "- [ ] Qualify module rename/move next using multi-module Maven fixtures and",
    "release-sbom": "- [ ] Publish support matrix, limitations, migration notes, checksums, SPDX SBOMs,",
    "release-evidence": "- [ ] Produce one versioned release evidence manifest joining repository/tag/full",
}

CLOSED_PLAN_ROWS = {
    "kotlin-support": "- [x] Publish qualified Kotlin/JDK/Gradle/Maven support rows and license/SBOM",
    "kotlin-identity": "- [x] Model JVM binary names, Kotlin source declarations and callable/property",
    "shared-jvm-identity": "- [x] Establish cross-language Java/Kotlin declaration and reference identity for",
    "kotlin-capability-boundaries": "- [x] Keep Kotlin/JVM, Kotlin Multiplatform, Android, generated code, compiler",
    "kotlin-build-spi": "- [x] Validate the Build Model SPI against Kotlin so any remaining Java/Maven",
    "persistent-jvm-state": "- [x] Continue from the snapshot-keyed normalized JDT cache to finer persistent",
    "shared-refresh-orchestration": "- [x] Continue targeted extraction of shared workspace-refresh lifecycle, apply,",
}

REQUIRED_SUPPORT_CLAIMS = {
    "snapshot": "Status: active `0.7.0-SNAPSHOT` qualification ledger.",
    "projection-boundary": "does not close K5, T5, J1, I1, or the release as a whole.",
    "generic-native-boundary": "Historical generic native acceptance does not qualify an operation-specific row.",
    "kotlin-boundary": "General Kotlin managed support and every unchecked K5 operation remain unqualified.",
    "typescript-boundary": "All nine unchecked T5 advanced-operation rows remain unqualified.",
    "module-boundary": "Packaged/native/cross-platform module rename or move and general Maven-module authority remain unqualified.",
    "recipe-boundary": "Recipe evidence is operation-specific; no generic or advanced migration-recipe authority is claimed.",
    "sbom-boundary": "SBOM workflow wiring is configured, but final SPDX assets, attestations, publication, and downloaded-asset verification remain unqualified.",
    "move-class-native-boundary": "Native evidence state is explicit and uniform; no row was qualified before independent review.",
}

REQUIRED_NATIVE_WORKFLOW_TOKENS = {
    "dedicated-job": "maven-move-class-native:",
    "exact-head-checkout": "ref: ${{ github.event.pull_request.head.sha || github.sha }}",
    "public-cli-task": ":modules:refactorkit-cli:packagedMavenMoveClassAuthorityTest",
    "complete-matrix-task": ":modules:refactorkit-cli:packagedMavenMoveClassAuthorityMatrixTest",
    "revision-bound-finalizer": "scripts/finalize-native-maven-move-class-authority.py",
    "always-upload": "Upload Maven move-class native qualification (${{ matrix.platform }})",
}

K1_NATIVE_JOB_MARKER = "  k1-k2-shared-foundations-native:"
REQUIRED_K1_NATIVE_WORKFLOW_TOKENS = {
    "exact-source-head-checkout": "ref: ${{ github.event.pull_request.head.sha || github.sha }}",
    "exact-source-head-receipt": '"--revision", "${{ github.event.pull_request.head.sha || github.sha }}"',
    "linux-host": "platform: linux-x86_64",
    "windows-host": "platform: windows-x86_64",
    "macos-intel-host": "platform: macos-x86_64",
    "macos-arm-host": "platform: macos-aarch64",
    "revision-bound-finalizer": "scripts/finalize-native-k1-k2-shared-foundations.py",
    "always-upload": "if: always()",
}

PROHIBITED_SUPPORT_CLAIMS = (
    "REQ-013 is still `@absent`",
    "candidate REQ-013",
    "all four Maven move-class native rows are qualified",
    "broad Maven module rename support",
    "general Kotlin managed support is qualified",
    "T5 advanced operations are qualified",
)


JDK_21_QUALIFICATION_JOBS = (
    "build",
    "maven-move-class-native",
    "cross-platform-runtime",
    "k1-k2-shared-foundations-native",
    "k5-move-next-native",
    "k5-bounded-completion-native",
)
HISTORICAL_TEMURIN_2111 = "21.0.11+10.0.LTS"


def setup_java_steps(job_body: str) -> list[str]:
    return [
        step for step in re.split(r"^      - ", job_body, flags=re.MULTILINE)[1:]
        if re.search(r"^(?: {8})?uses: actions/setup-java@[^\s]+", step, re.MULTILINE)
    ]


def temurin_exact_pins(steps: list[str], version: str) -> int:
    return sum(
        bool(re.search(r"^          distribution: temurin[ \t]*$", step, re.MULTILINE))
        and bool(re.search(rf"^          java-version: '{re.escape(version)}'[ \t]*$", step, re.MULTILINE))
        for step in steps
    )


def verify_qualification_jdk_pins(workflow: str, failures: list[str]) -> tuple[int, int]:
    # CI's repository-owned workflow also has non-qualification jobs that may
    # use setup-java. Their pins cannot substitute for a missing required pin.
    job_section = workflow.partition("\njobs:\n")[2]
    entries = re.split(r"^  ([a-zA-Z_][a-zA-Z0-9_-]*):[ \t]*$", job_section, flags=re.MULTILINE)
    jobs = dict(zip(entries[1::2], entries[2::2]))
    required = JDK_21_QUALIFICATION_JOBS
    if "cli-c-regression" in jobs or "scripts/ci-cli-regression.sh remainder" in workflow:
        required += ("cli-c-regression",)
    if "packaged-follow-up" in jobs:
        required += ("packaged-follow-up",)
    steps_by_job = {job: setup_java_steps(body) for job, body in jobs.items()}
    pins_by_job = {job: temurin_exact_pins(steps, ACTIVE_TEMURIN_21) for job, steps in steps_by_job.items()}
    for job in required:
        pins = pins_by_job.get(job, 0)
        if pins != 1:
            failures.append(f"CI job {job} must have exactly one setup-java Temurin {ACTIVE_TEMURIN_21} pin, found {pins}")
        elif sum(bool(re.search(r"""^          java-version: ['"]?21(?=[.+'"-]|[ \t]*$)""",
                                step, re.MULTILINE)) for step in steps_by_job[job]) != 1:
            failures.append(f"CI job {job} has an additional JDK 21 setup-java step outside the qualification pin")
    historical_pin_count = sum(temurin_exact_pins(steps, HISTORICAL_TEMURIN_2111) for steps in steps_by_job.values())
    return sum(pins_by_job.values()), historical_pin_count


def verify(repository_root: Path) -> dict[str, object]:
    plan_path = repository_root / "docs/releases/v0.7.0-plan.md"
    support_path = repository_root / "docs/releases/v0.7.0-support-matrix.md"
    workflow_path = repository_root / ".github/workflows/ci.yml"
    plan = plan_path.read_text(encoding="utf-8")
    support = support_path.read_text(encoding="utf-8")
    workflow = workflow_path.read_text(encoding="utf-8")
    failures: list[str] = []

    for name, row in OPEN_PLAN_ROWS.items():
        if row not in plan:
            failures.append(f"roadmap row is no longer explicitly open: {name}")
    for name, row in CLOSED_PLAN_ROWS.items():
        if row not in plan:
            failures.append(f"qualified roadmap row is not explicitly closed: {name}")

    for name, claim in REQUIRED_SUPPORT_CLAIMS.items():
        if claim not in support:
            failures.append(f"support boundary is missing: {name}")

    for claim in PROHIBITED_SUPPORT_CLAIMS:
        if claim in support:
            failures.append(f"support projection contains prohibited claim: {claim}")

    for name, token in REQUIRED_NATIVE_WORKFLOW_TOKENS.items():
        if token not in workflow:
            failures.append(f"dedicated native workflow token is missing: {name}")

    # Historical native acceptance and prospective workflow selection have distinct authority.
    interim_scope = bool(re.search(r"^  qualification-scope:[ \t]*$", workflow, re.MULTILINE))
    prospective_scope = "INTERIM_LINUX" if interim_scope else "HISTORICAL_MULTIHOST"
    prospective_platforms: list[str] = []
    k1_tokens = {
        name: token for name, token in REQUIRED_K1_NATIVE_WORKFLOW_TOKENS.items()
        if not interim_scope or name not in {"windows-host", "macos-intel-host", "macos-arm-host"}
    }
    k1_native_workflow = ""
    if K1_NATIVE_JOB_MARKER not in workflow:
        failures.append("dedicated K1/K2 native workflow job is missing")
    else:
        # Adjacent K5 jobs must not satisfy a missing K1/K2 identity token.
        k1_native_workflow = re.split(
            r"^  [a-zA-Z_][a-zA-Z0-9_-]*:[ \t]*$",
            workflow.split(K1_NATIVE_JOB_MARKER, 1)[1],
            maxsplit=1,
            flags=re.MULTILINE,
        )[0]
        for name, token in k1_tokens.items():
            if token not in k1_native_workflow:
                failures.append(f"dedicated K1/K2 native workflow token is missing: {name}")
        matrix = re.search(
            r"^      matrix:\n(?P<body>.*?)(?=^    runs-on:)",
            k1_native_workflow, re.MULTILINE | re.DOTALL,
        )
        matrix_body = matrix.group("body") if matrix else ""
        prospective_platforms = re.findall(r"^            platform: ([a-z0-9_-]+)$", matrix_body, re.MULTILINE)
        if interim_scope:
            admitted_matrix = (
                "        include:\n"
                "          - os: ubuntu-24.04\n"
                "            platform: linux-x86_64\n"
                "            gradle: ./gradlew\n"
            )
            if matrix_body != admitted_matrix:
                failures.append("interim K1/K2 qualification matrix must select only linux-x86_64")
            if not re.search(r"^    needs: qualification-scope$", k1_native_workflow, re.MULTILINE):
                failures.append("interim K1/K2 job must depend on qualification-scope")
            if re.search(r"^    (?:if|continue-on-error):", k1_native_workflow, re.MULTILINE):
                failures.append("interim K1/K2 job must not override prerequisite or failure semantics")

    native_states = re.findall(
        r"^\| (?:Linux|Windows|macOS) \| [^|]+ \| public-CLI REQ-001 plus "
        r"packaged-production 13-ID/31-case matrix \| `([^`]+)` \|$",
        support,
        flags=re.MULTILINE,
    )
    if len(native_states) != 4 or len(set(native_states)) != 1:
        failures.append(
            "Maven move-class native ledger must contain four rows in one uniform state; "
            f"observed {native_states}"
        )
    native_state = native_states[0] if len(native_states) == 4 and len(set(native_states)) == 1 else "INVALID"
    allowed_states = {"CONFIGURED_UNOBSERVED", "PASS_REVIEW_PENDING", "PASSED"}
    if native_state not in allowed_states:
        failures.append(f"Maven move-class native ledger has unsupported state: {native_state}")
    native_parent_rows_open = (
        "- [ ] Prove semantic preview, one-transaction apply, exact post-apply diagnostics," in plan
        or "- [ ] Prove the remaining authority/refusal shapes through separately scoped" in plan
    )
    if native_parent_rows_open and native_state == "PASSED":
        failures.append("native rows cannot be PASSED while either P0 native parent row is open")
    if not native_parent_rows_open and native_state != "PASSED":
        failures.append("closed P0 native parent rows require all four native rows to be PASSED")

    exact_jdk_count, historical_pin_count = verify_qualification_jdk_pins(workflow, failures)
    if "java-version: '21.0.11+9'" in workflow:
        failures.append("CI contains unavailable setup-java version 21.0.11+9")

    result: dict[str, object] = {
        "schemaVersion": 1,
        "status": "PASSED" if not failures else "FAILED",
        "openRoadmapRowsVerified": sorted(OPEN_PLAN_ROWS),
        "closedRoadmapRowsVerified": sorted(CLOSED_PLAN_ROWS),
        "supportBoundariesVerified": sorted(REQUIRED_SUPPORT_CLAIMS),
        "nativeWorkflowTokensVerified": sorted(REQUIRED_NATIVE_WORKFLOW_TOKENS),
        "k1NativeWorkflowTokensVerified": sorted(k1_tokens),
        "prospectiveK1HostScope": prospective_scope,
        "prospectiveK1Platforms": prospective_platforms,
        "nativeRows": len(native_states),
        "nativeEvidenceState": native_state,
        "nativeParentRowsOpen": native_parent_rows_open,
        "qualificationTemurinVersion": ACTIVE_TEMURIN_21,
        "exactQualificationTemurinPins": exact_jdk_count,
        "exactTemurin2111Pins": historical_pin_count,
        "failures": failures,
    }
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--repository-root",
        type=Path,
        default=Path(__file__).resolve().parents[1],
    )
    parser.add_argument("--output", type=Path)
    args = parser.parse_args()

    result = verify(args.repository_root.resolve())
    rendered = json.dumps(result, indent=2, sort_keys=True) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(rendered, encoding="utf-8")
    sys.stdout.write(rendered)
    return 0 if result["status"] == "PASSED" else 1


if __name__ == "__main__":
    raise SystemExit(main())
