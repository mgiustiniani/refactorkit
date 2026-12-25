"""Temurin identity required by the active qualification workflow."""

import re

ACTIVE_TEMURIN_21 = "21.0.13.1+2"


def verified_embedded_identity(release: str, version_output: str) -> str:
    release_version = ACTIVE_TEMURIN_21.split("+", 1)[0]
    if f'JAVA_VERSION="{release_version}"' not in release.splitlines():
        raise ValueError(f"embedded runtime release must identify Java {release_version}")
    expected_build = f"Temurin-{ACTIVE_TEMURIN_21}"
    if not re.search(rf"\b{re.escape(expected_build)}(?=\s|$)", version_output):
        raise ValueError(f"embedded runtime must report the {expected_build} build")
    return f"temurin/{ACTIVE_TEMURIN_21}"
