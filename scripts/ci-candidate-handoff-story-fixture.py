#!/usr/bin/env python3
"""Exercise the CI candidate handoff with an isolated, deterministic archive."""

import hashlib
from pathlib import Path
import subprocess
import sys
import tempfile
import zipfile


def archive(path, traversal):
    elf = bytearray(20)
    elf[:4] = b'\x7fELF'
    elf[5] = 1
    elf[18:20] = (62).to_bytes(2, 'little')
    files = {
        'refactorkit/runtime/release': b'MODULES="java.base java.compiler java.logging java.xml jdk.unsupported jdk.zipfs"\n',
        'refactorkit/runtime/bin/java': bytes(elf),
        'refactorkit/bin/refactorkit': b'#!/bin/sh\n',
        'refactorkit/bin/refactorkit-daemon': b'#!/bin/sh\n',
        'refactorkit/bin/refactorkit-mcp': b'#!/bin/sh\n',
        'refactorkit/lib/app.jar': b'fixture',
    }
    if traversal:
        files['refactorkit/../../outside'] = b'bad'
    with zipfile.ZipFile(path, 'w') as result:
        for name, content in files.items():
            entry = zipfile.ZipInfo(name, (1980, 2, 1, 0, 0, 0))
            entry.create_system = 3
            entry.external_attr = (0o100755 if '/bin/' in name else 0o100644) << 16
            result.writestr(entry, content)


def main(control):
    with tempfile.TemporaryDirectory(prefix='rk-ci-handoff-story-') as temporary:
        root = Path(temporary)
        candidate = root / 'candidate.zip'
        archive(candidate, control == 'traversal entry')
        digest = hashlib.sha256(candidate.read_bytes()).hexdigest()
        checksum = root / 'candidate.zip.sha256'
        checksum.write_text(f'{digest}  {candidate.name}\n', encoding='ascii')
        expected = '0' * 64 if control == 'wrong job digest' else digest
        if control == 'altered archive':
            candidate.write_bytes(candidate.read_bytes() + b'altered')
        destination = root / 'package'
        if control == 'existing destination':
            destination.mkdir()
            (destination / 'canary').write_bytes(b'preserve')
        result = subprocess.run([
            sys.executable, 'scripts/prepare-ci-runtime-candidate.py',
            '--archive', str(candidate), '--checksum', str(checksum),
            '--expected-sha256', expected, '--destination', str(destination),
        ], capture_output=True, text=True, timeout=20)
        if control == 'valid':
            assert result.returncode == 0, result.stderr
            extracted = destination / 'refactorkit/lib/app.jar'
            assert extracted.read_bytes() == b'fixture'
            verify = result.args + ['--verify-only']
            assert subprocess.run(verify, capture_output=True, timeout=20).returncode == 0
            extracted.chmod(0o600)
            assert subprocess.run(verify, capture_output=True, timeout=20).returncode != 0
            assert subprocess.run(verify + ['--source-tree'], capture_output=True, timeout=20).returncode == 0
            launcher = destination / 'refactorkit/bin/refactorkit'
            launcher.chmod(0o644)
            assert subprocess.run(verify + ['--source-tree'], capture_output=True, timeout=20).returncode != 0
            launcher.chmod(0o755)
            extracted.chmod(0o644)
            extracted.write_bytes(b'changed')
            assert subprocess.run(verify, capture_output=True, timeout=20).returncode != 0
        else:
            assert result.returncode != 0, f'{control} was accepted'
            if control == 'existing destination':
                assert (destination / 'canary').read_bytes() == b'preserve'
            else:
                assert not destination.exists()
        assert not (root / 'outside').exists()


if __name__ == '__main__':
    main(sys.argv[1])
