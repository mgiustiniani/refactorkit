#!/usr/bin/env python3
"""Exercise a packaged stdio launcher with its own locked HotSpot perfdata slot."""

import fcntl
import json
import os
import pwd
import resource
import signal
import stat
import subprocess
import sys
import tempfile
from pathlib import Path

LIMIT = 1_048_576


def request(surface):
    method = {"daemon": "server.version", "mcp": "ping", "lsp": "initialize"}.get(surface)
    if method is None:
        return b""
    value = {"jsonrpc": "2.0", "id": 1, "method": method}
    if surface == "lsp":
        value["params"] = {"processId": None, "rootUri": None, "capabilities": {}}
    body = json.dumps(value, separators=(",", ":")).encode()
    return b"Content-Length: " + str(len(body)).encode() + b"\r\n\r\n" + body if surface == "lsp" else body + b"\n"


def valid_frame(surface, data, expected_cli):
    if surface == "cli":
        return data == expected_cli.encode("utf-8")
    try:
        if surface == "lsp":
            header, data = data.split(b"\r\n\r\n", 1)
            prefix = b"Content-Length: "
            if not header.startswith(prefix) or not header[len(prefix):].isdigit():
                return False
            if int(header[len(prefix):]) != len(data):
                return False
        elif data.count(b"\n") != 1 or not data.endswith(b"\n"):
            return False
        message = json.loads(data)
        return message.get("jsonrpc") == "2.0" and message.get("id") == 1 and "result" in message and "error" not in message
    except (ValueError, UnicodeDecodeError, AttributeError):
        return False


def bounded_files():
    resource.setrlimit(resource.RLIMIT_FSIZE, (LIMIT, LIMIT))


def probe(launcher, surface, expected_cli):
    if sys.platform != "linux" or surface not in {"cli", "daemon", "mcp", "lsp"}:
        raise ValueError("this fixture requires a Linux launcher and known surface")
    perf_dir = Path("/tmp") / ("hsperfdata_" + pwd.getpwuid(os.getuid()).pw_name)
    metadata = perf_dir.lstat()
    if not stat.S_ISDIR(metadata.st_mode) or metadata.st_uid != os.getuid():
        raise ValueError("the current user's HotSpot perfdata directory is unavailable")
    environment = os.environ.copy()
    for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS", "JAVA_OPTS", "REFRACTORKIT_DAEMON_TMPDIR"):
        environment.pop(key, None)
    with tempfile.TemporaryDirectory(prefix="rk-stdio-perfdata-") as temporary:
        marker = Path(temporary) / "go"
        args = [str(launcher)] + (["--version"] if surface == "cli" else [])
        with tempfile.TemporaryFile() as stdout, tempfile.TemporaryFile() as stderr:
            process = subprocess.Popen(
                ["/bin/sh", "-c", 'while [ ! -e "$1" ]; do sleep 0.01; done; shift; exec "$@"', "rk-probe", str(marker), *args],
                stdin=subprocess.PIPE, stdout=stdout, stderr=stderr, env=environment,
                start_new_session=True, preexec_fn=bounded_files,
            )
            path = perf_dir / str(process.pid)
            fd = None
            removed = False
            try:
                fd = os.open(path, os.O_CREAT | os.O_EXCL | os.O_RDWR | os.O_NOFOLLOW, 0o600)
                fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
                marker.touch()
                process.communicate(request(surface), timeout=30)
            finally:
                if process.poll() is None:
                    os.killpg(process.pid, signal.SIGKILL)
                    process.wait()
                try:
                    os.killpg(process.pid, 0)
                except ProcessLookupError:
                    no_survivors = True
                else:
                    no_survivors = False
                    os.killpg(process.pid, signal.SIGKILL)
                if fd is not None:
                    owned = os.fstat(fd)
                    try:
                        current = path.stat(follow_symlinks=False)
                        if (current.st_dev, current.st_ino) == (owned.st_dev, owned.st_ino):
                            path.unlink()
                            removed = True
                    finally:
                        os.close(fd)
            stdout.seek(0)
            stderr.seek(0)
            out, err = stdout.read(LIMIT + 1), stderr.read(LIMIT + 1)
            if len(out) > LIMIT or len(err) > LIMIT:
                raise ValueError("launcher output exceeds fixture limit")
            result = {
                "frameValid": valid_frame(surface, out, expected_cli),
                "warningOnStderr": b"Cannot use file" in err and b"locked by another process" in err,
                "exitCode": process.returncode,
                "processReaped": process.poll() is not None,
                "noSurvivors": no_survivors,
                "perfFileRemoved": removed,
                "stdout": out.decode("utf-8", errors="replace"),
                "stderr": err.decode("utf-8", errors="replace"),
            }
    result["fixtureRemoved"] = not Path(temporary).exists()
    return result


if __name__ == "__main__":
    if len(sys.argv) != 4:
        raise SystemExit("usage: probe-stdio-perfdata-lock.py LAUNCHER SURFACE EXPECTED_CLI_OUTPUT")
    print(json.dumps(probe(Path(sys.argv[1]).resolve(strict=True), sys.argv[2], sys.argv[3])))
