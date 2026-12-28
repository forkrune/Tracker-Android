"""Warm the two Robolectric 4.16.1 SDKs in the hosted quality job's Maven cache."""
import hashlib
import http.client
import os
from pathlib import Path
import ssl
import tempfile
import time
import xml.etree.ElementTree as ET

HOST = "repo.maven.apache.org"
GROUP = "org/robolectric/android-all-instrumented"
# Maven Central .sha512 sidecars checked against complete downloads. Publish JAR last.
PINS = (
    ("14-robolectric-10818077-i7.pom", 1391,
     "fb97a3028bb1eb4c4b3d1ab9c23c8b6b245842139f76194afc16afe002a212c2"
     "f93baff400a83cb6f35e525d0753e5b13aeda172fbdf0f628b25d21aa4a065d6"),
    ("14-robolectric-10818077-i7.jar", 151142227,
     "7cdc0b1306e7865f1acd25a363073149654caee5b8e278c5ae37ff4724185724"
     "eff39f0b0111800b521e640bb28698d9d2e655134a801569a0f07470e7b5f455"),
    ("9-robolectric-4913185-2-i7.pom", 1389,
     "0c0048dd6cb9dc1fc81038ae9ef77383c842941e17ca5e961d0f9d3f0dda91c2"
     "ce31ca8ca11634e613927dbcc75259e39ed5e39ad5406a0ed4316576e0dc7a77"),
    ("9-robolectric-4913185-2-i7.jar", 106130412,
     "24687b9ea919eb20f5e27e47274f2aa711e98eb332d4769d34044a3b4952a713"
     "93831d0a3f61ba726dc8fe220673a76138c11a0716f304999e5b029146fe88eb"),
)


def fetch(relative, target, size, expected):
    connection = http.client.HTTPSConnection(HOST, timeout=45)
    try:
        connection.request("GET", f"/maven2/{GROUP}/{relative}")
        response = connection.getresponse()
        if response.status in (408, 429, 500, 502, 503, 504):
            delay = response.getheader("Retry-After", "0").strip()
            if not delay.isdecimal() or int(delay) > 60:
                raise RuntimeError("Retry-After outside this job's retry budget")
            return int(delay)
        if response.status != 200:
            raise RuntimeError(f"Maven Central HTTP {response.status}")
        digest = hashlib.sha512()
        with target.open("wb") as stream:
            while chunk := response.read(1024 * 1024):
                if stream.tell() + len(chunk) > size:
                    raise RuntimeError("SDK exceeds pinned size")
                stream.write(chunk)
                digest.update(chunk)
            if stream.tell() != size or digest.hexdigest() != expected:
                raise RuntimeError("Robolectric SDK size or SHA-512 mismatch")
        return None
    finally:
        connection.close()


def warm(root, suffix, size, expected):
    version = suffix.rsplit(".", 1)[0]
    relative = f"{version}/android-all-instrumented-{suffix}"
    dest = root / GROUP / relative
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_symlink():
        raise RuntimeError("Unexpected Maven cache symlink")
    if dest.exists():
        with dest.open("rb") as existing:
            if dest.stat().st_size != size or hashlib.file_digest(existing, "sha512").hexdigest() != expected:
                raise RuntimeError("Cached SDK failed verification")
        return
    with tempfile.TemporaryDirectory(dir=dest.parent) as tmp:
        pending = Path(tmp) / "download"
        for attempt in range(3):
            try:
                delay = fetch(relative, pending, size, expected)
            except ssl.SSLError:
                raise
            except (TimeoutError, ConnectionError, http.client.IncompleteRead,
                    http.client.RemoteDisconnected):
                delay = 0
            if delay is None:
                os.replace(pending, dest)
                return
            if attempt == 2:
                raise RuntimeError("Robolectric SDK retry budget exhausted")
            time.sleep(max(delay, (5, 15)[attempt]))


def main():
    home = Path.home() / ".m2"
    settings = home / "settings.xml"
    if settings.is_file() and ET.parse(settings).find(".//{*}localRepository") is not None:
        raise RuntimeError("Expected hosted Maven defaults")
    for pin in PINS:
        warm(home / "repository", *pin)


if __name__ == "__main__":
    main()
