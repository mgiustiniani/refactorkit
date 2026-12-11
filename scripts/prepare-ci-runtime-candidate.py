#!/usr/bin/env python3
"""Verify and stage a CI runtime without rebuilding its candidate archive."""

import argparse
import hashlib
import importlib.util
import os
from pathlib import Path
import re
import stat
import sys
import tempfile
import zipfile


def load(name, filename):
    spec = importlib.util.spec_from_file_location(name, filename)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def direct(path):
    path = path.absolute()
    if path != path.resolve() or any(item.is_symlink() for item in (path, *path.parents)):
        raise ValueError('candidate handoff path is an alias or symbolic link')
    return path


def verify_inputs(archive, checksum, expected, verifier):
    if not re.fullmatch(r'[0-9a-f]{64}', expected):
        raise ValueError('candidate job digest is invalid')
    verifier.verify_checksum(archive, checksum)
    if digest(archive) != expected:
        raise ValueError('candidate does not match the producing job digest')


def verify_permissions(archive, root, source_tree=False):
    with zipfile.ZipFile(archive) as source:
        for entry in source.infolist():
            if not entry.is_dir():
                path = root.joinpath(*Path(entry.filename).parts[1:])
                actual = stat.S_IMODE(path.stat().st_mode)
                expected = (entry.external_attr >> 16) & 0o777
                if source_tree and expected & 0o111 and not actual & stat.S_IXUSR:
                    raise ValueError('candidate source executable is not owner-executable')
                if not source_tree and actual != expected:
                    raise ValueError('qualified runtime permissions differ from the candidate')


def run(archive, checksum, expected, destination, verify_only, source_tree):
    scripts = Path(__file__).resolve().parent
    verifier = load('rk_ci_archive', scripts / 'verify-runtime-archive.py')
    sbom = load('rk_ci_payload', scripts / 'qualify-sbom-producer.py')
    archive, checksum, destination = map(direct, (archive, checksum, destination))
    verify_inputs(archive, checksum, expected, verifier)
    members = sbom.archive_members(archive)
    if verify_only:
        if sbom.payload_members(destination / 'refactorkit') != members:
            raise ValueError('qualified runtime no longer matches the candidate')
        verify_permissions(archive, destination / 'refactorkit', source_tree)
    else:
        if destination.exists() or not destination.parent.is_dir():
            raise ValueError('candidate destination must be fresh with an existing parent')
        with tempfile.TemporaryDirectory(prefix='rk-ci-candidate-', dir=destination.parent) as temporary:
            root = Path(temporary)
            with zipfile.ZipFile(archive) as source:
                entries = verifier.safe_entries(source)
                verifier.require_layout(entries, 'linux-x86_64')
                verifier.verify_modules(source)
                verifier.verify_architecture(source, 'linux-x86_64')
                source.extractall(root)
                verifier.restore_archive_permissions(root, entries)
            if sbom.payload_members(root / 'refactorkit') != members:
                raise ValueError('extracted runtime does not match the candidate')
            verify_permissions(archive, root / 'refactorkit')
            verify_inputs(archive, checksum, expected, verifier)
            destination.mkdir()
            os.rename(root / 'refactorkit', destination / 'refactorkit')
    verify_inputs(archive, checksum, expected, verifier)
    print(f'CI candidate verified: {expected} ({len(members)} files)')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--archive', type=Path, required=True)
    parser.add_argument('--checksum', type=Path, required=True)
    parser.add_argument('--expected-sha256', required=True)
    parser.add_argument('--destination', type=Path, required=True)
    parser.add_argument('--verify-only', action='store_true')
    parser.add_argument('--source-tree', action='store_true')
    args = parser.parse_args()
    if args.source_tree and not args.verify_only:
        parser.error('--source-tree requires --verify-only')
    run(args.archive, args.checksum, args.expected_sha256, args.destination, args.verify_only, args.source_tree)


if __name__ == '__main__':
    try:
        main()
    except (OSError, ValueError, AssertionError, zipfile.BadZipFile) as failure:
        print(f'CI candidate handoff refused: {failure}', file=sys.stderr)
        sys.exit(1)
