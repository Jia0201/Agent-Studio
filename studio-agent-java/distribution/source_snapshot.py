"""Compatibility entry point for the repository's clean, reviewed source export."""

import argparse
import stat
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "studio-deploy"))
import release_source  # noqa: E402


def check_snapshot(archive: zipfile.ZipFile) -> tuple[int, int]:
    """Apply the same path, binary and notice checks to an existing source archive."""
    if archive.comment:
        raise ValueError("Expected a tree archive without a commit comment")
    seen = set()
    files = binary = size = 0
    for info in archive.infolist():
        if info.comment or stat.S_ISLNK(info.external_attr >> 16):
            raise ValueError("Unsafe archive member")
        name = info.filename
        if info.is_dir():
            release_source.check_path(name[:-1], set())
            continue
        files += 1
        size += info.file_size
        if files > 50000 or info.file_size > 16 << 20 or size > 256 << 20:
            raise ValueError("Source snapshot exceeds review limits")
        try:
            release_source.check_path(name, seen)
            release_source.check_content(name, archive.read(info))
        except ValueError as exc:
            raise ValueError("Unsafe archive member or private data") from exc
        binary += int(name == release_source.VIDEO)
    release_source.check_notices(archive)
    if "studio-agent-java/pom.xml" not in archive.namelist():
        raise ValueError("Missing gateway release files")
    return files, binary


def export(revision: str, destination: Path) -> None:
    print(release_source.export(revision, destination))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("revision", help="Reviewed Git revision checked out as HEAD")
    parser.add_argument("destination", type=Path)
    args = parser.parse_args()
    try:
        export(args.revision, args.destination)
    except ValueError as error:
        parser.error(str(error))
    except (OSError, subprocess.SubprocessError, zipfile.BadZipFile):
        parser.error("Check Git revision, input files and output permissions")
