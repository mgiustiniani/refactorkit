#!/usr/bin/env python3
"""Finalize one fail-closed native receipt for the bounded non-move Kotlin K5 gate."""

from __future__ import annotations

import argparse
import hashlib
import json
import os
from pathlib import Path, PurePath
import platform as host_platform
import re
import subprocess
import xml.etree.ElementTree as ET

from native_kotlin_package_version import package_version, subject_jars


PLATFORMS = {"linux-x86_64", "windows-x86_64", "macos-x86_64", "macos-aarch64"}
REQUIREMENT = Path("docs/requirements/kotlin-k5-bounded-completion.md")
REQUIREMENT_SHA256 = "4807176539f6b3e97d547df46705e5b80593acf6f28e22cffb7f477e88291894"
HISTORICAL_BOUND_REQUIREMENTS = {
    Path("docs/requirements/kotlin-jvm-organize-imports-callables-formatting.md"):
        "0d28daa17f8d1a92097503125b405775d1ff2ff73361e1674b57643bec3c9a6e",
    Path("docs/requirements/kotlin-jvm-change-signature-parameter-rename.md"):
        "632f20fcade6afd49ad5c86be6eede7b6a399db15401684ac75967cda5d8b8e4",
    Path("docs/requirements/kotlin-jvm-bounded-extract-inline.md"):
        "16386a71f2eb579f5f126664f53fba25a775a87f0e680e86ad102146a4b51b77",
    Path("docs/requirements/kotlin-advanced-shapes-and-platform-matrices.md"):
        "5d5960b1e0f90a1f2502b48114179a1a289cc7c09ee144fa4e1933970c5b0238",
}
BOUND_REQUIREMENTS = {
    **HISTORICAL_BOUND_REQUIREMENTS,
    Path("docs/requirements/kotlin-advanced-shapes-and-platform-matrices.md"):
        "f1bcfc0caae53fe130e954fadc2b64eb10ba0ae0f5068bfe192b9784a1e59633",
}
SMOKE_MARKER = (
    "Packaged K5 completion acceptance passed: callable imports, parameter rename, "
    "bounded extract/inline, advanced-shape inventory, and refusal matrices."
)
COMPATIBILITY_SMOKE_MARKER = (
    "Packaged Kotlin acceptance passed: descriptor-exact K2 declaration/constructor reads, private rename, "
    "bidirectional public type/member rename, shared Java/Kotlin add-parameter, and public Kotlin package "
    "move apply/rollback."
)
REQUIRED_SUITES = {
    "org.refactorkit.kotlin.KotlinCompilerDiagnosticsTest": {
        "organizeImportsRefusesCommentAttachedToImportBlock()",
        "organizeImportsRemovesCompilerProvenUnusedTypeAndSortsCrLfBlock()",
        "organizeImportsUsesCounterfactualK2EvidenceForExternalCallables()",
        "organizeImportsRefusesCompilingCallableBindingSubstitution()",
        "organizeImportsRefusesUnmodeledExternalJavaFieldRatherThanRemovingUsedImport()",
        "organizeImportsRefusesUnmodeledEnumAndAliasedPropertyRebound()",
        "organizeImportsRefusesUnmodeledTypeAliasRebound()",
        "organizeImportsUsesSnapshotBoundEditorConfigLayoutForSourceCallables()",
        "organizeImportsRefusesStaleOrUnsupportedProjectStyleWithoutEdits()",
        "overrideFamiliesAreExactAndExcludeSameSignatureUnrelatedMethods()",
        "namedArgumentsResolveToExactOverloadParameterSymbols()",
        "changeSignatureRefusesCompilerProvenExternalOverrideBoundary()",
        "changeSignatureRefusesPreexistingNewNameTokenThatCouldCaptureBindings()",
        "compilerModelsAdvancedKotlinJvmShapesAndRefusesDelegatedPropertiesExplicitly()",
        "boundedExtractAndInlineUseExactCompilerExpressionRangesAndRollback()",
        "extractRefusesWhenInsertedCallDoesNotBindToNewHelper()",
        "extractAndInlineRefuseGeneratedSourceOwnershipWithoutEdits()",
        "extractAndInlineRefuseUnprovenControlAndUsageShapesWithoutEdits()",
    },
    "org.refactorkit.jvm.KotlinJavaPublicTypeRenamePlannerTest": {
        "kotlinParameterRenameUpdatesOverrideNamedArgumentsAndPreservesJavaCaller()",
        "publicKotlinParameterRenameRequiresExternalConsumerApproval()",
    },
    "org.refactorkit.jvm.KotlinMoveDeclarationDiagnosticsRouteTest": {
        "kotlinChangeSignatureUsesLazyMixedOperationDiagnostics()",
    },
    "org.refactorkit.kotlin.KotlinLanguageAdapterTest": {
        "descriptorPromotesBoundedCompilerReadsAndPrivateTypeRenameProposalOnly()",
    },
    "org.refactorkit.kotlin.KotlinJvmBuildModelTest": {
        "androidAndCompilerPluginFacetsRemainSeparateFailClosedCapabilityCases()",
        "unsupportedKotlinPlatformFailsClosed()",
    },
}
SUBJECT_FILES = {
    Path(".github/workflows/ci.yml"),
    REQUIREMENT,
    REQUIREMENT.with_suffix(REQUIREMENT.suffix + ".sha256"),
    *BOUND_REQUIREMENTS.keys(),
    Path("docs/requirements/java-cli-command-catalog-k5-capability-projection-change.md"),
    Path("docs/requirements/kotlin-cli-change-signature-mode-compatibility.md"),
    Path("docs/requirements/kotlin-k5-bounded-completion-approved-change-001.md"),
    Path("docs/requirements/kotlin-k5-bounded-completion-approved-change-002.md"),
    Path("docs/requirements/kotlin-k5-bounded-completion-approved-change-003.md"),
    Path("docs/requirements/kotlin-k5-bounded-completion-approved-change-004.md"),
    Path("docs/requirements/kotlin-k5-bounded-completion-approved-change-005.md"),
    Path("docs/requirements/kotlin-jvm-change-signature-parameter-rename-approved-change-011.md"),
    Path("docs/requirements/kotlin-jvm-change-signature-parameter-rename-approved-change-012.md"),
    Path("docs/requirements/kotlin-jvm-change-signature-parameter-rename-approved-change-013.md"),
    Path("docs/requirements/evidence/v0.7.0-k5-completion-pre-native-audit-285da48-fail-f03763afc912473399ac0872bb1268bfe618bf92bfd7100391821d8778607ce2.md"),
    Path("docs/requirements/evidence/v0.7.0-k5-completion-pre-native-audit-probes-ddeb32e82c77471e3585f227efb109dd81e2abdbdb61dc1e1247ad7056bb9be1.py"),
    Path("docs/requirements/evidence/v0.7.0-k5-completion-adversarial-tests-only-red-b66166ffd37e5027b127bc450abd4c27feefeb3de635073f1a11d9a25b62cf6d.log"),
    Path("docs/requirements/evidence/v0.7.0-k5-completion-adversarial-22-case-green-5ab69dbb96130a003ac61ba66621cabe6afd7e283bfe33a2380c310ece67958e.log"),
    Path("docs/requirements/evidence/v0.7.0-k5-pre-native-audit-ce65175-fail-48f3815f314ddb88c41aaf0300972bcc55766eef68a5bec0c61241798c92203e.md"),
    Path("docs/requirements/evidence/probe-k5-enum-rebound-4cee58ffb423157eaaca28ecfeb531342f82d2a599ad4937b0664a30f2b07de9.py"),
    Path("docs/requirements/evidence/probe-k5-organize-alias-property-enum-bcd83f9abc979141657f4095fb7d17b24980351a831cd1fcb426c7fd73de81d0.py"),
    Path("docs/requirements/evidence/probe-k5-custom-generated-param-ce9b281e84e3e9e7d3fabf3ffd52a38cef347f3b35778e43b55d2f41eed76351.py"),
    Path("docs/requirements/evidence/probe-k5-maven-allopen-34807117871815749ef9d9e06165c83341614b9453d95e85560eec4e1d7f4735.py"),
    Path("docs/requirements/evidence/v0.7.0-k5-completion-second-audit-23-case-green-07516d18391337648be2f27e0ef85a25c265b2d4ef1708489c1ed4d1394ea926.log"),
    Path("docs/requirements/evidence/v0.7.0-k5-pre-native-audit-a8822c2-fail-d1dee7d777b99817192d8f039c7b2a0e5dbeef092861f8f471232286acb43d2e.md"),
    Path("docs/requirements/evidence/probe-a8822-organize-typealias-rebound-4d6ed84ac2de2a1d5d55b14bfacf90b9634b5bd99e62f5a5b6f3355a41139f93.py"),
    Path("docs/requirements/evidence/probe-a8822-maven-xplugin-valid-apply-231462b891ce4611f7a62121d6373ab21f33fc6dc4c953c337a58d0212f9c16e.py"),
    Path("docs/requirements/evidence/v0.7.0-k5-completion-typealias-xplugin-24-case-green-33f640f4015c6b0555febeea3a9be0c135e0e9c0887f8447c7f5cfa182f92c8e.log"),
    Path("docs/requirements/evidence/v0.7.0-k5-pre-native-audit-e0ffc26-fail-956bcf46f9d0292500df189b681c128beecb2051d6cf3f2653178744cac723f6.md"),
    Path("docs/requirements/evidence/probe-e0ffc26-nested-alias-parameter-rebound-11f3829105fd4b22d2dce129117ab72cbe3cff85b227e23e5f40e573cac28e78.py"),
    Path("docs/requirements/evidence/probe-e0ffc26-nested-alias-parameter-rebound-output-a9a36fe03f1024f3d946633fd88e2c62ca2625e22ce836e85f28466e231ee6b9.json"),
    Path("docs/requirements/evidence/probe-e0ffc26-stdlib-nested-alias-rebound-23ece4aa9ae54c9e5ba8738f05bf2112c0e82d0605399b976cd89fb875403883.py"),
    Path("docs/requirements/evidence/probe-e0ffc26-stdlib-nested-alias-rebound-output-e8c2b201735f00f540e5ab23f4200d8d5c70c9cc9bb852dec6a73b9c0324a0f3.json"),
    Path("docs/requirements/evidence/v0.7.0-k5-completion-nested-typealias-24-case-green-1a14d85b2fc7c2c14cdcd2332b18896a2dac41c48cbf23ffd46968e12f6e5459.log"),
    Path("docs/requirements/managed-apply-diagnostics-gate-selector-k5-change.md"),
    Path("docs/requirements/managed-apply-diagnostics-gate-selector-k5-change-signature-change.md"),
    Path("docs/kotlin-adapter.md"),
    Path("docs/releases/v0.7.0-k5-bounded-completion-acceptance.md"),
    Path("docs/releases/v0.7.0-support-matrix.md"),
    Path("features/java-cli-command-catalog.feature"),
    Path("features/managed-apply-diagnostics-gate-selector.feature"),
    Path("modules/refactorkit-java/src/main/kotlin/org/refactorkit/java/JavaProjectScanner.kt"),
    Path("modules/refactorkit-java/src/main/kotlin/org/refactorkit/java/MavenEffectiveReactorBuilder.kt"),
    Path("modules/refactorkit-kotlin/src/main/java/org/refactorkit/kotlin/bridge/KotlinCompilerBridgeMain.java"),
    Path("modules/refactorkit-kotlin/src/main/java/org/refactorkit/kotlin/bridge/KotlinCompilerCallableSignatureExtractor.java"),
    Path("modules/refactorkit-kotlin/src/main/java/org/refactorkit/kotlin/bridge/KotlinCompilerSymbolExtractor.java"),
    Path("modules/refactorkit-kotlin/src/main/java/org/refactorkit/kotlin/bridge/KotlinCompilerUsageExtractor.java"),
    Path("modules/refactorkit-kotlin/src/main/kotlin/org/refactorkit/kotlin/KotlinChangeSignaturePlanner.kt"),
    Path("modules/refactorkit-kotlin/src/main/kotlin/org/refactorkit/kotlin/KotlinCompilerDiagnostics.kt"),
    Path("modules/refactorkit-kotlin/src/main/kotlin/org/refactorkit/kotlin/KotlinExtractMethodPlanner.kt"),
    Path("modules/refactorkit-kotlin/src/main/kotlin/org/refactorkit/kotlin/KotlinInlineMethodPlanner.kt"),
    Path("modules/refactorkit-kotlin/src/main/kotlin/org/refactorkit/kotlin/KotlinJvmBuildModel.kt"),
    Path("modules/refactorkit-kotlin/src/main/kotlin/org/refactorkit/kotlin/KotlinLanguageAdapter.kt"),
    Path("modules/refactorkit-kotlin/src/main/kotlin/org/refactorkit/kotlin/KotlinOrganizeImportsPlanner.kt"),
    Path("modules/refactorkit-kotlin/src/test/kotlin/org/refactorkit/kotlin/KotlinCompilerDiagnosticsTest.kt"),
    Path("modules/refactorkit-kotlin/src/test/kotlin/org/refactorkit/kotlin/KotlinJvmBuildModelTest.kt"),
    Path("modules/refactorkit-kotlin/src/test/kotlin/org/refactorkit/kotlin/KotlinLanguageAdapterTest.kt"),
    Path("modules/refactorkit-jvm/src/main/kotlin/org/refactorkit/jvm/KotlinJvmChangeSignaturePlanner.kt"),
    Path("modules/refactorkit-jvm/src/main/kotlin/org/refactorkit/jvm/ManagedApplyDiagnosticsGateSelector.kt"),
    Path("modules/refactorkit-jvm/src/test/kotlin/org/refactorkit/jvm/KotlinJavaPublicTypeRenamePlannerTest.kt"),
    Path("modules/refactorkit-jvm/src/test/kotlin/org/refactorkit/jvm/KotlinMoveDeclarationDiagnosticsRouteTest.kt"),
    Path("modules/refactorkit-jvm/src/test/kotlin/org/refactorkit/jvm/manageddiagnostics/ManagedApplyDiagnosticsGateSelectorSteps.kt"),
    Path("modules/refactorkit-cli/src/main/kotlin/org/refactorkit/cli/RefactorKitCli.kt"),
    Path("modules/refactorkit-cli/src/test/kotlin/org/refactorkit/cli/reqjavaclicatalog001/JavaCliCommandCatalogCucumberTest.kt"),
    Path("modules/refactorkit-cli/src/test/kotlin/org/refactorkit/cli/reqjavaclicatalog001/JavaCliCommandCatalogSteps.kt"),
    Path("modules/refactorkit-cli/src/test/kotlin/org/refactorkit/cli/reqjavaclicatalog002/JavaCliCommandCatalogV2CucumberTest.kt"),
    Path("modules/refactorkit-cli/src/test/kotlin/org/refactorkit/cli/reqjavaclicatalog002/JavaCliCommandCatalogV2Steps.kt"),
    Path("modules/refactorkit-cli/src/test/resources/org/refactorkit/cli/reqjavaclicatalog001/capabilities-k5-candidate-a8cc8f03c496.json"),
    Path("modules/refactorkit-cli/src/test/resources/org/refactorkit/cli/reqjavaclicatalog001/help-k5-candidate-56d503763b94.txt"),
    Path("modules/refactorkit-daemon/src/main/kotlin/org/refactorkit/daemon/DaemonSession.kt"),
    Path("modules/refactorkit-mcp/src/main/kotlin/org/refactorkit/mcp/McpSession.kt"),
    Path("scripts/smoke-packaged-k5-completion.py"),
    Path("scripts/smoke-packaged-kotlin.py"),
    Path("scripts/finalize-native-k5-completion.py"),
    Path("scripts/test-finalize-native-k5-completion.py"),
}
REQUIRED_JARS = {
    f"refactorkit-{module}-0.7.0.jar"
    for module in ("core", "java", "kotlin", "jvm", "daemon", "mcp", "cli")
}


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def validate_bound_requirements(repository: Path, version: str) -> dict[Path, str]:
    bound = BOUND_REQUIREMENTS if version == "0.8.0" else HISTORICAL_BOUND_REQUIREMENTS
    for relative, expected in bound.items():
        path = repository / relative
        if not path.is_file() or sha256(path) != expected:
            raise ValueError(f"bound K5 completion requirement is missing or drifted: {relative}")
    return bound


def detected_platform() -> str:
    system = {"linux": "linux", "windows": "windows", "darwin": "macos"}.get(
        host_platform.system().lower()
    )
    machine = host_platform.machine().lower()
    architecture = (
        "x86_64" if machine in {"x86_64", "amd64"}
        else "aarch64" if machine in {"aarch64", "arm64"}
        else None
    )
    if system is None or architecture is None:
        raise ValueError(f"unsupported qualification host: {host_platform.system()}/{machine}")
    return f"{system}-{architecture}"


def exact_java_version(java: Path, label: str) -> str:
    result = subprocess.run([str(java), "-version"], text=True, capture_output=True, check=True)
    text = (result.stderr + result.stdout).strip()
    if (re.search(r'^openjdk version "21\.0\.11"', text, re.MULTILINE) is None or
            re.search(r'\bbuild 21\.0\.11\+10(?:-LTS)?\b', text) is None):
        raise ValueError(f"{label} is not exact qualified JDK 21.0.11+10: {text}")
    return text


def parse_count(root: ET.Element, field: str, report: Path) -> int:
    try:
        value = int(root.attrib.get(field, ""))
    except ValueError as problem:
        raise ValueError(f"invalid JUnit {field} in {report}") from problem
    if value < 0:
        raise ValueError(f"negative JUnit {field} in {report}")
    return value


def valid_checksum_record(fields: list[str], requirement: PurePath = REQUIREMENT) -> bool:
    return len(fields) == 2 and fields[0] == REQUIREMENT_SHA256 and fields[1] == requirement.as_posix()


def validate_smoke(path: Path, marker: str, label: str) -> None:
    lines = [line for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]
    if not lines or lines.count(marker) != 1 or lines[-1] != marker:
        raise ValueError(f"{label} lacks one terminal exact marker")
    if any("::error" in line or "Traceback" in line for line in lines):
        raise ValueError(f"{label} contains failure evidence")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--platform", required=True)
    parser.add_argument("--revision", required=True)
    parser.add_argument("--smoke-log", type=Path, required=True)
    parser.add_argument("--compatibility-smoke-log", type=Path, required=True)
    parser.add_argument("--report-root", type=Path, required=True)
    parser.add_argument("--package-root", type=Path, required=True)
    parser.add_argument("--package-version-from-source", action="store_true")
    parser.add_argument("--repository-root", type=Path, default=Path("."))
    parser.add_argument("--output", type=Path, required=True)
    options = parser.parse_args()
    repository = options.repository_root.resolve()

    if options.platform not in PLATFORMS:
        raise ValueError(f"unsupported qualification platform: {options.platform}")
    actual_platform = detected_platform()
    if options.platform != actual_platform:
        raise ValueError(f"qualification platform mismatch: declared {options.platform}, host is {actual_platform}")
    if re.fullmatch(r"[0-9a-f]{40}", options.revision) is None:
        raise ValueError("revision must be an exact 40-character lowercase Git SHA")
    current_revision = subprocess.run(
        ["git", "-C", str(repository), "rev-parse", "HEAD"], check=True, text=True, capture_output=True,
    ).stdout.strip()
    if current_revision != options.revision:
        raise ValueError(f"revision mismatch: expected {options.revision}, checkout is {current_revision}")
    revision_line = subprocess.run(
        ["git", "-C", str(repository), "rev-list", "--parents", "-n", "1", current_revision],
        check=True, text=True, capture_output=True,
    ).stdout.strip().split()
    if len(revision_line) != 2:
        raise ValueError("qualification revision must be one exact non-merge source commit")
    status = subprocess.run(
        ["git", "-C", str(repository), "status", "--porcelain", "--untracked-files=all"],
        check=True, text=True, capture_output=True,
    ).stdout.strip()
    if status:
        raise ValueError("tracked or untracked checkout is dirty; receipt cannot bind uncommitted input")
    subprocess.run(["git", "-C", str(repository), "diff", "--check", "HEAD"], check=True, capture_output=True)

    requirement = repository / REQUIREMENT
    checksum = requirement.with_suffix(requirement.suffix + ".sha256")
    if not requirement.is_file() or sha256(requirement) != REQUIREMENT_SHA256:
        raise ValueError("sealed K5 completion requirement is missing or drifted")
    if not checksum.is_file() or not valid_checksum_record(checksum.read_text(encoding="utf-8").strip().split()):
        raise ValueError("sealed K5 completion checksum record is invalid")
    version = package_version(repository, options.package_version_from_source)
    bound = validate_bound_requirements(repository, version)

    validate_smoke(options.smoke_log, SMOKE_MARKER, "packaged K5 completion smoke")
    validate_smoke(
        options.compatibility_smoke_log, COMPATIBILITY_SMOKE_MARKER,
        "packaged Kotlin compatibility smoke",
    )

    reports = sorted(options.report_root.glob("*/build/test-results/test/TEST-*.xml"))
    if len(reports) != len(REQUIRED_SUITES):
        raise ValueError(f"expected exactly {len(REQUIRED_SUITES)} focused reports, found {len(reports)}")
    suites: dict[str, dict[str, object]] = {}
    for report in reports:
        root = ET.parse(report).getroot()
        suite = root.attrib.get("name", "")
        required = REQUIRED_SUITES.get(suite)
        if required is None or suite in suites:
            raise ValueError(f"unexpected or duplicate focused suite: {suite}")
        counts = {field: parse_count(root, field, report) for field in ("tests", "skipped", "failures", "errors")}
        if counts != {"tests": len(required), "skipped": 0, "failures": 0, "errors": 0}:
            raise ValueError(f"focused K5 completion suite is incomplete: {suite}: {counts}")
        cases = [case.attrib.get("name", "") for case in root.findall("testcase")]
        if len(cases) != len(set(cases)) or set(cases) != required:
            raise ValueError(f"focused K5 completion cases differ from oracle: {suite}: {sorted(cases)}")
        suites[suite] = {
            "requiredTests": sorted(required), "counts": counts,
            "report": report.as_posix(), "reportSha256": sha256(report),
        }

    java_name = "java.exe" if os.name == "nt" else "java"
    java_home = os.environ.get("JAVA_HOME", "")
    if not java_home:
        raise ValueError("JAVA_HOME is required")
    host_java = Path(java_home).resolve() / "bin" / java_name
    if not host_java.is_file():
        raise ValueError("qualification host Java is missing")
    host_version = exact_java_version(host_java, "qualification host Java")
    package_root = options.package_root.resolve()
    embedded_java = package_root / "runtime/bin" / java_name
    launcher_suffix = ".bat" if os.name == "nt" else ""
    for launcher in ("refactorkit", "refactorkit-daemon", "refactorkit-mcp"):
        if not (package_root / "bin" / f"{launcher}{launcher_suffix}").is_file():
            raise ValueError(f"packaged launcher is missing: {launcher}")
    if not embedded_java.is_file():
        raise ValueError("embedded package Java is missing")
    embedded_version = exact_java_version(embedded_java, "embedded Java")
    jars = subject_jars(
        package_root, REQUIRED_JARS, version, options.package_version_from_source,
        "required packaged K5 subject jars are missing",
    )

    missing = sorted(str(path) for path in SUBJECT_FILES if not (repository / path).is_file())
    if missing:
        raise ValueError(f"K5 completion subject files are missing: {missing}")
    subject_hashes = {path.as_posix(): sha256(repository / path) for path in sorted(SUBJECT_FILES)}
    output = options.output.resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    receipt = {
        "schemaVersion": 1,
        "scope": f"v{version}-k5-bounded-completion",
        "status": "PASSED",
        "revision": current_revision,
        "platform": options.platform,
        "detectedPlatform": actual_platform,
        "requirement": {
            "path": REQUIREMENT.as_posix(), "sha256": REQUIREMENT_SHA256,
            "checksumRecordSha256": sha256(checksum),
            "bound": {path.as_posix(): digest for path, digest in bound.items()},
        },
        "junit": {"totalRequiredTests": sum(map(len, REQUIRED_SUITES.values())), "suites": suites},
        "packagedSmokeSha256": sha256(options.smoke_log),
        "packagedCompatibilitySmokeSha256": sha256(options.compatibility_smoke_log),
        "packagedSubjectJarSha256": {name: sha256(path) for name, path in jars.items()},
        "subjectFileSha256": subject_hashes,
        "host": {
            "system": host_platform.system(), "machine": host_platform.machine(),
            "javaVersionOutput": host_version, "javaSha256": sha256(host_java),
        },
        "embeddedRuntime": {"versionOutput": embedded_version, "javaSha256": sha256(embedded_java)},
        "boundaries": [
            "Callable/type import removal is isolated-counterfactual K2 only; unmodeled raw fields, enum entries, property aliases, and direct/nested typealiases refuse.",
            "Change signature is parameter-name-only across exact source families; pre-existing new-name tokens refuse.",
            "Extract/inline is one zero-input integer expression shape with exact helper-call binding and non-generated ownership only.",
            "Advanced shapes are read-only facts; delegated/platform/plugin/generated/framework cases remain refused.",
            "No general Kotlin support, whole-repository CI, installed asset, SBOM, signing, or release claim.",
        ],
    }
    output.write_text(json.dumps(receipt, indent=2, sort_keys=True) + "\n", encoding="utf-8")
    print(f"Finalized K5 completion native receipt: {output}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
